"""Unit and simulator tests for tools/patch_e8000_ble_gate.py."""

import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

TOOLS_DIR = Path(__file__).resolve().parent.parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import patch_e8000_ble_gate as gate_patcher
from fw_sim.legacy_motor import LegacyMotor, PROFILES
from fw_sim.mn101_decode import decode


def synthetic_e8000_image() -> bytearray:
    img = bytearray(88346)
    img[-2:] = b"et"
    for gate in gate_patcher.GATE_PATCHES:
        start = gate["offset"]
        img[start : start + len(gate["expected"])] = gate["expected"]
    return img


class E8000BleGatePatcherSyntheticTests(unittest.TestCase):
    def test_wrong_hash_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "Unsupported stock image"):
            gate_patcher.identify_stock_image(bytes(88346))

    def test_apply_gate_patches_modifies_only_targeted_nibbles(self):
        img = bytes(synthetic_e8000_image())
        patched, applied = gate_patcher.apply_gate_patches(img, include_lighting_time=False)
        self.assertEqual([g["name"] for g in applied], ["destination", "tire-circumference"])
        diffs = [i for i, (a, b) in enumerate(zip(img, patched)) if a != b]
        self.assertEqual(diffs, [0x8C85, 0x8C86, 0x8C87, 0x93A8, 0x93A9, 0x93AA])

        # Verify surrounding untouched nibbles are preserved and patched nibbles decode as NOP; NOP.
        for gate in gate_patcher.GATE_PATCHES[:2]:
            pc = gate["pc_nibble"]
            self.assertEqual(decode(patched, gate_patcher.MN101_BASE, pc)["op"], "nop")
            self.assertEqual(decode(patched, gate_patcher.MN101_BASE, pc + 2)["op"], "nop")
        self.assertEqual(patched[0x934E:0x9350], bytes.fromhex("a833"))

        patched_all, applied_all = gate_patcher.apply_gate_patches(img, include_lighting_time=True)
        self.assertEqual(
            [g["name"] for g in applied_all],
            ["destination", "tire-circumference", "lighting-time"],
        )
        self.assertEqual(decode(patched_all, gate_patcher.MN101_BASE, 0x0D34E * 2)["op"], "nop")
        self.assertEqual(decode(patched_all, gate_patcher.MN101_BASE, 0x0D34E * 2 + 2)["op"], "nop")

    def test_apply_gate_patches_rejects_unexpected_bytes(self):
        img = synthetic_e8000_image()
        img[0x93A9] ^= 0xFF
        with self.assertRaisesRegex(ValueError, "Unexpected bytes for destination"):
            gate_patcher.apply_gate_patches(bytes(img))

    def test_legacy_motor_explicit_profile_validates_length_and_preserves_default_pin(self):
        with self.assertRaisesRegex(RuntimeError, "SHA-256"):
            LegacyMotor(bytes(88346))
        with self.assertRaisesRegex(RuntimeError, "length mismatch"):
            LegacyMotor(bytes(100), profile=PROFILES["du-e8000-4.10.0"])
        m = LegacyMotor(bytes(88346), profile=("custom", PROFILES["du-e8000-4.10.0"]))
        self.assertEqual(m.profile_name, "custom")

    def test_force_overwrite_protection_and_atomic_write(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            inp = tmp_dir / "in.bin"
            out = tmp_dir / "out.bin"
            inp.write_bytes(bytes(synthetic_e8000_image()))
            out.write_bytes(b"keep")

            with self.assertRaises(FileExistsError):
                # Bypass hash gate only for overwrite check: run_patch checks output existence first.
                gate_patcher.run_patch(inp, out, force=False)
            self.assertEqual(out.read_bytes(), b"keep")

            with self.assertRaisesRegex(ValueError, "Unsupported stock image"):
                gate_patcher.run_patch(inp, out, force=True)
            self.assertEqual(out.read_bytes(), b"keep")

            # Verify write_atomic replaces cleanly and leaves no temp file.
            gate_patcher.write_atomic(out, b"updated")
            self.assertEqual(out.read_bytes(), b"updated")
            self.assertEqual(sorted(p.name for p in tmp_dir.iterdir()), ["in.bin", "out.bin"])

    def test_experimental_bricking_warning_is_explicit(self):
        self.assertIn("highly experimental", gate_patcher.EXPERIMENTAL_WARNING)
        self.assertIn("permanently brick", gate_patcher.EXPERIMENTAL_WARNING)
        self.assertIn("no documented hardware recovery", gate_patcher.EXPERIMENTAL_WARNING)
        img = bytes(synthetic_e8000_image())
        synthetic_profile = {
            "model": "DU-E8000",
            "version": "4.10.0.0",
            "series": 0x12,
            "unit": 0x00,
            "board": 1,
            "size": len(img),
            "sha256": hashlib.sha256(img).hexdigest(),
        }
        with tempfile.TemporaryDirectory() as tmp:
            inp = Path(tmp) / "in.bin"
            out = Path(tmp) / "out.bin"
            inp.write_bytes(img)
            stdout, stderr = io.StringIO(), io.StringIO()
            with patch.object(
                gate_patcher, "identify_stock_image", return_value=("synthetic-e8000", synthetic_profile)
            ), redirect_stdout(stdout), redirect_stderr(stderr):
                code = gate_patcher.main(["-i", str(inp), "-o", str(out), "--json"])
            self.assertEqual(code, 0)
            report = json.loads(stdout.getvalue())
            self.assertTrue(report["experimental"])
            self.assertIn("highly experimental", report["warning"])
            self.assertIn("permanently brick", report["warning"])
            self.assertIn("permanently brick", stderr.getvalue())


@unittest.skipUnless(
    os.environ.get("CRANKLINK_DU_E8000_DAT") or os.environ.get("CRANKLINK_DU_E8000_IMAGE"),
    "set CRANKLINK_DU_E8000_DAT or CRANKLINK_DU_E8000_IMAGE for stock DU-E8000 patcher tests",
)
class StockDuE8000GatePatcherTests(unittest.TestCase):
    def test_cli_verify_and_roundtrip(self):
        src = Path(
            os.environ.get("CRANKLINK_DU_E8000_DAT") or os.environ["CRANKLINK_DU_E8000_IMAGE"]
        )
        ext = ".dat" if src.suffix.lower() == ".dat" else ".bin"
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / f"patched{ext}"
            proc = subprocess.run(
                [
                    sys.executable,
                    str(TOOLS_DIR / "patch_e8000_ble_gate.py"),
                    "--input",
                    str(src),
                    "--output",
                    str(out),
                    "--verify",
                    "--json",
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            report = json.loads(proc.stdout)
            self.assertEqual(report["version"], "4.10.0.0")
            self.assertFalse(report["physically_tested"])
            self.assertTrue(report["experimental"])
            self.assertIn("permanently brick", report["warning"])
            self.assertIn("permanently brick", proc.stderr)
            self.assertTrue(report["verified"])
            self.assertEqual(report["verification"]["status"], "passed")
            self.assertEqual(report["verification"]["display_slot_nvm_commits"], 2)
            self.assertTrue(out.exists())
            if ext == ".dat":
                decoded = gate_patcher.decode_container(out.read_bytes())
                self.assertEqual(len(decoded), 88346)
                self.assertEqual(sum(decoded) & 0xFF, report["checksum_u8"])
