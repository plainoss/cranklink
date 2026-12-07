//! Debug-build-only BLE firmware readback, speed-limit patching, and flashing.
//! Compiled out completely when the `debug-firmware` Cargo feature is disabled.

use crate::{close_active, list_backups, read_identity, Active, Motor};
use anyhow::{bail, ensure, Context, Result};
use cranklink::{
    firmware::{Firmware, FirmwareKind, Version},
    settings, speed_patch,
};
use jni::{objects::JObject, JNIEnv};
use serde_json::{json, Value};
use std::{
    fs::{self, OpenOptions},
    io::Write,
    path::{Path, PathBuf},
};

const MAX_FIRMWARE_FILE_BYTES: usize = 16 * 1024 * 1024;
const DUMPS_DIR: &str = "firmware-dumps";
const STAGING_DIR: &str = "firmware-staging";
const JOURNALS_DIR: &str = "firmware-journals";

fn ensure_subdir(directory: &Path, name: &str) -> Result<PathBuf> {
    let sub = directory.join(name);
    fs::create_dir_all(&sub).with_context(|| format!("create {name} directory"))?;
    fs::canonicalize(&sub).with_context(|| format!("resolve {name} directory"))
}

pub(crate) fn valid_firmware_filename(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 240
        && !name.starts_with('.')
        && !name.contains('/')
        && !name.contains('\\')
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
        && (name.ends_with(".bin") || name.ends_with(".dat"))
}

fn resolve_firmware_file(directory: &Path, source: &str, filename: &str) -> Result<PathBuf> {
    ensure!(
        valid_firmware_filename(filename),
        "firmware filename must be a plain .bin or .dat basename"
    );
    let subdir_name = match source {
        "dump" => DUMPS_DIR,
        "staging" => STAGING_DIR,
        other => bail!("unsupported firmware source {other:?}"),
    };
    let subdir = ensure_subdir(directory, subdir_name)?;
    let path = subdir.join(filename);
    ensure!(
        fs::symlink_metadata(&path)
            .with_context(|| format!("firmware file {filename} not found"))?
            .file_type()
            .is_file(),
        "firmware input must be a regular file"
    );
    ensure!(
        fs::canonicalize(&path)?.parent() == Some(subdir.as_path()),
        "firmware file escapes private directory"
    );
    Ok(path)
}

fn write_atomic_file(path: &Path, bytes: &[u8]) -> Result<()> {
    let parent = path.parent().context("missing parent directory")?;
    let mut temp_path = parent.join(format!(".tmp-{}", cranklink::platform::now_ms()));
    let mut suffix = 0u32;
    while temp_path.exists() {
        suffix += 1;
        temp_path = parent.join(format!(".tmp-{}-{suffix}", cranklink::platform::now_ms()));
    }
    let write_res = (|| -> Result<()> {
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temp_path)?;
        f.write_all(bytes)?;
        f.sync_all()?;
        Ok(())
    })();
    if let Err(err) = write_res {
        let _ = fs::remove_file(&temp_path);
        return Err(err);
    }
    if let Err(err) = fs::rename(&temp_path, path) {
        let _ = fs::remove_file(&temp_path);
        return Err(err.into());
    }
    Ok(())
}

struct FlashJournal {
    path: PathBuf,
}

impl FlashJournal {
    fn open(directory: &Path, serial: &str, op: &str) -> Result<Self> {
        let dir = ensure_subdir(directory, JOURNALS_DIR)?;
        let path = dir.join(format!(
            "flash-{op}-{serial}-{}.journal.jsonl",
            cranklink::platform::now_ms()
        ));
        Ok(Self { path })
    }

    fn record(&self, stage: &str, data: &Value) -> Result<()> {
        let mut file = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.path)?;
        let line = serde_json::to_string(&json!({
            "timestamp_ms": cranklink::platform::now_ms(),
            "stage": stage,
            "data": data,
        }))?;
        writeln!(file, "{line}")?;
        file.sync_all()?;
        Ok(())
    }
}

fn inspection_json(fw: &Firmware) -> Value {
    let speed_info = if fw.metadata.kind == FirmwareKind::DcasX {
        speed_patch::inspect_image(&fw.data)
            .ok()
            .map(|s| serde_json::to_value(s).unwrap_or(Value::Null))
    } else {
        None
    };
    json!({
        "kind": fw.metadata.kind,
        "version": fw.metadata.version.to_string(),
        "compatibility_version": fw.metadata.compatibility_version.to_string(),
        "series": fw.metadata.series,
        "unit": fw.metadata.unit,
        "board": fw.metadata.board,
        "encrypted": fw.metadata.encrypted,
        "size": fw.metadata.decoded_bytes,
        "source_sha256": fw.metadata.source_sha256,
        "decoded_sha256": fw.metadata.decoded_sha256,
        "checksum": fw.metadata.checksum,
        "speed_patch": speed_info,
    })
}

pub(crate) fn list_dumps(directory: &Path) -> Result<Value> {
    let dir = ensure_subdir(directory, DUMPS_DIR)?;
    let mut entries = Vec::new();
    for entry in fs::read_dir(&dir)? {
        let entry = entry?;
        if !entry.file_type()?.is_file() {
            continue;
        }
        let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        if !valid_firmware_filename(&name) {
            continue;
        }
        let path = entry.path();
        if let Ok(fw) = Firmware::load(&path) {
            let mut item = inspection_json(&fw);
            item["file"] = json!(name);
            entries.push(item);
        }
    }
    entries.sort_by(|a, b| {
        b["file"]
            .as_str()
            .unwrap_or("")
            .cmp(a["file"].as_str().unwrap_or(""))
    });
    Ok(json!({ "dumps": entries }))
}

pub(crate) fn inspect_file(directory: &Path, source: &str, filename: &str) -> Result<Value> {
    let path = resolve_firmware_file(directory, source, filename)?;
    let raw = cranklink::storage::read_bounded(&path, MAX_FIRMWARE_FILE_BYTES)?;
    let fw = Firmware::from_bytes(&raw)?;
    let mut out = inspection_json(&fw);
    out["file"] = json!(filename);
    out["source"] = json!(source);
    Ok(out)
}

fn parse_serial_bytes(serial: &str) -> Result<[u8; 6]> {
    let decoded = hex::decode(serial).context("invalid motor serial hex")?;
    decoded
        .try_into()
        .map_err(|_| anyhow::anyhow!("motor serial must be 6 bytes"))
}

fn parse_version_str(v: &str) -> Result<Version> {
    let parts: Vec<u8> = v
        .split('.')
        .map(|p| p.parse::<u8>())
        .collect::<std::result::Result<_, _>>()
        .with_context(|| format!("invalid version string {v:?}"))?;
    let arr: [u8; 4] = parts
        .try_into()
        .map_err(|_| anyhow::anyhow!("version {v:?} must have 4 components"))?;
    Ok(Version(arr))
}

fn save_pre_flash_backup(active: &mut Active, directory: &Path, live: &Motor) -> Result<PathBuf> {
    let dir = ensure_subdir(directory, JOURNALS_DIR)?;
    let path = dir.join(format!(
        "pre-flash-{}-{}.backup.json",
        live.serial,
        cranklink::platform::now_ms()
    ));
    let snap = settings::read_ebike_for_model(active.session.commands_mut(), live.slot, live.model);
    let payload = serde_json::to_vec_pretty(&json!({
        "format": "cranklink-pre-flash-backup-v1",
        "serial": live.serial,
        "model": live.model_name,
        "settings_model": live.model.slug(),
        "dcas_version": live.dcas_version,
        "rx_version": live.rx_version,
        "snapshot": snap,
    }))?;
    write_atomic_file(&path, &payload)?;
    Ok(path)
}

fn refresh_live_motor(active: &mut Active, require_master: bool) -> Result<Motor> {
    let session = active.session.ble_session_mut()?;
    session.resume_settings_command(require_master || session.is_master_routing())?;
    let identity = session.start(Some(active.motor.slot))?;
    let live = read_identity(session, &identity)?;
    active.motor.check_same(&live)?;
    active.motor = live.clone();
    Ok(live)
}

fn emit_progress(env: &mut JNIEnv<'_>, gatt: &JObject<'_>, stage: &str, done: usize, total: usize) {
    crate::java_gatt::JavaGatt::emit_progress(env, gatt, stage, done, total);
}

pub(crate) fn read_flash(
    env: &mut JNIEnv<'_>,
    gatt: &JObject<'_>,
    active: &mut Active,
    directory: &Path,
) -> Result<Value> {
    let live = refresh_live_motor(active, false)?;
    let bytes = {
        let session = active.session.ble_session_mut()?;
        session.read_dcasx_application_flash(live.slot, live.series, |done, total| {
            emit_progress(env, gatt, "read_flash", done, total)
        })?
    };
    let fw = Firmware::from_bytes(&bytes)?;
    let insp = speed_patch::inspect_image(&fw.data)?;
    let dumps_dir = ensure_subdir(directory, DUMPS_DIR)?;
    let sha_short = &fw.metadata.decoded_sha256[..8];
    let filename = format!(
        "dump-{}-{}-{}.bin",
        live.serial, fw.metadata.version, sha_short
    );
    let dump_path = dumps_dir.join(&filename);
    write_atomic_file(&dump_path, &bytes)?;

    active
        .session
        .ble_session_mut()?
        .pause_settings_command()
        .context("pause motor after flash readback")?;

    let mut out = inspection_json(&fw);
    out["file"] = json!(filename);
    out["serial"] = json!(live.serial);
    out["speed_patch"] = serde_json::to_value(insp)?;
    Ok(out)
}

fn flash_dcas_image(
    env: &mut JNIEnv<'_>,
    gatt: &JObject<'_>,
    active: &mut Active,
    directory: &Path,
    live: &Motor,
    dcas_fw: &Firmware,
    rx_fw: Option<&Firmware>,
    allow_unverified_model: bool,
    journal: &FlashJournal,
) -> Result<Value> {
    ensure!(
        active.session.ble_session_mut()?.is_master_routing(),
        "BLE firmware flashing requires a master-routed gateway session"
    );
    ensure!(
        dcas_fw.metadata.kind.is_dcas(),
        "expected a DCAS application image"
    );
    if let Some(m) = rx_fw {
        dcas_fw.validate_companion(m)?;
    } else {
        let live_rx = parse_version_str(&live.rx_version)?;
        dcas_fw.validate_companion_version(live_rx)?;
    }

    let expected_serial = parse_serial_bytes(&live.serial)?;
    let pre_backup = save_pre_flash_backup(active, directory, live)?;
    journal.record(
        "settings-backup",
        &json!({"path": pre_backup.display().to_string(), "serial": live.serial}),
    )?;

    let session = active.session.ble_session_mut()?;
    if rx_fw.is_some() {
        let mut probe_link =
            session.motor_firmware_with_policy(&expected_serial, allow_unverified_model)?;
        let rx_boot = match probe_link.enter_rx() {
            Ok(boot) => boot,
            Err(e) => {
                let _ = probe_link.application_return();
                return Err(e);
            }
        };
        journal.record("rx-boot-before", &json!(rx_boot))?;
        probe_link.reset_rx()?;
        probe_link.application_return()?;
        let checked_id = session.start(Some(live.slot))?;
        let checked = read_identity(session, &checked_id)?;
        live.check_same(&checked)?;
    }

    let mut link = session.motor_firmware_with_policy(&expected_serial, allow_unverified_model)?;
    let boot = link.enter_dcas()?;
    journal.record("dcas-boot-before", &json!(boot))?;

    let guard = (|| -> Result<_> {
        ensure!(boot.serial == expected_serial, "boot serial changed");
        dcas_fw.validate_target_with_policy(
            boot.series,
            boot.unit,
            boot.board,
            Version(boot.version),
            allow_unverified_model,
        )
    })();
    if let Err(err) = guard {
        let _ = link.reset_dcas();
        let _ = link.application_return();
        return Err(err);
    }

    journal.record("dcas-destructive-start", &json!(dcas_fw.metadata))?;
    let d_receipt = link.flash_dcas(&dcas_fw.data, &boot, |done, total| {
        emit_progress(env, gatt, "flash_dcas", done, total)
    })?;
    journal.record("dcas-finish-and-reset", &json!(d_receipt))?;
    link.application_return()?;

    let mut rx_receipt = None;
    if let Some(m) = rx_fw {
        let mut rx_link =
            session.motor_firmware_with_policy(&expected_serial, allow_unverified_model)?;
        let rx_boot = match rx_link.enter_rx() {
            Ok(boot) => boot,
            Err(e) => {
                let _ = rx_link.application_return();
                return Err(e);
            }
        };
        journal.record("rx-destructive-start", &json!(m.metadata))?;
        let receipt = rx_link.flash_rx(m, rx_boot, |done, total| {
            emit_progress(env, gatt, "flash_rx", done, total)
        })?;
        journal.record("rx-finish-and-reset", &json!(receipt))?;
        rx_link.application_return()?;
        rx_receipt = Some(receipt);
    }

    let post_identity = session
        .start(Some(live.slot))
        .ok()
        .and_then(|id| read_identity(session, &id).ok());
    if let Some(ref post) = post_identity {
        let _ = journal.record("verified", &post.json(true, "ble"));
    }

    Ok(json!({
        "flashed": true,
        "restart_bike": true,
        "serial": live.serial,
        "dcas_receipt": d_receipt,
        "rx_receipt": rx_receipt,
        "post_identity": post_identity.as_ref().map(|m| m.json(true, "ble")),
        "journal": journal.path.file_name().and_then(|s| s.to_str()),
        "backup": pre_backup.file_name().and_then(|s| s.to_str()),
        "backups": list_backups(directory)?,
    }))
}

pub(crate) fn patch_and_flash(
    env: &mut JNIEnv<'_>,
    gatt: &JObject<'_>,
    active: &mut Active,
    directory: &Path,
    dump_file: &str,
    action: &str,
    speed_limit_raw: Option<u16>,
    allow_unverified_model: bool,
) -> Result<Value> {
    let live = refresh_live_motor(active, true)?;
    let path = resolve_firmware_file(directory, "dump", dump_file)?;
    let raw = cranklink::storage::read_bounded(&path, MAX_FIRMWARE_FILE_BYTES)?;
    let dump_fw = Firmware::from_bytes(&raw)?;
    ensure!(
        dump_fw.metadata.series == live.series && dump_fw.metadata.unit == live.unit,
        "dump image does not match connected motor series/unit"
    );

    let (patched_bytes, report) = match action {
        "speed_limit" => {
            let speed = speed_limit_raw.context("speed_limit_raw is required")?;
            speed_patch::patch_speed_limit(&dump_fw.data, speed)?
        }
        "restore_stock" => speed_patch::restore_stock_speed_limit(&dump_fw.data)?,
        other => bail!("unsupported patch action {other:?}"),
    };
    let patched_fw = Firmware::from_bytes(&patched_bytes)?;
    let journal = FlashJournal::open(directory, &live.serial, "patch")?;
    journal.record(
        "inputs",
        &json!({
            "action": action,
            "dump_file": dump_file,
            "patch_report": report,
            "allow_unverified_model": allow_unverified_model,
        }),
    )?;

    let mut res = flash_dcas_image(
        env,
        gatt,
        active,
        directory,
        &live,
        &patched_fw,
        None,
        allow_unverified_model,
        &journal,
    )?;
    res["patch_report"] = json!(report);
    Ok(res)
}

pub(crate) fn flash_file(
    env: &mut JNIEnv<'_>,
    gatt: &JObject<'_>,
    active: &mut Active,
    directory: &Path,
    dcas_file: &str,
    rx_file: Option<&str>,
    allow_unverified_model: bool,
) -> Result<Value> {
    let live = refresh_live_motor(active, true)?;
    let d_path = resolve_firmware_file(directory, "staging", dcas_file)?;
    let d_raw = cranklink::storage::read_bounded(&d_path, MAX_FIRMWARE_FILE_BYTES)?;
    let d_fw = Firmware::from_bytes(&d_raw)?;

    let m_fw = if let Some(rx_name) = rx_file {
        let m_path = resolve_firmware_file(directory, "staging", rx_name)?;
        let m_raw = cranklink::storage::read_bounded(&m_path, MAX_FIRMWARE_FILE_BYTES)?;
        let m = Firmware::from_bytes(&m_raw)?;
        ensure!(
            m.metadata.kind == FirmwareKind::Renesas,
            "companion file must be a Renesas M firmware image"
        );
        Some(m)
    } else {
        None
    };

    let journal = FlashJournal::open(directory, &live.serial, "file")?;
    journal.record(
        "inputs",
        &json!({
            "dcas_file": dcas_file,
            "rx_file": rx_file,
            "dcas": d_fw.metadata,
            "rx": m_fw.as_ref().map(|m| &m.metadata),
            "allow_unverified_model": allow_unverified_model,
        }),
    )?;

    flash_dcas_image(
        env,
        gatt,
        active,
        directory,
        &live,
        &d_fw,
        m_fw.as_ref(),
        allow_unverified_model,
        &journal,
    )
}

pub(crate) fn finish_flash_session() -> Result<()> {
    close_active()
}
