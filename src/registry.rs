//! Single declarative source of truth for STEPS drive-unit families, BLE gateway
//! routing capabilities, and Shimano E-TUBE component-type classification.
//!
//! All motor admission checks (`UnitIdentity::is_motor`), BLE system detection
//! (`SystemDetection`), motor firmware flash profiles (`MOTOR_FLASH_PROFILES`),
//! product-attribute query policies (`motor_support::read_params`), and CLI/WASM/Android
//! component labeling read from this registry.

use crate::firmware::{FirmwareKind, VerificationTier, Version};
use serde::{Deserialize, Serialize};

/// Firmware programming profile for a supported STEPS drive-unit identity.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct MotorFlashProfile {
    pub family_name: &'static str,
    pub live_series: u8,
    pub live_unit: u8,
    pub fw_series: u8,
    pub fw_unit: u8,
    pub dcas_kind: FirmwareKind,
    pub allowed_boards: &'static [u8],
    pub min_dcas_bootloader: Version,
    pub verification_tier: VerificationTier,
}

/// Complete declarative record for a STEPS drive-unit series/unit entry.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct MotorFamily {
    pub family_name: &'static str,
    pub live_series: u8,
    pub live_unit: u8,
    pub fw_series: u8,
    pub fw_unit: u8,
    pub dcas_kind: FirmwareKind,
    pub allowed_boards: &'static [u8],
    pub min_dcas_bootloader: Version,
    pub verification_tier: VerificationTier,
    /// Whether the drive unit supports the 7-byte `16/7C` product discriminator query.
    pub has_product_params: bool,
    /// Whether the family uses the modern settings/authentication protocol (EP600/EP801/EP500).
    pub is_modern: bool,
    /// Default settings model slug, or `None` when named settings are not implemented (e.g. DU-E5000).
    pub default_settings_slug: Option<&'static str>,
}

macro_rules! define_motor_registry {
    (
        $(
            {
                family_name: $family_name:expr,
                live_series: $live_series:expr,
                live_unit: $live_unit:expr,
                fw_series: $fw_series:expr,
                fw_unit: $fw_unit:expr,
                dcas_kind: $dcas_kind:expr,
                allowed_boards: $allowed_boards:expr,
                min_dcas_bootloader: $min_dcas_bootloader:expr,
                verification_tier: $verification_tier:expr,
                has_product_params: $has_product_params:expr,
                is_modern: $is_modern:expr,
                default_settings_slug: $default_settings_slug:expr,
            }
        ),* $(,)?
    ) => {
        /// Authoritative table of supported STEPS drive-unit families.
        pub const MOTOR_FAMILIES: &[MotorFamily] = &[
            $(
                MotorFamily {
                    family_name: $family_name,
                    live_series: $live_series,
                    live_unit: $live_unit,
                    fw_series: $fw_series,
                    fw_unit: $fw_unit,
                    dcas_kind: $dcas_kind,
                    allowed_boards: $allowed_boards,
                    min_dcas_bootloader: $min_dcas_bootloader,
                    verification_tier: $verification_tier,
                    has_product_params: $has_product_params,
                    is_modern: $is_modern,
                    default_settings_slug: $default_settings_slug,
                },
            )*
        ];

        /// Flash profiles projected directly from [`MOTOR_FAMILIES`].
        pub const MOTOR_FLASH_PROFILES: &[MotorFlashProfile] = &[
            $(
                MotorFlashProfile {
                    family_name: $family_name,
                    live_series: $live_series,
                    live_unit: $live_unit,
                    fw_series: $fw_series,
                    fw_unit: $fw_unit,
                    dcas_kind: $dcas_kind,
                    allowed_boards: $allowed_boards,
                    min_dcas_bootloader: $min_dcas_bootloader,
                    verification_tier: $verification_tier,
                },
            )*
        ];
    };
}

define_motor_registry! {
    {
        family_name: "DU-EP800",
        live_series: 0x23,
        live_unit: 0x00,
        fw_series: 0x23,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::HardwareVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: Some("ep800-crg"),
    },
    {
        family_name: "DU-E6100",
        live_series: 0x20,
        live_unit: 0x00,
        fw_series: 0x20,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: Some("e6100"),
    },
    {
        family_name: "DU-E7000",
        live_series: 0x21,
        live_unit: 0x00,
        fw_series: 0x20,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: Some("e7000"),
    },
    {
        family_name: "DU-E5000",
        live_series: 0x22,
        live_unit: 0x00,
        fw_series: 0x22,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: None,
    },
    {
        family_name: "DU-EP600",
        live_series: 0x30,
        live_unit: 0x00,
        fw_series: 0x30,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: true,
        default_settings_slug: Some("ep600"),
    },
    {
        family_name: "DU-EP801",
        live_series: 0x35,
        live_unit: 0x00,
        fw_series: 0x30,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: true,
        default_settings_slug: Some("ep801"),
    },
    {
        family_name: "DU-EP500",
        live_series: 0x37,
        live_unit: 0x00,
        fw_series: 0x37,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: true,
        default_settings_slug: Some("ep500"),
    },
    {
        family_name: "DU-E5100",
        live_series: 0x38,
        live_unit: 0x00,
        fw_series: 0x38,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::DcasX,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([5, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: Some("e5100"),
    },
    {
        family_name: "DU-E8000",
        live_series: 0x12,
        live_unit: 0x00,
        fw_series: 0x12,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::Dcas2i,
        allowed_boards: &[1, 2],
        min_dcas_bootloader: Version([4, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: Some("e8000"),
    },
    {
        family_name: "DU-E6002",
        live_series: 0x15,
        live_unit: 0x00,
        fw_series: 0x15,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::Dcas2i,
        allowed_boards: &[1, 2],
        min_dcas_bootloader: Version([4, 0, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: Some("e6002"),
    },
    {
        family_name: "DU-E6001",
        live_series: 0x0a,
        live_unit: 0x00,
        fw_series: 0x0c,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::Dcas2,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([3, 2, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: false,
        is_modern: false,
        default_settings_slug: Some("e6001"),
    },
    {
        family_name: "DU-E6001",
        live_series: 0x0c,
        live_unit: 0x00,
        fw_series: 0x0c,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::Dcas2,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([3, 2, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: true,
        is_modern: false,
        default_settings_slug: Some("e6001"),
    },
    {
        family_name: "DU-E6000",
        live_series: 0x08,
        live_unit: 0x00,
        fw_series: 0x08,
        fw_unit: 0x00,
        dcas_kind: FirmwareKind::Dcas2,
        allowed_boards: &[1],
        min_dcas_bootloader: Version([3, 2, 0, 0]),
        verification_tier: VerificationTier::ProtocolVerified,
        has_product_params: false,
        is_modern: false,
        default_settings_slug: Some("e6000"),
    },
}

/// Di2 shifting-only bus-master series reported by BLE gateway metadata.
pub const SHIFTING_ONLY_MASTER_SERIES: &[u8] = &[0x10, 0x11, 0x25];

/// Look up a motor family by its live stock `(series, unit)` identity.
pub fn motor_family(live_series: u8, live_unit: u8) -> Option<&'static MotorFamily> {
    MOTOR_FAMILIES
        .iter()
        .find(|m| m.live_series == live_series && m.live_unit == live_unit)
}

/// True when `(series, unit)` identifies a recognized STEPS drive unit.
pub fn is_motor(series: u8, unit: u8) -> bool {
    motor_family(series, unit).is_some()
}

/// True when a BLE gateway's master series identifies a STEPS drive-unit family.
pub fn is_steps_master_series(series: u8) -> bool {
    is_motor(series, 0)
}

/// True when a BLE gateway's master series identifies a Di2 shifting-only power unit.
pub fn is_shifting_only_master_series(series: u8) -> bool {
    SHIFTING_ONLY_MASTER_SERIES.contains(&series)
}

/// True when the motor series supports the 7-byte `16/7C` product attribute query.
pub fn has_product_params(series: u8) -> bool {
    motor_family(series, 0).is_none_or(|m| m.has_product_params)
}

/// BLE gateway routing preference derived from observed interoperability behavior.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum BleGatewayRouting {
    /// Gateway supports BLE master routing for privileged settings and firmware relay.
    MasterSupported,
    /// Gateway prefers or requires normal/slave routing (e.g. SC-E8000, SC-E7000, EW-EN100).
    NormalPreferred,
}

/// Declarative BLE gateway capability record.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct BleGatewayProfile {
    pub series: u8,
    pub unit: u8,
    pub model: &'static str,
    pub routing: BleGatewayRouting,
    pub notes: &'static str,
}

/// Known Bluetooth LE E-TUBE gateways and their routing characteristics.
pub const BLE_GATEWAY_PROFILES: &[BleGatewayProfile] = &[
    BleGatewayProfile {
        series: 0x12,
        unit: 0x02,
        model: "SC-E8000",
        routing: BleGatewayRouting::NormalPreferred,
        notes: "Uses normal BLE routing to avoid bus-master arbitration issues.",
    },
    BleGatewayProfile {
        series: 0x21,
        unit: 0x02,
        model: "SC-E7000",
        routing: BleGatewayRouting::NormalPreferred,
        notes: "Prefers normal BLE routing; privileged master-only writes require wired SM-PCE02.",
    },
    BleGatewayProfile {
        series: 0x22,
        unit: 0x02,
        model: "EW-EN100",
        routing: BleGatewayRouting::NormalPreferred,
        notes: "Prefers normal BLE routing; privileged master-only writes require wired SM-PCE02.",
    },
    BleGatewayProfile {
        series: 0x20,
        unit: 0x02,
        model: "SC-E6100",
        routing: BleGatewayRouting::MasterSupported,
        notes: "Supports both normal and master BLE routing.",
    },
    BleGatewayProfile {
        series: 0x23,
        unit: 0x02,
        model: "SC-EM800",
        routing: BleGatewayRouting::MasterSupported,
        notes: "Supports both normal and master BLE routing.",
    },
    BleGatewayProfile {
        series: 0x31,
        unit: 0x02,
        model: "SC-EN600",
        routing: BleGatewayRouting::MasterSupported,
        notes: "Supports both normal and master BLE routing.",
    },
    BleGatewayProfile {
        series: 0x32,
        unit: 0x02,
        model: "SC-EN610",
        routing: BleGatewayRouting::MasterSupported,
        notes: "Supports both normal and master BLE routing.",
    },
    BleGatewayProfile {
        series: 0x10,
        unit: 0x08,
        model: "EW-WU111",
        routing: BleGatewayRouting::MasterSupported,
        notes: "Di2 wireless unit; supports normal and master BLE routing.",
    },
    BleGatewayProfile {
        series: 0x11,
        unit: 0x08,
        model: "EW-WU101",
        routing: BleGatewayRouting::MasterSupported,
        notes: "Di2 wireless unit; supports normal and master BLE routing.",
    },
];

/// Look up a BLE gateway's routing preference by catalogued model name or advertised
/// BLE peripheral name (case-insensitive, allowing trailing `-`/` `/` `_` suffixes
/// such as `SC-E7000-1A2B`).
pub fn gateway_routing_for_model(model: &str) -> Option<BleGatewayRouting> {
    let upper = model.trim().to_ascii_uppercase();
    if upper.is_empty() {
        return None;
    }
    BLE_GATEWAY_PROFILES
        .iter()
        .find(|g| {
            let prefix = g.model.to_ascii_uppercase();
            upper == prefix
                || upper
                    .strip_prefix(&prefix)
                    .is_some_and(|rest| rest.starts_with(['-', ' ', '_']))
        })
        .map(|g| g.routing)
}

/// Determine BLE routing preference from the gateway-reported bus-master series.
///
/// Series `0x12` (E8000 / SC-E8000), `0x21` (E7000 / SC-E7000), and `0x22` (E5000 / EW-EN100)
/// default to [`BleGatewayRouting::NormalPreferred`].
pub fn gateway_routing_for_series(series: u8) -> BleGatewayRouting {
    BLE_GATEWAY_PROFILES
        .iter()
        .find(|g| g.series == series)
        .map(|g| g.routing)
        .unwrap_or(BleGatewayRouting::MasterSupported)
}

/// True when the detected BLE gateway or master series prefers normal routing over master routing.
///
/// Checks an explicit gateway model name first (important when e.g. an EP800 motor `0x23` is
/// paired with an `SC-E7000` or `EW-EN100` gateway), then falls back to `series`.
pub fn ble_gateway_prefers_normal_routing(
    master_series: Option<u8>,
    gateway_model: Option<&str>,
) -> bool {
    if let Some(model) = gateway_model {
        if let Some(routing) = gateway_routing_for_model(model) {
            return routing == BleGatewayRouting::NormalPreferred;
        }
    }
    master_series.is_some_and(|series| {
        gateway_routing_for_series(series) == BleGatewayRouting::NormalPreferred
    })
}

/// Compound model prefixes checked before the single-segment prefix map.
/// Kept consistent with `web-instrument/src/domain/componentType.ts` and Android `ComponentType.kt`.
const COMPONENT_SUBTYPES: &[(&str, &str)] = &[
    ("EW-WU", "Wireless unit"),
    ("EW-SW", "Shifter"),
    ("SM-EWW", "Wireless unit"),
    ("SM-EW", "Junction"),
    ("SM-BCR", "Charger"),
    ("SM-BMR", "Battery mount"),
    ("SM-PCE", "PC interface"),
];

/// Classify a catalogued Shimano model name (e.g. `DU-EP800-CRG`, `SM-EW67-A-E`, `MU-UR500`)
/// into a human-readable component type, or `None` when the prefix is unrecognized.
pub fn classify_component_type(model: &str) -> Option<&'static str> {
    let upper = model.trim().to_ascii_uppercase();
    if upper.is_empty() {
        return None;
    }
    if let Some((_, kind)) = COMPONENT_SUBTYPES
        .iter()
        .find(|(prefix, _)| upper.starts_with(prefix))
    {
        return Some(kind);
    }
    match upper.split('-').next()? {
        "DU" => Some("Motor"),
        "RD" => Some("Rear derailleur"),
        "FD" => Some("Front derailleur"),
        "SW" | "ST" => Some("Shifter"),
        "SC" => Some("Display"),
        "BT" => Some("Battery"),
        "BM" => Some("Battery mount"),
        "EW" => Some("Junction"),
        "MU" => Some("Hub motor unit"),
        "FH" => Some("Freehub"),
        "FC" => Some("Power meter"),
        _ => None,
    }
}

/// Classify a discovered bus unit using its resolved model, agreeing candidate models,
/// or stock motor identity — avoiding naive `model_unit` assumptions like treating
/// `SM-EW67-A-E` (unit 2) as a display or `MU-UR500` (unit 4) as a derailleur.
pub fn classify_unit_type(
    model: Option<&str>,
    candidates: &[&str],
    series: u8,
    unit: u8,
) -> &'static str {
    if let Some(name) = model {
        if let Some(kind) = classify_component_type(name) {
            return kind;
        }
    }
    if !candidates.is_empty() {
        let mut agreed: Option<&'static str> = None;
        let mut consistent = true;
        for candidate in candidates {
            match classify_component_type(candidate) {
                Some(kind) => match agreed {
                    None => agreed = Some(kind),
                    Some(prev) if prev == kind => {}
                    Some(_) => {
                        consistent = false;
                        break;
                    }
                },
                None => {
                    consistent = false;
                    break;
                }
            }
        }
        if consistent {
            if let Some(kind) = agreed {
                return kind;
            }
        }
    }
    if is_motor(series, unit) {
        "Motor"
    } else {
        "Component"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn du_e5000_is_recognized_as_motor_and_steps_master() {
        assert!(is_motor(0x22, 0x00));
        assert!(!is_motor(0x22, 0x02));
        assert!(is_steps_master_series(0x22));
        let fam = motor_family(0x22, 0x00).unwrap();
        assert_eq!(fam.family_name, "DU-E5000");
        assert_eq!(fam.default_settings_slug, None);
        assert!(fam.has_product_params);
    }

    #[test]
    fn older_steps_series_are_recognized_as_steps_masters() {
        for series in [
            0x08, 0x0a, 0x0c, 0x12, 0x15, 0x20, 0x21, 0x22, 0x23, 0x30, 0x35, 0x37, 0x38,
        ] {
            assert!(is_steps_master_series(series), "series 0x{series:02x}");
            assert!(is_motor(series, 0), "series 0x{series:02x}");
        }
        for series in [0x10, 0x11, 0x25] {
            assert!(is_shifting_only_master_series(series));
            assert!(!is_steps_master_series(series));
        }
    }

    #[test]
    fn gateway_routing_identifies_normal_preferred_gateways() {
        for model in [
            "SC-E8000",
            "SC-E7000",
            "EW-EN100",
            "sc-e7000",
            "SC-E7000-1A2B",
            "SC-E8000-ABCD",
            "EW-EN100 0123",
        ] {
            assert_eq!(
                gateway_routing_for_model(model),
                Some(BleGatewayRouting::NormalPreferred),
                "{model}"
            );
            assert!(ble_gateway_prefers_normal_routing(Some(0x23), Some(model)));
        }
        for model in [
            "SC-EM800",
            "SC-EM800-9F01",
            "SC-E6100",
            "SC-EN600",
            "SC-EN610",
            "EW-WU111",
            "EW-WU101",
        ] {
            assert_eq!(
                gateway_routing_for_model(model),
                Some(BleGatewayRouting::MasterSupported),
                "{model}"
            );
            assert!(!ble_gateway_prefers_normal_routing(Some(0x23), Some(model)));
        }
        assert!(ble_gateway_prefers_normal_routing(Some(0x12), None));
        assert!(ble_gateway_prefers_normal_routing(Some(0x21), None));
        assert!(ble_gateway_prefers_normal_routing(Some(0x22), None));
        assert!(!ble_gateway_prefers_normal_routing(Some(0x23), None));
        assert!(!ble_gateway_prefers_normal_routing(Some(0x30), None));
    }

    #[test]
    fn ble_gateway_profiles_match_unit_models_catalog() {
        for gateway in BLE_GATEWAY_PROFILES {
            assert_eq!(
                crate::unit_models::identify(gateway.series, gateway.unit, None, None),
                Some(gateway.model),
                "gateway profile {} ({:02X}/{:02X}) disagrees with unit_models",
                gateway.model,
                gateway.series,
                gateway.unit
            );
        }
    }

    #[test]
    fn component_classifier_handles_junctions_and_hub_units_accurately() {
        assert_eq!(classify_component_type("SM-EW67-A-E"), Some("Junction"));
        assert_eq!(classify_component_type("MU-UR500"), Some("Hub motor unit"));
        assert_eq!(classify_component_type("MU-UR510"), Some("Hub motor unit"));
        assert_eq!(classify_component_type("DU-EP800-CRG"), Some("Motor"));
        assert_eq!(classify_component_type("EW-WU111"), Some("Wireless unit"));
        assert_eq!(classify_component_type("EW-SW300"), Some("Shifter"));
        assert_eq!(classify_component_type("EW-EN100"), Some("Junction"));
        assert_eq!(classify_component_type("SC-EM800"), Some("Display"));
        assert_eq!(classify_component_type("SM-BMR1"), Some("Battery mount"));
        assert_eq!(classify_component_type("SM-PCE02"), Some("PC interface"));
        assert_eq!(classify_component_type("RD-RX815"), Some("Rear derailleur"));
        assert_eq!(
            classify_component_type("FD-R8150"),
            Some("Front derailleur")
        );
        assert_eq!(classify_component_type("820-00-878"), None);

        assert_eq!(
            classify_unit_type(Some("SM-EW67-A-E"), &["SM-EW67-A-E"], 0x02, 0x02),
            "Junction"
        );
        assert_eq!(
            classify_unit_type(Some("MU-UR500"), &["MU-UR500"], 0x20, 0x04),
            "Hub motor unit"
        );
        assert_eq!(
            classify_unit_type(None, &["DU-E5000", "DU-E5080"], 0x22, 0x00),
            "Motor"
        );
        assert_eq!(
            classify_unit_type(None, &["ST-6870-L", "SW-R600"], 0x07, 0x01),
            "Shifter"
        );
        assert_eq!(classify_unit_type(None, &[], 0x99, 0x02), "Component");
    }

    #[test]
    fn motor_families_and_flash_profiles_stay_in_exact_sync() {
        assert_eq!(MOTOR_FAMILIES.len(), MOTOR_FLASH_PROFILES.len());
        for (fam, prof) in MOTOR_FAMILIES.iter().zip(MOTOR_FLASH_PROFILES.iter()) {
            assert_eq!(fam.family_name, prof.family_name);
            assert_eq!(fam.live_series, prof.live_series);
            assert_eq!(fam.live_unit, prof.live_unit);
            assert_eq!(fam.fw_series, prof.fw_series);
            assert_eq!(fam.fw_unit, prof.fw_unit);
            assert_eq!(fam.dcas_kind, prof.dcas_kind);
            assert_eq!(fam.allowed_boards, prof.allowed_boards);
            assert_eq!(fam.min_dcas_bootloader, prof.min_dcas_bootloader);
            assert_eq!(fam.verification_tier, prof.verification_tier);
        }
    }
}
