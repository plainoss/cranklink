//! Hash-pinned offline/in-memory DCASX speed-limit patcher (ARMv6-M Thumb-1).
//!
//! Mirrors `tools/patch_motor_speed.py` in pure Rust without requiring external
//! Python or PyCryptodome dependencies.

use anyhow::{bail, ensure, Context, Result};
use serde::Serialize;
use sha2::{Digest, Sha256};

pub const MIN_SPEED_RAW: u16 = 1500;
pub const MAX_SPEED_RAW: u16 = 9900;
pub const DEFAULT_SPEED_RAW: u16 = 6000;

pub const ORIGINAL_PREAMBLE: [u8; 12] = [
    0x00, 0xb5, 0x01, 0x00, 0x08, 0x00, 0xc0, 0xb2, 0x00, 0x28, 0x05, 0xd0,
];

const SIG_GET_MAX_SPEED: [u8; 8] = [0x02, 0x28, 0x07, 0xd0, 0x04, 0xd3, 0x04, 0x28];
const SIG_CHECK_SPEED: [u8; 16] = [
    0x38, 0x00, 0x21, 0x00, 0x80, 0xb2, 0x89, 0xb2, 0x88, 0x42, 0x01, 0xd2, 0x00, 0x26, 0x21, 0xe0,
];
const SIG_BOOT_CLAMP: [u8; 14] = [
    0x02, 0x00, 0x0b, 0x88, 0x92, 0xb2, 0x9a, 0x42, 0x00, 0xd2, 0x08, 0x80, 0x01, 0xbd,
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct StockSpeedProfile {
    pub id: &'static str,
    pub sha256: &'static str,
    pub series: u8,
    pub packed_version: [u8; 3],
    pub physically_tested: bool,
}

pub const STOCK_PROFILES: &[StockSpeedProfile] = &[
    StockSpeedProfile {
        id: "ep800-4.2.0",
        sha256: "f2f2d18441b7651620a0aacfd4f9f31b2a97b6397bf0f03b2171ff9652cf2551",
        series: 0x23,
        packed_version: [0x42, 0x00, 0x00],
        physically_tested: true,
    },
    StockSpeedProfile {
        id: "ep800-4.1.11",
        sha256: "0afc6abc21ee462197f1f420e40b398cf86bf8230724ffc4cc48dc89b5fe2aa9",
        series: 0x23,
        packed_version: [0x41, 0x0b, 0x00],
        physically_tested: false,
    },
    StockSpeedProfile {
        id: "ep800-4.1.10",
        sha256: "4ab93e74332427de4f035b32bee35a9fe4600d281f4434d39ddc5de8f4b379fb",
        series: 0x23,
        packed_version: [0x41, 0x0a, 0x00],
        physically_tested: false,
    },
    StockSpeedProfile {
        id: "e6100-4.8.0",
        sha256: "47fa9c5d52d03987c919d623ee6cb9aae7182548084c51115cffbe7cb3dade7c",
        series: 0x20,
        packed_version: [0x48, 0x00, 0x00],
        physically_tested: false,
    },
    StockSpeedProfile {
        id: "e5100-4.1.0",
        sha256: "f3bcba12ac9685123fac3bc4c5198b8ae7da64753b8f8804bbfdbee87e0207fe",
        series: 0x38,
        packed_version: [0x41, 0x00, 0x00],
        physically_tested: false,
    },
    StockSpeedProfile {
        id: "e5000-4.5.0",
        sha256: "44806bd54aedff95a88bb73fafe0f0581297f2f67b2ea35545cea012899d90bb",
        series: 0x22,
        packed_version: [0x45, 0x00, 0x00],
        physically_tested: false,
    },
];

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "state", rename_all = "snake_case")]
pub enum ImageMatch {
    Stock {
        profile_id: String,
        stock_sha256: String,
        physically_tested: bool,
    },
    Patched {
        profile_id: String,
        stock_sha256: String,
        current_speed_raw: u16,
        physically_tested: bool,
    },
    Unrecognized,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct SpeedPatchInspection {
    pub sha256: String,
    pub series: u8,
    pub unit: u8,
    pub board: u8,
    pub version: String,
    pub compatibility_version: String,
    pub size: usize,
    pub checksum: u8,
    pub image_match: ImageMatch,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct SpeedPatchReport {
    pub profile_id: String,
    pub stock_sha256: String,
    pub input_sha256: String,
    pub output_sha256: String,
    pub checksum: u8,
    pub max_speed_raw: Option<u16>,
    pub physically_tested: bool,
    pub fn_offset: usize,
}

#[derive(Clone, Copy, Debug)]
struct Signatures {
    fn_offset: usize,
}

pub fn validate_speed_raw(raw: u16) -> Result<()> {
    ensure!(
        (MIN_SPEED_RAW..=MAX_SPEED_RAW).contains(&raw),
        "speed limit must be {MIN_SPEED_RAW}..{MAX_SPEED_RAW} raw (15.00..99.00 km/h)"
    );
    Ok(())
}

/// Encode a 16-bit constant return (`r0 = raw; return`) in 8 bytes of ARMv6-M Thumb-1.
pub fn encode_mov16_thumb1(raw: u16) -> Result<[u8; 8]> {
    let hi = (raw >> 8) as u8;
    let lo = (raw & 0xff) as u8;
    Ok(if hi == 0 {
        // movs r0, #lo; bx lr; nop; nop
        [lo, 0x20, 0x70, 0x47, 0x00, 0xbf, 0x00, 0xbf]
    } else if lo == 0 {
        // movs r0, #hi; lsls r0, r0, #8; bx lr; nop
        [hi, 0x20, 0x00, 0x02, 0x70, 0x47, 0x00, 0xbf]
    } else {
        // movs r0, #hi; lsls r0, r0, #8; adds r0, #lo; bx lr
        [hi, 0x20, 0x00, 0x02, lo, 0x30, 0x70, 0x47]
    })
}

/// Decode an 8-byte Thumb-1 constant return produced by `encode_mov16_thumb1`.
pub fn decode_mov16_thumb1(bytes: &[u8; 8]) -> Option<u16> {
    if bytes[1..] == [0x20, 0x70, 0x47, 0x00, 0xbf, 0x00, 0xbf] {
        Some(u16::from(bytes[0]))
    } else if bytes[1..] == [0x20, 0x00, 0x02, 0x70, 0x47, 0x00, 0xbf] {
        Some(u16::from(bytes[0]) << 8)
    } else if bytes[1..4] == [0x20, 0x00, 0x02] && bytes[5..] == [0x30, 0x70, 0x47] {
        Some((u16::from(bytes[0]) << 8) | u16::from(bytes[4]))
    } else {
        None
    }
}

fn sha256_hex(data: &[u8]) -> String {
    hex::encode(Sha256::digest(data))
}

fn format_packed_version(packed: &[u8]) -> String {
    format!(
        "{}.{}.{}.{}",
        packed[0] >> 4,
        packed[0] & 0x0f,
        packed[1],
        packed[2]
    )
}

fn validate_dcasx_container_header(data: &[u8]) -> Result<()> {
    ensure!(
        data.len() >= 64,
        "firmware header truncated (minimum 64 bytes)"
    );
    ensure!(
        data.len() <= crate::firmware::MAX_IMAGE_BYTES,
        "firmware image exceeds size limit"
    );
    ensure!(
        data.ends_with(b"et"),
        "firmware missing expected 'et' trailer"
    );
    ensure!(
        data[..16].iter().all(|&b| b == 0xff),
        "expected DCASX header with 16 FF prefix bytes"
    );
    ensure!(
        data[41] == 0x00,
        "not a drive unit firmware: unit {:#04x} (expected 0x00)",
        data[41]
    );
    ensure!(data[42] == 4, "unsupported DCASX image architecture");
    let declared = u32::from_le_bytes(data[24..28].try_into().unwrap()) as usize;
    ensure!(
        declared == data.len(),
        "header declared size mismatch: declared {declared}, actual {}",
        data.len()
    );
    Ok(())
}

fn find_unique(data: &[u8], pattern: &[u8], label: &str) -> Result<usize> {
    let first = data
        .windows(pattern.len())
        .position(|w| w == pattern)
        .with_context(|| format!("expected one {label} signature"))?;
    if data[first + 1..]
        .windows(pattern.len())
        .any(|w| w == pattern)
    {
        bail!("expected one {label} signature, found multiple");
    }
    ensure!(
        first >= 64 && first % 2 == 0,
        "invalid {label} signature alignment or bounds"
    );
    Ok(first)
}

fn find_signatures(data: &[u8]) -> Result<Signatures> {
    let sig1 = find_unique(data, &SIG_GET_MAX_SPEED, "get_max_speed_limit")?;
    let fn_offset = sig1
        .checked_sub(12)
        .context("get_max_speed_limit signature out of bounds")?;
    ensure!(
        fn_offset >= 64
            && fn_offset % 2 == 0
            && data.get(fn_offset + 8..fn_offset + 12) == Some(&ORIGINAL_PREAMBLE[8..]),
        "unrecognized get_max_speed_limit function bounds or preamble"
    );
    let _check = find_unique(data, &SIG_CHECK_SPEED, "check_speed_limit")?;
    let _clamp = find_unique(data, &SIG_BOOT_CLAMP, "boot_clamp")?;
    Ok(Signatures { fn_offset })
}

fn match_stock_profile(data: &[u8], digest: &str) -> Option<&'static StockSpeedProfile> {
    STOCK_PROFILES
        .iter()
        .find(|p| p.sha256 == digest && p.series == data[40] && p.packed_version == data[16..19])
}

pub fn inspect_image(plain: &[u8]) -> Result<SpeedPatchInspection> {
    validate_dcasx_container_header(plain)?;
    let sha256 = sha256_hex(plain);
    let checksum = plain.iter().fold(0u8, |acc, &b| acc.wrapping_add(b));
    let version = format_packed_version(&plain[16..19]);
    let compatibility_version = format_packed_version(&plain[47..50]);

    let image_match = if let Some(profile) = match_stock_profile(plain, &sha256) {
        ImageMatch::Stock {
            profile_id: profile.id.to_owned(),
            stock_sha256: profile.sha256.to_owned(),
            physically_tested: profile.physically_tested,
        }
    } else if let Ok(sigs) = find_signatures(plain) {
        let patch_slice: &[u8; 8] = plain[sigs.fn_offset..sigs.fn_offset + 8]
            .try_into()
            .expect("8-byte slice");
        if let Some(current_speed_raw) = decode_mov16_thumb1(patch_slice) {
            let mut restored = plain.to_vec();
            restored[sigs.fn_offset..sigs.fn_offset + 8].copy_from_slice(&ORIGINAL_PREAMBLE[..8]);
            let restored_sha = sha256_hex(&restored);
            if let Some(profile) = match_stock_profile(&restored, &restored_sha) {
                ImageMatch::Patched {
                    profile_id: profile.id.to_owned(),
                    stock_sha256: profile.sha256.to_owned(),
                    current_speed_raw,
                    physically_tested: profile.physically_tested,
                }
            } else {
                ImageMatch::Unrecognized
            }
        } else {
            ImageMatch::Unrecognized
        }
    } else {
        ImageMatch::Unrecognized
    };

    Ok(SpeedPatchInspection {
        sha256,
        series: plain[40],
        unit: plain[41],
        board: plain[43],
        version,
        compatibility_version,
        size: plain.len(),
        checksum,
        image_match,
    })
}

pub fn patch_speed_limit(plain: &[u8], speed_raw: u16) -> Result<(Vec<u8>, SpeedPatchReport)> {
    validate_speed_raw(speed_raw)?;
    let inspection = inspect_image(plain)?;
    let (profile_id, stock_sha256, physically_tested) = match &inspection.image_match {
        ImageMatch::Stock {
            profile_id,
            stock_sha256,
            physically_tested,
        }
        | ImageMatch::Patched {
            profile_id,
            stock_sha256,
            physically_tested,
            ..
        } => (profile_id.clone(), stock_sha256.clone(), *physically_tested),
        ImageMatch::Unrecognized => {
            bail!("unknown or modified firmware; an exact supported stock or canonically patched image is required");
        }
    };
    let sigs = find_signatures(plain)?;
    let patch = encode_mov16_thumb1(speed_raw)?;
    let mut patched = plain.to_vec();
    patched[sigs.fn_offset..sigs.fn_offset + 8].copy_from_slice(&patch);
    let output_sha256 = sha256_hex(&patched);
    let checksum = patched.iter().fold(0u8, |acc, &b| acc.wrapping_add(b));
    Ok((
        patched,
        SpeedPatchReport {
            profile_id,
            stock_sha256,
            input_sha256: inspection.sha256,
            output_sha256,
            checksum,
            max_speed_raw: Some(speed_raw),
            physically_tested,
            fn_offset: sigs.fn_offset,
        },
    ))
}

pub fn restore_stock_speed_limit(plain: &[u8]) -> Result<(Vec<u8>, SpeedPatchReport)> {
    let inspection = inspect_image(plain)?;
    let (profile_id, stock_sha256, physically_tested) = match &inspection.image_match {
        ImageMatch::Stock {
            profile_id,
            stock_sha256,
            physically_tested,
        }
        | ImageMatch::Patched {
            profile_id,
            stock_sha256,
            physically_tested,
            ..
        } => (profile_id.clone(), stock_sha256.clone(), *physically_tested),
        ImageMatch::Unrecognized => {
            bail!("cannot restore stock speed limit from an unrecognized firmware image");
        }
    };
    let sigs = find_signatures(plain)?;
    let mut restored = plain.to_vec();
    restored[sigs.fn_offset..sigs.fn_offset + 8].copy_from_slice(&ORIGINAL_PREAMBLE[..8]);
    let output_sha256 = sha256_hex(&restored);
    ensure!(
        output_sha256 == stock_sha256,
        "restored SHA-256 mismatch: expected {stock_sha256}, got {output_sha256}"
    );
    let checksum = restored.iter().fold(0u8, |acc, &b| acc.wrapping_add(b));
    Ok((
        restored,
        SpeedPatchReport {
            profile_id,
            stock_sha256,
            input_sha256: inspection.sha256,
            output_sha256,
            checksum,
            max_speed_raw: None,
            physically_tested,
            fn_offset: sigs.fn_offset,
        },
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn thumb1_encode_decode_roundtrips_all_three_forms() {
        for value in [1500u16, 2048, 2500, 3200, 6000, 6543, 9900] {
            let encoded = encode_mov16_thumb1(value).unwrap();
            assert_eq!(decode_mov16_thumb1(&encoded), Some(value));
        }
        let low = encode_mov16_thumb1(200).unwrap();
        assert_eq!(low[1], 0x20);
        assert_eq!(low[2..], [0x70, 0x47, 0x00, 0xbf, 0x00, 0xbf]);
        assert_eq!(decode_mov16_thumb1(&low), Some(200));

        let aligned_hi = encode_mov16_thumb1(0x1800).unwrap();
        assert_eq!(aligned_hi[2..], [0x00, 0x02, 0x70, 0x47, 0x00, 0xbf]);
        assert_eq!(decode_mov16_thumb1(&aligned_hi), Some(0x1800));
    }

    #[test]
    fn speed_range_is_enforced() {
        assert!(validate_speed_raw(1499).is_err());
        assert!(validate_speed_raw(1500).is_ok());
        assert!(validate_speed_raw(9900).is_ok());
        assert!(validate_speed_raw(9901).is_err());
    }

    #[test]
    fn unrecognized_synthetic_image_is_rejected_before_patching() {
        let mut synthetic = vec![0xffu8; 256];
        synthetic[16..19].copy_from_slice(&[0x42, 0x00, 0x00]);
        synthetic[24..28].copy_from_slice(&(256u32).to_le_bytes());
        synthetic[40] = 0x23;
        synthetic[41] = 0x00;
        synthetic[42] = 4;
        synthetic[43] = 1;
        synthetic[47..50].copy_from_slice(&[0x41, 0x0b, 0x00]);
        synthetic[254..256].copy_from_slice(b"et");
        let insp = inspect_image(&synthetic).unwrap();
        assert_eq!(insp.image_match, ImageMatch::Unrecognized);
        assert!(patch_speed_limit(&synthetic, 6000).is_err());
        assert!(restore_stock_speed_limit(&synthetic).is_err());
    }

    #[test]
    fn local_ep800_d420_fixture_patches_and_restores_identically() {
        let path =
            std::path::Path::new("/Users/manu/development/esteps-recover/DUEP800-D.4.2.0.dat");
        if !path.exists() {
            return;
        }
        let fw = crate::firmware::Firmware::load(path).unwrap();
        let stock_insp = inspect_image(&fw.data).unwrap();
        assert!(matches!(
            stock_insp.image_match,
            ImageMatch::Stock {
                ref profile_id,
                physically_tested: true,
                ..
            } if profile_id == "ep800-4.2.0"
        ));
        let (patched, report) = patch_speed_limit(&fw.data, 6000).unwrap();
        assert_eq!(report.profile_id, "ep800-4.2.0");
        assert_eq!(report.max_speed_raw, Some(6000));
        assert_eq!(
            report.output_sha256,
            "ebc31afbe1905dcb780e029a9948ee1097477682405cb31caa5405436b0140e7"
        );
        let patched_insp = inspect_image(&patched).unwrap();
        assert!(matches!(
            patched_insp.image_match,
            ImageMatch::Patched {
                ref profile_id,
                current_speed_raw: 6000,
                physically_tested: true,
                ..
            } if profile_id == "ep800-4.2.0"
        ));
        // Repatching a patched image to a new ceiling works and restores cleanly back to stock.
        let (repatched, _) = patch_speed_limit(&patched, 4500).unwrap();
        let (restored, restore_report) = restore_stock_speed_limit(&repatched).unwrap();
        assert_eq!(restored, fw.data);
        assert_eq!(restore_report.output_sha256, stock_insp.sha256);
    }
}
