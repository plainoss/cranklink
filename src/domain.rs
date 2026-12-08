//! Pure Rust domain rules, capability metadata, and combination/restore validation.
//!
//! Shared across the CLI, WebAssembly (`src/wasm.rs`), and Android (`android-app/native`)
//! so motor capabilities, modern torque bounds, destination/power limits, unwritable-value
//! checks, component classification, and BLE gateway routing stay single-sourced.

use crate::device::UnitCommands;
pub use crate::registry::{
    ble_gateway_prefers_normal_routing, classify_component_type, classify_unit_type,
    gateway_routing_for_model, gateway_routing_for_series, BleGatewayProfile, BleGatewayRouting,
    BLE_GATEWAY_PROFILES, MOTOR_FAMILIES,
};
use crate::settings::{self, SettingSpec, SettingsModel};
use anyhow::{ensure, Context, Result};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::BTreeMap;

/// Structured capabilities for a motor settings model (and optional firmware version).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MotorCapabilities {
    pub model_slug: &'static str,
    pub model_name: &'static str,
    pub is_modern: bool,
    pub supports_speed_limit: bool,
    pub supports_profiles: bool,
    pub supports_legacy_assist_presets: bool,
    pub allows_normal_ble_regulation_writes: Option<bool>,
    pub supported_destinations: Vec<u8>,
}

/// Compute declarative capabilities for a settings model and optional firmware version.
pub fn motor_capabilities(model: SettingsModel, firmware: Option<&str>) -> MotorCapabilities {
    let specs = settings::schema_for_model(model);
    let supports_speed_limit = specs.iter().any(|s| s.name == "speed-limit");
    let supports_profiles = specs.iter().any(|s| s.name.starts_with("profile1."));
    let supports_legacy_assist_presets =
        matches!(model, SettingsModel::E8000 | SettingsModel::E7000);
    let allows_normal_ble_regulation_writes =
        if matches!(model, SettingsModel::E8000 | SettingsModel::E8000Pre41) {
            Some(
                firmware
                    .is_some_and(crate::motor_support::e8000_allows_normal_ble_regulation_writes),
            )
        } else {
            None
        };
    let supported_destinations = specs
        .iter()
        .find(|s| s.name == "destination")
        .map(|s| {
            s.choices
                .iter()
                .filter_map(|&v| u8::try_from(v).ok())
                .collect()
        })
        .unwrap_or_default();
    MotorCapabilities {
        model_slug: model.slug(),
        model_name: model.name(),
        is_modern: model.is_modern(),
        supports_speed_limit,
        supports_profiles,
        supports_legacy_assist_presets,
        allows_normal_ble_regulation_writes,
        supported_destinations,
    }
}

/// Verified or unverified modern basic-mode torque bounds from `17/1C`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ModernTorqueBounds {
    pub torque_minimum: u8,
    pub torque_maximum: u8,
    pub verified: bool,
    pub levels: Option<Vec<i64>>,
    pub eco: Option<Vec<i64>>,
    pub trail: Option<Vec<i64>>,
    pub boost: Option<Vec<i64>>,
    pub reason: Option<String>,
}

/// Evaluate OEM torque bounds `(minimum, maximum)` against the verified modern torque tables.
///
/// Unverified bounds (for example EP500 20..60 Nm) return `verified: false` and `levels: None`
/// rather than interpolating guessed levels.
pub fn modern_torque_bounds(minimum: u8, maximum: u8) -> ModernTorqueBounds {
    match settings::modern_torque_levels(minimum, maximum) {
        Ok(levels) => ModernTorqueBounds {
            torque_minimum: minimum,
            torque_maximum: maximum,
            verified: true,
            eco: Some(levels[..8].to_vec()),
            trail: Some(levels.to_vec()),
            boost: Some(levels[2..].to_vec()),
            levels: Some(levels.to_vec()),
            reason: None,
        },
        Err(error) => ModernTorqueBounds {
            torque_minimum: minimum,
            torque_maximum: maximum,
            verified: false,
            levels: None,
            eco: None,
            trail: None,
            boost: None,
            reason: Some(error.to_string()),
        },
    }
}

/// Query live `17/1C` OEM torque bounds for a modern motor (`ep600`, `ep801`, `ep500`).
/// Returns `None` for non-modern motors or when the `17/1C` reply is unavailable/short.
pub fn read_modern_torque_bounds(
    session: &mut dyn UnitCommands,
    slot: u8,
    model: SettingsModel,
) -> Option<ModernTorqueBounds> {
    if !model.is_modern() {
        return None;
    }
    let reply = session.command(slot, 0x17, 0x1c, &[0], 0x1e).ok()?;
    if reply.len() < 2 {
        return None;
    }
    Some(modern_torque_bounds(reply[0], reply[1]))
}

/// Permitted speed-limit range in km/h for `(model, destination)`, or `None` if unsupported.
pub fn destination_speed_range_kmh(model: SettingsModel, destination: u8) -> Option<(f64, f64)> {
    settings::destination_speed_range(model, destination)
        .map(|(min, max)| (min as f64 / 100.0, max as f64 / 100.0))
}

/// Validate a destination-dependent setting (`speed-limit` in km/h or `max-power.*` in W)
/// against a destination code. Enforces `destination == 3 => max-power.* <= 400`.
pub fn validate_destination_limit_value(
    model: SettingsModel,
    name: &str,
    value: f64,
    destination: u8,
) -> Result<()> {
    let lower = name.to_ascii_lowercase();
    if lower == "speed-limit" {
        let raw = (value * 100.0).round() as i64;
        let Some((min, max)) = settings::destination_speed_range(model, destination) else {
            anyhow::bail!(
                "unsupported destination {destination} for speed-limit on {}",
                model.name()
            );
        };
        ensure!(
            (min..=max).contains(&raw),
            "destination {destination} permits {}..{} km/h",
            min / 100,
            max / 100
        );
    } else if lower.starts_with("max-power.") {
        ensure!(
            destination != 3 || value <= 400.0,
            "destination 3 limits maximum power to 400 W"
        );
    }
    Ok(())
}

fn value_as_f64(value: &Value) -> Option<f64> {
    match value {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => s.trim().parse::<f64>().ok(),
        _ => None,
    }
}

fn value_as_u8(value: &Value) -> Option<u8> {
    let n = value_as_f64(value)?;
    if !n.is_finite() || n.fract() != 0.0 || !(0.0..=255.0).contains(&n) {
        return None;
    }
    Some(n as u8)
}

fn normalize_map(input: &BTreeMap<String, Value>) -> BTreeMap<String, Value> {
    input
        .iter()
        .map(|(k, v)| (k.to_ascii_lowercase(), v.clone()))
        .collect()
}

/// Validate cross-setting constraints for a set of staged changes against live values.
/// Returns a list of human-readable violation messages (empty when valid).
pub fn validate_combination(
    model: SettingsModel,
    live: &BTreeMap<String, Value>,
    changes: &BTreeMap<String, Value>,
    torque_bounds: Option<(u8, u8)>,
) -> Vec<String> {
    let mut errors = Vec::new();
    let live = normalize_map(live);
    let changes = normalize_map(changes);

    if changes.contains_key("maintenance-date")
        && ["maintenance-year", "maintenance-month", "maintenance-day"]
            .iter()
            .any(|k| changes.contains_key(*k))
    {
        errors.push(
            "Change maintenance-date or its individual year/month/day fields in one save, not both."
                .into(),
        );
    }

    let mut effective = live.clone();
    for (k, v) in &changes {
        effective.insert(k.clone(), v.clone());
    }

    let destination = effective.get("destination").and_then(value_as_u8);
    let dest_changed = changes.contains_key("destination");
    let specs = settings::schema_for_model(model);
    let has_speed_limit = specs.iter().any(|s| s.name == "speed-limit");

    if has_speed_limit && (dest_changed || changes.contains_key("speed-limit")) {
        if let (Some(dest), Some(speed)) = (
            destination,
            effective.get("speed-limit").and_then(value_as_f64),
        ) {
            if let Err(err) = validate_destination_limit_value(model, "speed-limit", speed, dest) {
                errors.push(err.to_string());
            }
        }
    }

    for mode in ["eco", "trail", "boost"] {
        let key = format!("max-power.{mode}");
        if dest_changed || changes.contains_key(&key) {
            if let (Some(dest), Some(power)) =
                (destination, effective.get(&key).and_then(value_as_f64))
            {
                if let Err(err) = validate_destination_limit_value(model, &key, power, dest) {
                    errors.push(err.to_string());
                }
            }
        }
    }

    let min_torque = effective.get("torque-minimum").and_then(value_as_f64);
    let max_torque = effective.get("torque-maximum").and_then(value_as_f64);
    if let (Some(min_t), Some(max_t)) = (min_torque, max_torque) {
        if min_t > max_t {
            errors.push("minimum torque exceeds maximum".into());
        }
    }

    for (name, val) in &changes {
        if !name.contains(".torque") {
            continue;
        }
        let Some(torque) = value_as_f64(val) else {
            continue;
        };
        if let Some(min_t) = min_torque {
            if torque < min_t {
                errors.push(format!(
                    "{name} ({torque} Nm) is below minimum torque ({min_t} Nm)"
                ));
            }
        }
        if let Some(max_t) = max_torque {
            if torque > max_t {
                errors.push(format!(
                    "{name} ({torque} Nm) is above maximum torque ({max_t} Nm)"
                ));
            }
        }
        if model.is_modern() {
            if let Some((min_b, max_b)) = torque_bounds {
                let bounds = modern_torque_bounds(min_b, max_b);
                if !bounds.verified {
                    if let Some(reason) = bounds.reason {
                        errors.push(reason);
                    }
                } else {
                    let allowed = if name.contains(".eco.") {
                        bounds.eco.as_deref()
                    } else if name.contains(".boost.") {
                        bounds.boost.as_deref()
                    } else {
                        bounds.trail.as_deref()
                    };
                    let rounded = torque.round() as i64;
                    if let Some(allowed) = allowed {
                        if (torque - rounded as f64).abs() > 1e-6 || !allowed.contains(&rounded) {
                            errors.push(format!(
                                "{name} must match this model's basic-mode levels {allowed:?} Nm"
                            ));
                        }
                    }
                }
            }
        }
    }

    errors
}

/// A value that cannot be written back cleanly under the model's schema or destination rules.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct UnwritableValue {
    pub name: String,
    pub reason: String,
}

fn value_to_input_string(value: &Value) -> Option<String> {
    match value {
        Value::Null => Some("unset".to_string()),
        Value::String(s) => {
            if s.is_empty() {
                Some("unset".to_string())
            } else {
                Some(s.clone())
            }
        }
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

fn is_restorable_custom_assist(spec: &SettingSpec, value: &Value) -> bool {
    matches!(spec.name.as_str(), "boost-level" | "trail-level")
        && value.as_str().is_some_and(|text| {
            text.strip_prefix("custom (")
                .and_then(|rest| rest.strip_suffix("%)"))
                .and_then(|pct| pct.parse::<u16>().ok())
                .is_some_and(|pct| pct <= 300)
        })
}

/// Identify any setting in `candidate_values` whose value cannot be written back under `model`
/// (taking into account the combined destination + limit values when multiple settings are restored together).
pub fn unwritable_values(
    model: SettingsModel,
    live: &BTreeMap<String, Value>,
    candidate_values: &BTreeMap<String, Value>,
) -> Vec<UnwritableValue> {
    let specs = settings::schema_for_model(model);
    let live = normalize_map(live);
    let candidates = normalize_map(candidate_values);
    let live_dest = live.get("destination").and_then(value_as_u8);
    let mut unwritable = Vec::new();

    for (name, value) in &candidates {
        let Some(spec) = specs.iter().find(|s| s.name == *name) else {
            continue;
        };
        if !is_restorable_custom_assist(spec, value) {
            if let Some(input) = value_to_input_string(value) {
                if let Err(err) = settings::validate_input(spec, &input) {
                    unwritable.push(UnwritableValue {
                        name: spec.name.clone(),
                        reason: err.to_string(),
                    });
                    continue;
                }
            }
        }

        if name == "destination" {
            if let Some(target_dest) = value_as_u8(value) {
                // Check every live destination-limited setting NOT being changed alongside destination.
                for (other_name, other_val) in &live {
                    if candidates.contains_key(other_name) {
                        continue;
                    }
                    if let Some(num) = value_as_f64(other_val) {
                        if let Err(err) =
                            validate_destination_limit_value(model, other_name, num, target_dest)
                        {
                            unwritable.push(UnwritableValue {
                                name: spec.name.clone(),
                                reason: format!("{other_name}: {err}"),
                            });
                            break;
                        }
                    }
                }
            }
        } else if let Some(dest) = candidates
            .get("destination")
            .and_then(value_as_u8)
            .or(live_dest)
        {
            if let Some(num) = value_as_f64(value) {
                if let Err(err) = validate_destination_limit_value(model, name, num, dest) {
                    unwritable.push(UnwritableValue {
                        name: spec.name.clone(),
                        reason: err.to_string(),
                    });
                }
            }
        }
    }

    unwritable
}

/// True when an error string indicates a write/flash/transport outcome may be uncertain.
pub fn is_uncertain_outcome_error(message: &str) -> bool {
    let lower = message.to_ascii_lowercase();
    lower.contains("outcome may be uncertain") || lower.contains("outcome uncertain")
}

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "kebab-case")]
enum DomainRequest {
    MotorCapabilities {
        model: String,
        #[serde(default)]
        firmware: Option<String>,
    },
    ModernTorqueBounds {
        minimum: u8,
        maximum: u8,
    },
    ClassifyComponent {
        model: String,
    },
    GatewayRouting {
        #[serde(default)]
        series: Option<u8>,
        #[serde(default)]
        gateway_model: Option<String>,
    },
    ValidateCombination {
        model: String,
        #[serde(default)]
        live: BTreeMap<String, Value>,
        #[serde(default)]
        changes: BTreeMap<String, Value>,
        #[serde(default)]
        torque_bounds: Option<[u8; 2]>,
    },
    UnwritableValues {
        model: String,
        #[serde(default)]
        live: BTreeMap<String, Value>,
        #[serde(default)]
        values: BTreeMap<String, Value>,
    },
    Registry,
}

/// Dispatch a JSON domain query synchronously without touching any transport.
/// Returns `{"ok": true, "data": ...}` or `{"ok": false, "error": ...}`.
pub fn dispatch_domain_query(request_json: &str) -> Value {
    match dispatch_domain_query_inner(request_json) {
        Ok(data) => json!({ "ok": true, "data": data }),
        Err(error) => json!({ "ok": false, "error": format!("{error:#}") }),
    }
}

fn dispatch_domain_query_inner(request_json: &str) -> Result<Value> {
    let request: DomainRequest =
        serde_json::from_str(request_json).context("invalid domain query JSON")?;
    match request {
        DomainRequest::MotorCapabilities { model, firmware } => {
            let model = SettingsModel::from_name(&model)?;
            Ok(serde_json::to_value(motor_capabilities(
                model,
                firmware.as_deref(),
            ))?)
        }
        DomainRequest::ModernTorqueBounds { minimum, maximum } => Ok(serde_json::to_value(
            modern_torque_bounds(minimum, maximum),
        )?),
        DomainRequest::ClassifyComponent { model } => {
            Ok(json!({ "type": classify_component_type(&model) }))
        }
        DomainRequest::GatewayRouting {
            series,
            gateway_model,
        } => {
            let prefer_normal =
                ble_gateway_prefers_normal_routing(series, gateway_model.as_deref());
            let routing = if prefer_normal {
                BleGatewayRouting::NormalPreferred
            } else {
                BleGatewayRouting::MasterSupported
            };
            Ok(json!({
                "routing": routing,
                "prefer_normal": prefer_normal,
            }))
        }
        DomainRequest::ValidateCombination {
            model,
            live,
            changes,
            torque_bounds,
        } => {
            let model = SettingsModel::from_name(&model)?;
            let errors = validate_combination(
                model,
                &live,
                &changes,
                torque_bounds.map(|[min, max]| (min, max)),
            );
            Ok(json!({
                "valid": errors.is_empty(),
                "errors": errors,
            }))
        }
        DomainRequest::UnwritableValues {
            model,
            live,
            values,
        } => {
            let model = SettingsModel::from_name(&model)?;
            let list = unwritable_values(model, &live, &values);
            Ok(json!({ "unwritable": list }))
        }
        DomainRequest::Registry => Ok(json!({
            "motors": MOTOR_FAMILIES,
            "gateways": BLE_GATEWAY_PROFILES,
        })),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn modern_torque_bounds_verifies_85_and_50_and_rejects_ep500_60() {
        let b85 = modern_torque_bounds(20, 85);
        assert!(b85.verified);
        assert_eq!(b85.eco.as_ref().unwrap().len(), 8);
        assert_eq!(b85.trail.as_ref().unwrap().len(), 10);
        assert_eq!(b85.boost.as_ref().unwrap().len(), 8);

        let b50 = modern_torque_bounds(20, 50);
        assert!(b50.verified);
        assert_eq!(
            b50.trail.as_deref(),
            Some(&[20, 24, 27, 30, 33, 36, 40, 43, 46, 50][..])
        );

        let b60 = modern_torque_bounds(20, 60);
        assert!(!b60.verified);
        assert!(b60.levels.is_none());
        assert!(b60.reason.as_deref().unwrap().contains("20..60"));
    }

    #[test]
    fn destination_3_enforces_400w_max_power_limit() {
        let live = BTreeMap::from([
            ("destination".into(), json!(0)),
            ("max-power.boost".into(), json!(500)),
        ]);
        let changes = BTreeMap::from([("destination".into(), json!(3))]);
        let errors = validate_combination(SettingsModel::Ep800Crg, &live, &changes, None);
        assert!(
            errors.iter().any(|e| e.contains("400 W")),
            "expected 400 W error, got {errors:?}"
        );

        let valid_changes = BTreeMap::from([
            ("destination".into(), json!(3)),
            ("max-power.boost".into(), json!(400)),
        ]);
        assert!(
            validate_combination(SettingsModel::Ep800Crg, &live, &valid_changes, None).is_empty()
        );
    }

    #[test]
    fn unwritable_values_handles_single_and_multi_file_destination_restores() {
        let live = BTreeMap::from([
            ("destination".into(), json!(1)),
            ("speed-limit".into(), json!(32)),
        ]);
        // Single-file destination restore to EU (0) while live speed-limit is 32 km/h -> unwritable
        let single = BTreeMap::from([("destination".into(), json!(0))]);
        let single_res = unwritable_values(SettingsModel::Ep800Crg, &live, &single);
        assert_eq!(single_res.len(), 1);
        assert_eq!(single_res[0].name, "destination");

        // Multi-file restore with destination=0 AND speed-limit=25 -> writable!
        let combined = BTreeMap::from([
            ("destination".into(), json!(0)),
            ("speed-limit".into(), json!(25)),
        ]);
        assert!(unwritable_values(SettingsModel::Ep800Crg, &live, &combined).is_empty());
    }

    #[test]
    fn domain_query_dispatcher_handles_all_operations() {
        let res = dispatch_domain_query(r#"{"op":"classify-component","model":"MU-UR500"}"#);
        assert_eq!(res["ok"], true);
        assert_eq!(res["data"]["type"], "Hub motor unit");

        let res = dispatch_domain_query(
            r#"{"op":"gateway-routing","series":35,"gateway_model":"SC-E7000"}"#,
        );
        assert_eq!(res["ok"], true);
        assert_eq!(res["data"]["prefer_normal"], true);
        assert_eq!(res["data"]["routing"], "normal-preferred");

        let res =
            dispatch_domain_query(r#"{"op":"modern-torque-bounds","minimum":20,"maximum":60}"#);
        assert_eq!(res["ok"], true);
        assert_eq!(res["data"]["verified"], false);

        let res = dispatch_domain_query(
            r#"{"op":"motor-capabilities","model":"e8000","firmware":"4.9.0.0"}"#,
        );
        assert_eq!(res["ok"], true);
        assert_eq!(res["data"]["allows_normal_ble_regulation_writes"], false);

        let res = dispatch_domain_query(r#"{"op":"registry"}"#);
        assert_eq!(res["ok"], true);
        assert!(!res["data"]["motors"].as_array().unwrap().is_empty());
        assert!(!res["data"]["gateways"].as_array().unwrap().is_empty());
    }

    #[test]
    fn uncertain_outcome_classifier_matches_both_wordings() {
        assert!(is_uncertain_outcome_error(
            "setting write failed; outcome may be uncertain, inspect backup"
        ));
        assert!(is_uncertain_outcome_error(
            "USB write outcome uncertain: timeout"
        ));
        assert!(!is_uncertain_outcome_error(
            "setting destination is read-only"
        ));
    }
}
