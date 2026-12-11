#!/usr/bin/env python3
"""Patch stock DUE8000-D.4.10.0 to allow normal-BLE regulation writes from the display slot."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import tempfile
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
SIM_DIR = TOOLS_DIR / "firmware-sim"
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))
if str(SIM_DIR) not in sys.path:
    sys.path.insert(0, str(SIM_DIR))

from patch_motor_speed import decode_container, encode_container, is_container, read_bounded

MN101_BASE = 0x4000
EXPERIMENTAL_WARNING = (
    "WARNING: DU-E8000 firmware patching and flashing are highly experimental "
    "(ProtocolVerified only, physically_tested: false), have no documented hardware recovery path, "
    "and can permanently brick your motor. Confirm the user explicitly understands and accepts "
    "this risk before flashing a patched image."
)

STOCK_PROFILES = {
    "du-e8000-d-4.10.0-b1": {
        "model": "DU-E8000",
        "version": "4.10.0.0",
        "series": 0x12,
        "unit": 0x00,
        "board": 1,
        "size": 88346,
        "sha256": "50ee8cdfb65aca45e8ac1196626edd94eb2d5acf56f554f5c41eccc4189f86b3",
    },
    "du-e8000-d-4.10.0-b2": {
        "model": "DU-E8000",
        "version": "4.10.0.0",
        "series": 0x12,
        "unit": 0x00,
        "board": 2,
        "size": 88346,
        "sha256": "0df812b21bf2b7f613e27e1e65de7dde60850284e3241c4d100a87b76bd17588",
    },
}

GATE_PATCHES = (
    {
        "name": "destination",
        "command": "16/A8",
        "pc_nibble": 0x0D3A8 * 2 + 1,
        "offset": 0x93A8,
        "expected": bytes.fromhex("811a63"),
        "replacement": bytes.fromhex("010060"),
        "always": True,
    },
    {
        "name": "tire-circumference",
        "command": "35/00",
        "pc_nibble": 0x0CC85 * 2 + 1,
        "offset": 0x8C85,
        "expected": bytes.fromhex("817aa3"),
        "replacement": bytes.fromhex("0100a0"),
        "always": True,
    },
    {
        "name": "lighting-time",
        "command": "16/A0",
        "pc_nibble": 0x0D34E * 2,
        "offset": 0x934E,
        "expected": bytes.fromhex("a833"),
        "replacement": bytes.fromhex("0000"),
        "always": False,
    },
)


def identify_stock_image(plain: bytes) -> tuple[str, dict]:
    """Verify exact SHA-256 and DCAS2i header fields against supported stock profiles."""
    digest = hashlib.sha256(plain).hexdigest()
    for profile_id, profile in STOCK_PROFILES.items():
        if len(plain) == profile["size"] and digest == profile["sha256"]:
            if not plain.endswith(b"et"):
                raise ValueError("Stock image is missing expected 'et' trailer")
            if plain[0xCA] != profile["series"] or plain[0xCB] != profile["unit"]:
                raise ValueError("Stock image series/unit mismatch")
            if plain[0xCC] != 3 or plain[0xCD] != profile["board"]:
                raise ValueError("Stock image DCAS2i kind/board mismatch")
            return profile_id, profile
    raise ValueError(
        f"Unsupported stock image (len={len(plain)}, sha256={digest}); "
        "only exact stock DUE8000-D.4.10.0 Board 1 and Board 2 images are supported"
    )


def apply_gate_patches(plain: bytes, include_lighting_time: bool = False) -> tuple[bytes, list[dict]]:
    """Replace the display-slot equality branch in selected DU-E8000 4.10.0 handlers with NOPs."""
    patched = bytearray(plain)
    applied = []
    for gate in GATE_PATCHES:
        if not gate["always"] and not include_lighting_time:
            continue
        start = gate["offset"]
        end = start + len(gate["expected"])
        current = bytes(patched[start:end])
        if current != gate["expected"]:
            raise ValueError(
                f"Unexpected bytes for {gate['name']} ({gate['command']}) at 0x{start:04x}: "
                f"expected {gate['expected'].hex()}, found {current.hex()}"
            )
        patched[start:end] = gate["replacement"]
        applied.append(
            {
                "name": gate["name"],
                "command": gate["command"],
                "pc": f"0x{gate['pc_nibble'] // 2:05x}.{gate['pc_nibble'] % 2}",
                "file_offset": f"0x{start:04x}",
                "expected_hex": gate["expected"].hex(),
                "replacement_hex": gate["replacement"].hex(),
            }
        )
    return bytes(patched), applied


def verify_patched_image(patched: bytes, include_lighting_time: bool = False) -> dict:
    """Verify MN101 NOP decoding and execute patched handlers in LegacyMotor."""
    from fw_sim.legacy_motor import LegacyMotor, PROFILES
    from fw_sim.mn101_decode import decode

    decoded_checks = []
    for gate in GATE_PATCHES:
        if not gate["always"] and not include_lighting_time:
            continue
        pc = gate["pc_nibble"]
        nop1 = decode(patched, MN101_BASE, pc)
        nop2 = decode(patched, MN101_BASE, pc + 2)
        next_ins = decode(patched, MN101_BASE, pc + 4)
        if nop1["op"] != "nop" or nop1["size"] != 2 or nop2["op"] != "nop" or nop2["size"] != 2:
            raise AssertionError(f"MN101 NOP decode check failed for {gate['name']}: {nop1}, {nop2}")
        decoded_checks.append(
            {
                "gate": gate["name"],
                "ops": [nop1["op"], nop2["op"], next_ins["op"]],
            }
        )

    sim_profile = ("du-e8000-4.10.0-patched", PROFILES["du-e8000-4.10.0"])

    # 1. Display slot == owner slot (0x10), authenticated: writes and readbacks must succeed.
    m_disp = LegacyMotor(
        patched,
        display_slot=0x10,
        owner_slot=0x10,
        pclink_level=1,
        auth_state=2,
        profile=sim_profile,
    )
    replies_tire, _ = m_disp.command(0x10, bytes.fromhex("06003500c8080000"))
    if replies_tire != [(0x10, bytes.fromhex("06003502c8080000"))]:
        raise AssertionError(f"tire write failed: {replies_tire}")
    read_tire, _ = m_disp.command(0x10, bytes.fromhex("0300350400"))
    if read_tire != [(0x10, bytes.fromhex("06003506c8080000"))]:
        raise AssertionError(f"tire readback failed: {read_tire}")

    replies_dest, _ = m_disp.command(0x10, bytes.fromhex("060016a801010000"))
    if replies_dest != [(0x10, bytes.fromhex("060016aa01010000"))]:
        raise AssertionError(f"destination write failed: {replies_dest}")
    read_dest, _ = m_disp.command(0x10, bytes.fromhex("030016ac01"))
    if read_dest != [(0x10, bytes.fromhex("060016ae01010000"))]:
        raise AssertionError(f"destination readback failed: {read_dest}")

    expected_commits = 2
    if include_lighting_time:
        replies_light, _ = m_disp.command(0x10, bytes.fromhex("060016a001000000"))
        if replies_light != [(0x10, bytes.fromhex("060016a201000000"))]:
            raise AssertionError(f"lighting-time write failed: {replies_light}")
        expected_commits = 3
    if m_disp.nvm_commits != expected_commits:
        raise AssertionError(f"expected {expected_commits} NVM commits, got {m_disp.nvm_commits}")

    # 2. Non-owner slot (0x20 != owner 0x10) must still reject with 0x003A.
    m_non_owner = LegacyMotor(
        patched,
        display_slot=0x10,
        owner_slot=0x10,
        pclink_level=1,
        auth_state=2,
        profile=sim_profile,
    )
    r_non_owner_tire, _ = m_non_owner.command(0x20, bytes.fromhex("06003500c8080000"))
    r_non_owner_dest, _ = m_non_owner.command(0x20, bytes.fromhex("060016a801010000"))
    if (
        r_non_owner_tire[0][1][2:5] != bytes.fromhex("35033a")
        or r_non_owner_dest[0][1][2:5] != bytes.fromhex("16ab3a")
        or m_non_owner.nvm_commits != 0
    ):
        raise AssertionError(
            f"non-owner rejection broken: tire={r_non_owner_tire}, dest={r_non_owner_dest}"
        )

    # 3. Unauthenticated (auth_state=0) must still reject with 0x003A.
    m_no_auth = LegacyMotor(
        patched,
        display_slot=0x10,
        owner_slot=0x10,
        pclink_level=1,
        auth_state=0,
        profile=sim_profile,
    )
    r_no_auth_tire, _ = m_no_auth.command(0x10, bytes.fromhex("06003500c8080000"))
    r_no_auth_dest, _ = m_no_auth.command(0x10, bytes.fromhex("060016a801010000"))
    no_auth_read_tire, _ = m_no_auth.command(0x10, bytes.fromhex("0300350400"))
    no_auth_read_dest, _ = m_no_auth.command(0x10, bytes.fromhex("030016ac01"))
    if (
        r_no_auth_tire[0][1][2:5] != bytes.fromhex("35033a")
        or r_no_auth_dest[0][1][2:5] != bytes.fromhex("16ab3a")
        or no_auth_read_tire != [(0x10, bytes.fromhex("0600350600000000"))]
        or no_auth_read_dest != [(0x10, bytes.fromhex("060016ae01000000"))]
    ):
        raise AssertionError(
            f"unauthenticated rejection broken: tire={r_no_auth_tire}, dest={r_no_auth_dest}"
        )

    return {
        "status": "passed",
        "scope": "MN101 instruction decode + LegacyMotor isolated command execution",
        "decoded_checks": decoded_checks,
        "display_slot_nvm_commits": m_disp.nvm_commits,
        "non_owner_rejected_003a": True,
        "unauthenticated_rejected_003a": True,
        "unverified": [
            "full chip boot",
            "DCAS2i bootloader flash/startup ROM",
            "physical BLE/wire transport",
        ],
    }


def write_atomic(path: Path, data: bytes) -> None:
    """Write output atomically in the target directory."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=f".{path.name}.", delete=False) as handle:
        temporary = Path(handle.name)
    try:
        with open(temporary, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def run_patch(
    input_path: Path,
    output_path: Path,
    include_lighting_time: bool = False,
    verify: bool = False,
    force: bool = False,
) -> dict:
    """Load, validate, patch, optionally verify, and write patched DUE8000-D image."""
    if not input_path.exists():
        raise FileNotFoundError(f"Input file '{input_path}' does not exist")
    if input_path.resolve() == output_path.resolve() or (
        output_path.exists() and input_path.samefile(output_path)
    ):
        raise ValueError("Input and output must be different files")
    if output_path.exists() and not force:
        raise FileExistsError(f"Output '{output_path}' already exists; pass --force to replace it")

    raw_input = read_bounded(input_path)
    plain_input = decode_container(raw_input) if is_container(raw_input) else raw_input
    profile_id, profile = identify_stock_image(plain_input)
    patched_plain, patched_gates = apply_gate_patches(
        plain_input, include_lighting_time=include_lighting_time
    )

    out_is_dat = output_path.suffix.lower() == ".dat"
    output_bytes = encode_container(patched_plain) if out_is_dat else patched_plain

    verification = (
        verify_patched_image(patched_plain, include_lighting_time=include_lighting_time)
        if verify
        else None
    )

    write_atomic(output_path, output_bytes)

    return {
        "profile": profile_id,
        "model": profile["model"],
        "version": profile["version"],
        "board": profile["board"],
        "physically_tested": False,
        "experimental": True,
        "warning": EXPERIMENTAL_WARNING,
        "input_file": str(input_path),
        "output_file": str(output_path),
        "format": "encrypted_dat" if out_is_dat else "raw_bin",
        "stock_sha256": profile["sha256"],
        "patched_sha256": hashlib.sha256(patched_plain).hexdigest(),
        "output_sha256": hashlib.sha256(output_bytes).hexdigest(),
        "checksum_u8": sum(patched_plain) & 0xFF,
        "patched_gates": patched_gates,
        "verified": verification is not None,
        "verification": verification,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Patch DUE8000-D.4.10.0 to allow display-slot BLE regulation writes",
        epilog=EXPERIMENTAL_WARNING,
    )
    parser.add_argument("-i", "--input", required=True, type=Path, help="Input firmware (.bin or .dat)")
    parser.add_argument("-o", "--output", required=True, type=Path, help="Output patched firmware (.bin or .dat)")
    parser.add_argument(
        "--include-lighting-time",
        action="store_true",
        help="Also remove the display-slot restriction on lighting-time (16/A0)",
    )
    parser.add_argument(
        "--verify",
        action="store_true",
        help="Verify MN101 NOP decode and execute patched handlers in LegacyMotor",
    )
    parser.add_argument("--force", action="store_true", help="Replace an existing output file")
    parser.add_argument("--json", action="store_true", help="Output results in JSON format")
    args = parser.parse_args(argv)

    try:
        report = run_patch(
            input_path=args.input,
            output_path=args.output,
            include_lighting_time=args.include_lighting_time,
            verify=args.verify,
            force=args.force,
        )
    except Exception as error:
        if args.json:
            print(json.dumps({"error": str(error)}, indent=2), file=sys.stderr)
        else:
            print(f"Error: {error}", file=sys.stderr)
        return 1

    print(EXPERIMENTAL_WARNING, file=sys.stderr)
    if not args.json:
        print(
            f"Patched {report['model']} v{report['version']} Board {report['board']} ({report['profile']}):"
        )
        print(f"  Output:         {report['output_file']} ({report['format']})")
        print(f"  Patched SHA256: {report['patched_sha256']}")
        print(f"  Output SHA256:  {report['output_sha256']}")
        print(f"  DCAS sum8:      0x{report['checksum_u8']:02x}")
        for gate in report["patched_gates"]:
            print(
                f"  Gate {gate['command']} ({gate['name']}): {gate['pc']} "
                f"[{gate['file_offset']}] {gate['expected_hex']} -> {gate['replacement_hex']}"
            )
        if report["verified"]:
            print(f"  Verification:   {report['verification']['status'].upper()}")
    else:
        print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
