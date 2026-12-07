//! Narrow JNI entry point for the Android E-STEPS app. All protocol and
//! durable backup work stays in the same Rust core as the web app.
#[cfg(feature = "debug-firmware")]
mod debug_firmware;
mod java_gatt;
mod java_usb;

use anyhow::{bail, ensure, Context, Result};
use cranklink::{
    ble::{BleSession, SystemDetection},
    device::{Identity, UnitCommands, UnitIdentity},
    motor_support,
    settings::{self, batch::Operation, ParsedRestore, SettingSpec, SettingsModel},
};
use jni::{
    objects::{GlobalRef, JObject, JString},
    sys::jstring,
    JNIEnv,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    cell::RefCell,
    collections::BTreeMap,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
};

const MAX_REQUEST_BYTES: usize = 64 * 1024;
static BACKUP_SEQUENCE: AtomicU64 = AtomicU64::new(0);

/// No CLI dispatch, component selector, raw command, or firmware operation can
/// be represented by this request type (debug builds compile in `firmware_*`
/// ops separately behind `debug-firmware`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
enum TransportKind {
    #[default]
    Ble,
    Usb,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "lowercase", deny_unknown_fields)]
enum Request {
    Connect {
        #[serde(default = "default_master_routing")]
        master: bool,
        #[serde(default)]
        transport: TransportKind,
    },
    Read {
        serial: String,
    },
    Commit {
        serial: String,
        changes: BTreeMap<String, String>,
        #[serde(default)]
        master: bool,
    },
    Restore {
        serial: String,
        file: String,
        #[serde(default)]
        master: bool,
    },
    Disconnect {},
    Backups {},
    #[cfg(feature = "debug-firmware")]
    #[serde(rename = "firmware_dumps")]
    FirmwareDumps {},
    #[cfg(feature = "debug-firmware")]
    #[serde(rename = "firmware_inspect")]
    FirmwareInspect {
        file: String,
        source: String,
    },
    #[cfg(feature = "debug-firmware")]
    #[serde(rename = "firmware_read_flash")]
    FirmwareReadFlash {
        serial: String,
    },
    #[cfg(feature = "debug-firmware")]
    #[serde(rename = "firmware_patch_flash")]
    FirmwarePatchFlash {
        serial: String,
        dump_file: String,
        action: String,
        #[serde(default)]
        speed_limit_raw: Option<u16>,
        #[serde(default)]
        allow_unverified_model: bool,
    },
    #[cfg(feature = "debug-firmware")]
    #[serde(rename = "firmware_flash_file")]
    FirmwareFlashFile {
        serial: String,
        dcas_file: String,
        #[serde(default)]
        rx_file: Option<String>,
        #[serde(default)]
        allow_unverified_model: bool,
    },
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Motor {
    serial: String,
    model: SettingsModel,
    model_name: String,
    series: u8,
    unit: u8,
    params: Vec<u8>,
    slot: u8,
    dcas_version: String,
    rx_version: String,
}

impl Motor {
    fn json(&self, master: bool, transport: &str) -> Value {
        json!({
            "model": self.model_name, "model_name": self.model_name,
            "serial": self.serial, "slot": self.slot,
            "dcas_version": self.dcas_version, "rx_version": self.rx_version,
            "settings_model": self.model.slug(), "model_series": self.series,
            "model_unit": self.unit, "master_routing": master,
            "transport": transport
        })
    }

    fn check_same(&self, live: &Self) -> Result<()> {
        ensure!(
            self == live,
            "motor identity changed; disconnect and read the selected bike again before saving"
        );
        Ok(())
    }
}

enum ActiveSession {
    Ble {
        session: BleSession,
        transport: GlobalRef,
    },
    Usb {
        session: cranklink::device::Session,
        transport: GlobalRef,
    },
}

impl ActiveSession {
    fn is_usb(&self) -> bool {
        matches!(self, Self::Usb { .. })
    }

    fn transport_name(&self) -> &'static str {
        if self.is_usb() {
            "usb"
        } else {
            "ble"
        }
    }

    fn is_master_routing(&self) -> bool {
        match self {
            Self::Ble { session, .. } => session.is_master_routing(),
            Self::Usb { .. } => false,
        }
    }

    fn transport_ref(&self) -> &GlobalRef {
        match self {
            Self::Ble { transport, .. } | Self::Usb { transport, .. } => transport,
        }
    }

    fn commands_mut(&mut self) -> &mut dyn UnitCommands {
        match self {
            Self::Ble { session, .. } => session,
            Self::Usb { session, .. } => session,
        }
    }

    #[cfg(feature = "debug-firmware")]
    fn ble_session_mut(&mut self) -> Result<&mut BleSession> {
        match self {
            Self::Ble { session, .. } => Ok(session),
            Self::Usb { .. } => {
                bail!("debug firmware operations currently require a Bluetooth LE connection")
            }
        }
    }

    fn pause_settings(&mut self) -> Result<()> {
        match self {
            Self::Ble { session, .. } => session
                .pause_settings_command()
                .context("release motor after settings command"),
            Self::Usb { session, .. } => session
                .normal_stop()
                .context("release motor after settings command"),
        }
    }

    fn resume_for_settings(&mut self, slot: u8, needs_master: bool) -> Result<Identity> {
        match self {
            Self::Ble { session, .. } => {
                session.resume_settings_command(needs_master || session.is_master_routing())?;
                session.start(Some(slot))
            }
            Self::Usb { session, .. } => session.resume_motor(slot),
        }
    }

    fn authenticate_unit_settings(&mut self, serial: &str) -> Result<Value> {
        match self {
            Self::Ble { session, .. } => session.authenticate_unit_settings(serial),
            Self::Usb { session, .. } => session.authenticate_unit_settings(serial),
        }
    }

    fn stop_and_close(self) -> Result<()> {
        match self {
            Self::Ble { mut session, .. } => {
                let stopped = session.stop();
                let closed = session.close();
                stopped.context("motor PC-link cleanup was not confirmed")?;
                closed.context("close Android GATT")
            }
            Self::Usb { mut session, .. } => {
                let stopped = session.normal_stop();
                drop(session);
                stopped.context("motor PC-link cleanup was not confirmed")
            }
        }
    }

    fn cleanup_with_error(self, error: anyhow::Error) -> anyhow::Error {
        match self.stop_and_close() {
            Ok(()) => error,
            Err(cleanup) => error.context(format!("cleanup could not be confirmed: {cleanup:#}")),
        }
    }
}

struct Active {
    session: ActiveSession,
    motor: Motor,
}

// Kotlin calls JNI only from one dedicated executor. The session never crosses
// Rust threads, and GATT callbacks remain on Android's separate callback thread.
thread_local! {
    static ACTIVE: RefCell<Option<Active>> = const { RefCell::new(None) };
}

fn parse_request(request: &str) -> Result<Request> {
    ensure!(
        request.len() <= MAX_REQUEST_BYTES,
        "request exceeds size limit"
    );
    let request = serde_json::from_str(request).context("invalid Android app request")?;
    Ok(request)
}

fn default_master_routing() -> bool {
    true
}

fn backup_directory(path: &str) -> Result<PathBuf> {
    let path = Path::new(path);
    ensure!(path.is_absolute(), "backup directory must be absolute");
    std::fs::create_dir_all(path).context("create private backup directory")?;
    std::fs::canonicalize(path).context("resolve private backup directory")
}

fn list_backups(directory: &Path) -> Result<Vec<String>> {
    let mut backups = Vec::new();
    for entry in std::fs::read_dir(directory)? {
        let entry = entry?;
        if entry.file_type()?.is_file() {
            if let Some(name) = entry.file_name().to_str() {
                if valid_backup_name(name) {
                    backups.push(name.to_owned());
                }
            }
        }
    }
    backups.sort_unstable_by(|a, b| b.cmp(a));
    Ok(backups)
}

fn valid_backup_name(name: &str) -> bool {
    name.len() <= 240
        && name.ends_with(".backup.json")
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
        && !name.starts_with('.')
}

fn restore_path(directory: &Path, filename: &str) -> Result<PathBuf> {
    ensure!(
        valid_backup_name(filename),
        "restore requires a private backup basename"
    );
    let path = directory.join(filename);
    ensure!(
        std::fs::symlink_metadata(&path)?.file_type().is_file(),
        "restore input must be a regular private backup file"
    );
    ensure!(
        std::fs::canonicalize(&path)?.parent() == Some(directory),
        "restore file escapes private backup directory"
    );
    Ok(path)
}

fn backup_prefix(directory: &Path, serial: &str) -> PathBuf {
    loop {
        let counter = BACKUP_SEQUENCE.fetch_add(1, Ordering::Relaxed);
        let name = format!(
            "backup-{serial}-{}-{counter:06}",
            cranklink::platform::now_ms()
        );
        if !directory.join(format!("{name}.journal.jsonl")).exists() {
            return directory.join(name);
        }
    }
}

fn read_identity(session: &mut dyn UnitCommands, identity: &Identity) -> Result<Motor> {
    let stock = UnitIdentity::from_reply(identity.slot, session.model_identity(identity.slot)?)?;
    stock.require_motor()?;
    let params = motor_support::read_params(session, identity.slot, stock.model_series)?;
    let model = motor_support::settings_for_motor(
        stock.model_series,
        stock.model_unit,
        &params,
        &identity.dcas_version,
    )?;
    ensure!(
        !matches!(model, SettingsModel::Component(_)),
        "E-STEPS drive unit required"
    );
    let serial = hex::encode(cranklink::device::serial_bytes(&session.command(
        identity.slot,
        1,
        0x3c,
        &[0],
        0x3e,
    )?)?);
    let model_name =
        cranklink::unit_models::identify(stock.model_series, stock.model_unit, None, Some(&params))
            .unwrap_or(model.name())
            .to_owned();
    Ok(Motor {
        serial,
        model,
        model_name,
        series: stock.model_series,
        unit: stock.model_unit,
        params,
        slot: identity.slot,
        dcas_version: identity.dcas_version.clone(),
        rx_version: identity.rx_version.clone(),
    })
}

fn spec<'a>(schema: &'a [SettingSpec], name: &str) -> Result<&'a SettingSpec> {
    schema
        .iter()
        .find(|s| s.name == name)
        .with_context(|| format!("setting {name:?} is outside this motor's E-STEPS tuning schema"))
}

fn preflight_changes(schema: &[SettingSpec], changes: &BTreeMap<String, String>) -> Result<()> {
    ensure!(
        !changes.is_empty() && changes.len() <= 128,
        "save requires 1..128 staged changes"
    );
    for (name, value) in changes {
        spec(schema, name)?
            .validate(value)
            .with_context(|| format!("invalid staged value for {name}; no writes sent"))?;
    }
    Ok(())
}

fn preflight_restore(parsed: &ParsedRestore, motor: &Motor, schema: &[SettingSpec]) -> Result<()> {
    spec(schema, &parsed.setting)?;
    ensure!(
        parsed.raw_backup["settings_model"].as_str() == Some(motor.model.slug()),
        "backup belongs to another motor model or lacks its model identity"
    );
    parsed.validate_for_model(motor.model, &motor.serial)?;
    Ok(())
}

fn modern(model: SettingsModel) -> bool {
    matches!(
        model,
        SettingsModel::Ep600 | SettingsModel::Ep801 | SettingsModel::Ep500
    )
}

/// Read-only OEM evidence for modern basic-mode controls. Unknown bounds are
/// returned as evidence, never interpolated into an assumed list of levels.
fn torque_constraints(
    session: &mut dyn UnitCommands,
    slot: u8,
    model: SettingsModel,
) -> Option<Value> {
    if !modern(model) {
        return None;
    }
    let reply = session.command(slot, 0x17, 0x1c, &[0], 0x1e).ok()?;
    (reply.len() >= 2).then(|| json!({"torque_minimum":reply[0], "torque_maximum":reply[1]}))
}

fn snapshot(active: &mut Active, directory: &Path, report: Option<Value>) -> Result<Value> {
    let snapshot = settings::read_ebike_for_model(
        active.session.commands_mut(),
        active.motor.slot,
        active.motor.model,
    );
    let constraints = torque_constraints(
        active.session.commands_mut(),
        active.motor.slot,
        active.motor.model,
    );
    // Incomplete schema reads are reported per field. Any transport failure also
    // poisons the session, and pause below then rejects retention of that link.
    let mut result = json!({
        "identity": active.motor.json(active.session.is_master_routing(), active.session.transport_name()),
        "schema": settings::ebike_schema_for_model(active.motor.model),
        "snapshot": snapshot,
        "backups": list_backups(directory)?
    });
    if let Some(constraints) = constraints {
        result["constraints"] = constraints;
    }
    if let Some(report) = report {
        result["report"] = report;
    }
    active.session.pause_settings()?;
    Ok(result)
}

/// Older STEPS masters are not all catalogued, so an unrecognized family
/// proceeds to the motor identity checks; only a Di2 power unit is refused.
fn require_steps_system(detection: &SystemDetection) -> Result<()> {
    ensure!(
        detection.system != "shifting-only",
        "this bike reports a Di2 shifting system without a STEPS drive unit; the Android app supports STEPS drive units only"
    );
    Ok(())
}

fn close_active() -> Result<()> {
    ACTIVE.with(|cell| {
        let Some(active) = cell.borrow_mut().take() else {
            return Ok(());
        };
        active.session.stop_and_close()
    })
}

fn cleanup_error(session: &mut BleSession, error: anyhow::Error) -> anyhow::Error {
    let stopped = session.stop();
    let closed = session.close();
    match (stopped, closed) {
        (Ok(()), Ok(())) => error,
        (Err(cleanup), _) | (_, Err(cleanup)) => {
            error.context(format!("cleanup could not be confirmed: {cleanup:#}"))
        }
    }
}

fn cleanup_usb_error(
    mut session: cranklink::device::Session,
    error: anyhow::Error,
) -> anyhow::Error {
    let stopped = session.normal_stop();
    drop(session);
    match stopped {
        Ok(()) => error,
        Err(cleanup) => error.context(format!("cleanup could not be confirmed: {cleanup:#}")),
    }
}

fn execute(
    env: &mut JNIEnv<'_>,
    gatt: &JObject<'_>,
    request: Request,
    directory: &Path,
) -> Result<Value> {
    if matches!(request, Request::Backups {}) {
        return Ok(json!({"backups":list_backups(directory)?}));
    }
    #[cfg(feature = "debug-firmware")]
    match &request {
        Request::FirmwareDumps {} => return debug_firmware::list_dumps(directory),
        Request::FirmwareInspect { file, source } => {
            return debug_firmware::inspect_file(directory, source, file)
        }
        _ => {}
    }
    if matches!(request, Request::Disconnect {}) {
        close_active()?;
        return Ok(json!({"disconnected":true,"backups":list_backups(directory)?}));
    }
    if let Request::Connect {
        master, transport, ..
    } = request
    {
        close_active()?;
        let transport_ref = env.new_global_ref(gatt)?;
        let mut active = match transport {
            TransportKind::Ble => {
                let io = java_gatt::JavaGatt::new(env, transport_ref.clone())?;
                let mut session = BleSession::new(Box::new(io), None)?;
                let connected = (|| -> Result<Motor> {
                    session.authenticate()?;
                    // Read the gateway's master cache before service mode so a
                    // shifting-only system never enters master routing.
                    let detection = session.detect_system()?;
                    require_steps_system(&detection)?;
                    let effective_master = master && detection.master_series != Some(0x12);
                    session.set_master_routing(effective_master)?;
                    let identity = session.start(None)?;
                    let motor = read_identity(&mut session, &identity)?;
                    if modern(motor.model) {
                        session.authenticate_unit_settings(&motor.serial)?;
                    }
                    Ok(motor)
                })();
                let motor = match connected {
                    Ok(motor) => motor,
                    Err(error) => return Err(cleanup_error(&mut session, error)),
                };
                Active {
                    session: ActiveSession::Ble {
                        session,
                        transport: transport_ref,
                    },
                    motor,
                }
            }
            TransportKind::Usb => {
                let port = java_usb::JavaUsbPort::new(env, transport_ref.clone())?;
                let mut session = cranklink::device::Session::from_port(Box::new(port), None)?;
                let connected = (|| -> Result<Motor> {
                    session.initialize()?;
                    let identity = session.normal_start(None)?;
                    let motor = read_identity(&mut session, &identity)?;
                    if modern(motor.model) {
                        session.authenticate_unit_settings(&motor.serial)?;
                    }
                    Ok(motor)
                })();
                let motor = match connected {
                    Ok(motor) => motor,
                    Err(error) => return Err(cleanup_usb_error(session, error)),
                };
                Active {
                    session: ActiveSession::Usb {
                        session,
                        transport: transport_ref,
                    },
                    motor,
                }
            }
        };
        let result = match snapshot(&mut active, directory, None) {
            Ok(result) => result,
            Err(error) => return Err(active.session.cleanup_with_error(error)),
        };
        ACTIVE.with(|cell| *cell.borrow_mut() = Some(active));
        return Ok(result);
    }
    #[cfg(feature = "debug-firmware")]
    let mut finish_flash = false;
    let out = ACTIVE.with(|cell| {
        let mut state = cell.borrow_mut();
        let active = state
            .as_mut()
            .context("connect and read a supported E-STEPS motor first")?;
        let expected_serial = match &request {
            Request::Read { serial }
            | Request::Commit { serial, .. }
            | Request::Restore { serial, .. } => serial,
            #[cfg(feature = "debug-firmware")]
            Request::FirmwareReadFlash { serial }
            | Request::FirmwarePatchFlash { serial, .. }
            | Request::FirmwareFlashFile { serial, .. } => serial,
            _ => bail!("unsupported request in active settings session"),
        };
        ensure!(
            expected_serial.eq_ignore_ascii_case(&active.motor.serial),
            "request belongs to another motor; reconnect and read the selected bike"
        );
        ensure!(
            env.is_same_object(gatt, active.session.transport_ref().as_obj())?,
            "device connection changed; reconnect before another command"
        );
        #[cfg(feature = "debug-firmware")]
        match request {
            Request::FirmwareReadFlash { .. } => {
                return debug_firmware::read_flash(env, gatt, active, directory);
            }
            Request::FirmwarePatchFlash {
                dump_file,
                action,
                speed_limit_raw,
                allow_unverified_model,
                ..
            } => {
                let res = debug_firmware::patch_and_flash(
                    env,
                    gatt,
                    active,
                    directory,
                    &dump_file,
                    &action,
                    speed_limit_raw,
                    allow_unverified_model,
                )?;
                finish_flash = true;
                return Ok(res);
            }
            Request::FirmwareFlashFile {
                dcas_file,
                rx_file,
                allow_unverified_model,
                ..
            } => {
                let res = debug_firmware::flash_file(
                    env,
                    gatt,
                    active,
                    directory,
                    &dcas_file,
                    rx_file.as_deref(),
                    allow_unverified_model,
                )?;
                finish_flash = true;
                return Ok(res);
            }
            _ => {}
        }
        let schema = settings::ebike_schema_for_model(active.motor.model);
        let (needs_master, needs_auth, operations) = match request {
            Request::Read { .. } => (false, modern(active.motor.model), Vec::new()),
            Request::Commit {
                changes, master, ..
            } => {
                preflight_changes(&schema, &changes)?;
                let needs_master = if active.session.is_usb() {
                    false
                } else {
                    write_route(
                        &active.motor,
                        active.session.is_master_routing(),
                        master,
                        changes.keys().map(String::as_str),
                    )?
                };
                let needs_auth = modern(active.motor.model)
                    || changes
                        .keys()
                        .any(|name| spec(&schema, name).is_ok_and(|s| s.oem));
                // Give the core a deterministic plan. Its batch planner remains
                // authoritative and moves safe limit reductions before a region
                // change when required; every write revalidates the live state.
                let mut ordered: Vec<_> = changes.into_iter().collect();
                ordered.sort_by_key(|(name, _)| {
                    (if name == "destination" { 0 } else { 1 }, name.clone())
                });
                let operations = ordered
                    .into_iter()
                    .map(|(name, value)| Operation::Set { name, value })
                    .collect();
                (needs_master, needs_auth, operations)
            }
            Request::Restore { file, master, .. } => {
                let file = restore_path(directory, &file)?;
                let parsed = settings::parse_restore_file(&file)?;
                preflight_restore(&parsed, &active.motor, &schema)?;
                let needs_master = if active.session.is_usb() {
                    false
                } else {
                    write_route(
                        &active.motor,
                        active.session.is_master_routing(),
                        master,
                        std::iter::once(parsed.setting.as_str()),
                    )?
                };
                let needs_auth = modern(active.motor.model) || spec(&schema, &parsed.setting)?.oem;
                (
                    needs_master,
                    needs_auth,
                    vec![Operation::Restore {
                        file,
                        parsed: Some(parsed),
                    }],
                )
            }
            _ => bail!("unsupported request in active settings session"),
        };
        let identity = active
            .session
            .resume_for_settings(active.motor.slot, needs_master)?;
        let live = read_identity(active.session.commands_mut(), &identity)?;
        active.motor.check_same(&live)?;
        active.motor = live.clone();
        // Revalidate against the freshly read live identity before sending keys.
        for operation in &operations {
            if let Operation::Restore {
                parsed: Some(parsed),
                ..
            } = operation
            {
                preflight_restore(parsed, &live, &schema)?;
            }
        }
        if needs_auth {
            active.session.authenticate_unit_settings(&live.serial)?;
        }
        let report = if operations.is_empty() {
            None
        } else {
            let prefix = backup_prefix(directory, &live.serial);
            Some(settings::batch::run_bound(
                active.session.commands_mut(),
                live.slot,
                &operations,
                &prefix,
                live.model,
                Some(&live.serial),
            )?)
        };
        // Every saved field already passed core readback; refresh the full
        // exposed tuning snapshot before returning to the UI.
        snapshot(active, directory, report)
    })?;
    #[cfg(feature = "debug-firmware")]
    if finish_flash {
        debug_firmware::finish_flash_session()?;
    }
    Ok(out)
}

fn invoke(env: &mut JNIEnv<'_>, gatt: &JObject<'_>, request: &str, directory: &str) -> Value {
    let directory = match backup_directory(directory) {
        Ok(directory) => directory,
        Err(error) => return json!({"error":format!("{error:#}")}),
    };
    let result = parse_request(request).and_then(|request| execute(env, gatt, request, &directory));
    match result {
        Ok(result) => json!({"result":result}),
        Err(error) => {
            let cleanup = close_active()
                .err()
                .map(|e| format!("; cleanup: {e:#}"))
                .unwrap_or_default();
            json!({"error":format!("{error:#}{cleanup}"),"backups":list_backups(&directory).unwrap_or_default()})
        }
    }
}

/// Kotlin `object NativeCore` calls this method from its single I/O executor.
#[no_mangle]
pub extern "system" fn Java_app_plainoss_cranklink_NativeCore_invoke(
    mut env: JNIEnv<'_>,
    _owner: JObject<'_>,
    gatt: JObject<'_>,
    request: JString<'_>,
    backup_dir: JString<'_>,
) -> jstring {
    let response = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<Value> {
        let request: String = env.get_string(&request)?.into();
        let directory: String = env.get_string(&backup_dir)?.into();
        Ok(invoke(&mut env, &gatt, &request, &directory))
    }));
    let response = match response {
        Ok(Ok(response)) => response,
        Ok(Err(error)) => json!({"error":format!("{error:#}")}),
        Err(_) => {
            // Cleanup must not unwind across the JNI boundary either.
            let _ = std::panic::catch_unwind(close_active);
            json!({"error":"native settings operation failed; reconnect before continuing"})
        }
    };
    // A Java callback exception must be cleared before returning JSON to Kotlin.
    let _ = env.exception_clear();
    env.new_string(response.to_string())
        .map(JString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests;

fn is_e8000_motor(motor: &Motor) -> bool {
    (motor.model == SettingsModel::E8000 || motor.model == SettingsModel::E8000Pre41)
        && matches!(motor.model_name.as_str(), "DU-E8000" | "DU-E8080")
}

/// Rider-facing names for the settings that need master routing, as the app labels them.
fn master_setting_label(name: &str) -> &str {
    match name {
        "destination" => "Market region",
        "tire-circumference" => "Wheel circumference",
        "lamp" => "Wired light output",
        "lighting-time" => "Lighting reserve",
        other => other,
    }
}

fn write_route<'a>(
    motor: &Motor,
    is_master_session: bool,
    requested_master: bool,
    names: impl Iterator<Item = &'a str>,
) -> Result<bool> {
    let names: Vec<_> = names.collect();
    if !is_master_session {
        for name in &names {
            let is_e8000_safe = is_e8000_motor(motor)
                && motor_support::e8000_allows_normal_ble_regulation_writes(&motor.dcas_version)
                && matches!(*name, "destination" | "tire-circumference");
            if !is_e8000_safe && settings::requires_ble_master_routing(name) {
                if is_e8000_motor(motor) && matches!(*name, "destination" | "tire-circumference") {
                    if motor.dcas_version.trim().is_empty() {
                        bail!(
                            "{} can't be changed over Bluetooth without a verified DU-E8000/DU-E8080 firmware version below 4.9.0. Connect a wired SM-PCE02 USB adapter via USB-C OTG to change it here.",
                            master_setting_label(name),
                        );
                    }
                    bail!(
                        "{} can't be changed over Bluetooth on DU-E8000/DU-E8080 firmware {} (4.9.0 or newer). Connect a wired SM-PCE02 USB adapter via USB-C OTG to change it here.",
                        master_setting_label(name),
                        motor.dcas_version
                    );
                }
                bail!(
                    "{} can't be changed over this Bluetooth connection on this bike. Connect a wired SM-PCE02 USB adapter via USB-C OTG to change it here.",
                    master_setting_label(name)
                );
            }
        }
        Ok(false)
    } else {
        Ok(requested_master
            || names
                .iter()
                .any(|name| settings::requires_ble_master_routing(name)))
    }
}
