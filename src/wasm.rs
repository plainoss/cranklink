//! The browser runs the same synchronous CLI in a dedicated worker. Host RPC
//! bridges WebUSB, Web Serial, Web Bluetooth and durable browser files; no
//! firmware logic lives in JS.
use serde_json::json;
use wasm_bindgen::prelude::*;

thread_local! {
    static BLE_SESSION: std::cell::RefCell<Option<crate::ble::BleSession>> = const { std::cell::RefCell::new(None) };
}
pub(crate) fn take_ble_session() -> Option<crate::ble::BleSession> {
    BLE_SESSION.with(|slot| slot.borrow_mut().take())
}
pub(crate) fn take_ble_session_with_trace(
    trace: Option<&std::path::Path>,
) -> anyhow::Result<Option<crate::ble::BleSession>> {
    BLE_SESSION.with(|slot| {
        let mut slot = slot.borrow_mut();
        if let Some(session) = slot.as_mut() {
            session.configure_command_trace(trace)?;
        }
        Ok(slot.take())
    })
}
pub(crate) fn retain_ble_session(session: crate::ble::BleSession) {
    BLE_SESSION.with(|slot| *slot.borrow_mut() = Some(session));
}
pub(crate) fn end_ble_session() -> anyhow::Result<()> {
    if let Some(mut session) = take_ble_session() {
        let stopped = session.stop();
        let closed = session.close();
        stopped?;
        closed?;
    }
    Ok(())
}

/// A panic traps without unwinding and the default hook writes nowhere in the
/// browser, so report the message and location before the trap.
#[wasm_bindgen(start)]
pub fn start() {
    std::panic::set_hook(Box::new(|info| {
        host_emit("stderr", &format!("error: {info}\n"))
    }));
}

#[wasm_bindgen]
pub fn disconnect_ble() -> i32 {
    match end_ble_session() {
        Ok(()) => 0,
        Err(error) => {
            host_emit("stderr", &format!("error: {error:#}\n"));
            1
        }
    }
}

#[wasm_bindgen(raw_module = "../host.js")]
extern "C" {
    #[wasm_bindgen(catch)]
    pub fn host_call(op: &str, payload: &[u8], timeout_ms: u32) -> Result<Vec<u8>, JsValue>;
    pub fn host_emit(stream: &str, text: &str);
    pub fn host_now_ms() -> f64;
    pub fn host_sleep(milliseconds: u32);
}

pub fn rpc(op: &str, payload: &[u8], timeout_ms: u32) -> std::io::Result<Vec<u8>> {
    host_call(op, payload, timeout_ms).map_err(|e| {
        std::io::Error::other(
            e.as_string()
                .unwrap_or_else(|| format!("browser host operation {op} failed: {e:?}")),
        )
    })
}

/// Existing CLI entrypoint; kept unchanged for backwards compatibility.
#[wasm_bindgen]
pub fn run(args_json: &str) -> i32 {
    let result = serde_json::from_str::<Vec<String>>(args_json)
        .map_err(anyhow::Error::from)
        .and_then(crate::cli::execute);
    match result {
        Ok(()) => 0,
        Err(error) => {
            host_emit("stderr", &format!("error: {error:#}\n"));
            1
        }
    }
}

/// Execute a CLI command and return structured JSON result metadata, including
/// an explicit `uncertain_outcome` flag alongside the formatted error string.
#[wasm_bindgen]
pub fn run_structured(args_json: &str) -> String {
    let result = serde_json::from_str::<Vec<String>>(args_json)
        .map_err(anyhow::Error::from)
        .and_then(crate::cli::execute);
    match result {
        Ok(()) => json!({
            "ok": true,
            "code": 0,
            "error": null,
            "uncertain_outcome": false,
        })
        .to_string(),
        Err(error) => {
            let message = format!("{error:#}");
            host_emit("stderr", &format!("error: {message}\n"));
            json!({
                "ok": false,
                "code": 1,
                "error": message,
                "uncertain_outcome": crate::domain::is_uncertain_outcome_error(&message),
            })
            .to_string()
        }
    }
}

/// Synchronous pure-Rust domain query dispatcher (no transport I/O).
/// Returns JSON `{"ok": true, "data": ...}` or `{"ok": false, "error": "..."}`.
#[wasm_bindgen]
pub fn query_domain_json(request_json: &str) -> String {
    crate::domain::dispatch_domain_query(request_json).to_string()
}

/// Query live `17/1C` OEM torque bounds on the active retained BLE session for a modern motor.
/// Returns JSON `{"ok": true, "data": ModernTorqueBounds|null}` or `{"ok": false, "error": "..."}`.
#[wasm_bindgen]
pub fn query_torque_bounds(model_slug: &str, slot: Option<u8>) -> String {
    let model = match crate::settings::SettingsModel::from_name(model_slug) {
        Ok(model) => model,
        Err(error) => {
            return json!({
                "ok": false,
                "error": format!("{error:#}"),
            })
            .to_string();
        }
    };
    if !model.is_modern() {
        return json!({
            "ok": true,
            "data": null,
        })
        .to_string();
    }
    let Some(mut session) = take_ble_session() else {
        return json!({
            "ok": false,
            "error": "no active Bluetooth session available to query 17/1C torque bounds",
        })
        .to_string();
    };
    let master = session.is_master_routing();
    let result = (|| -> anyhow::Result<Option<crate::domain::ModernTorqueBounds>> {
        session.resume_settings_command(master)?;
        let identity = session.start(slot)?;
        Ok(crate::domain::read_modern_torque_bounds(
            &mut session,
            identity.slot,
            model,
        ))
    })();
    match result {
        Ok(bounds) => match session.pause_settings_command() {
            Ok(()) => {
                retain_ble_session(session);
                json!({
                    "ok": true,
                    "data": bounds,
                })
                .to_string()
            }
            Err(error) => {
                let _ = session.stop();
                let _ = session.close();
                json!({
                    "ok": false,
                    "error": format!("{error:#}"),
                })
                .to_string()
            }
        },
        Err(error) => {
            let _ = session.stop();
            let _ = session.close();
            json!({
                "ok": false,
                "error": format!("{error:#}"),
            })
            .to_string()
        }
    }
}
