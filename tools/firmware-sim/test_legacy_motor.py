"""Stock DU-E8000 motor probes require locally supplied, exact decoded images."""
import os
from pathlib import Path
import unittest
from fw_sim.legacy_motor import LegacyMotor, PROFILES


class LegacyMotorSyntheticTests(unittest.TestCase):
    def test_wrong_image_is_rejected(self):
        with self.assertRaisesRegex(RuntimeError, 'SHA-256'):
            LegacyMotor(bytes(PROFILES['du-e8000-4.10.0']['size']))
        with self.assertRaisesRegex(RuntimeError, 'SHA-256'):
            LegacyMotor(bytes(PROFILES['du-e8000-4.6.0']['size']))

    def test_profiles_are_distinct_and_hash_pinned(self):
        hashes = {p['sha256'] for p in PROFILES.values()}
        self.assertEqual(len(hashes), len(PROFILES))
        for p in PROFILES.values():
            self.assertEqual(len(p['sha256']), 64)


@unittest.skipUnless(
    os.environ.get('CRANKLINK_DU_E8000_IMAGE'),
    'set CRANKLINK_DU_E8000_IMAGE to decoded DUE8000-D.4.10.0 image for stock motor probes',
)
class StockDuE8000D410Tests(unittest.TestCase):
    def setUp(self):
        self.image = Path(os.environ['CRANKLINK_DU_E8000_IMAGE']).read_bytes()

    def test_display_slot_regulation_writes_reject_with_003a_and_preserve_buffer_tail(self):
        # Normal BLE routing through SC-E8000 presents owner == display slot (0x10).
        motor = LegacyMotor(self.image, display_slot=0x10, owner_slot=0x10, pclink_level=1, auth_state=2)
        self.assertEqual(motor.profile_name, 'du-e8000-4.10.0')

        # Immediately after a 16/E2 auth receipt (trailing ff ff), 35/00 rejects with 3a00ffff.
        auth_tx, _ = motor.send_reply_builder(motor.profile['tramp_auth_receipt'], 0x10)
        self.assertEqual(auth_tx, [(0x10, bytes.fromhex('060016e2ffffffff'))])
        replies, result = motor.command(0x10, bytes.fromhex('06003500c8080000'))
        self.assertTrue(result['returned'])
        self.assertEqual(replies, [(0x10, bytes.fromhex('060035033a00ffff'))])
        self.assertEqual(motor.nvm_commits, 0)

        # Immediately after a 16/AE region read (trailing 00 00), 35/00 and 16/A8 reject with 3a000000.
        dest_tx, _ = motor.send_reply_builder(motor.profile['tramp_dest_reply'], 0x10)
        self.assertEqual(dest_tx[0][1][:4], bytes.fromhex('060016ae'))
        replies_tire, _ = motor.command(0x10, bytes.fromhex('06003500c8080000'))
        self.assertEqual(replies_tire, [(0x10, bytes.fromhex('060035033a000000'))])
        replies_dest, _ = motor.command(0x10, bytes.fromhex('060016a801000000'))
        self.assertEqual(replies_dest, [(0x10, bytes.fromhex('060016ab3a000000'))])
        self.assertEqual(motor.nvm_commits, 0)

    def test_distinct_pce_slot_accepts_regulation_writes_and_reads_back(self):
        # Wired SM-PCE02 slave mode obtains its own bus slot (0x20 != display 0x10).
        motor = LegacyMotor(self.image, display_slot=0x10, owner_slot=0x20, pclink_level=1, auth_state=2)

        replies_tire, _ = motor.command(0x20, bytes.fromhex('06003500c8080000'))
        self.assertEqual(replies_tire, [(0x20, bytes.fromhex('06003502c8080000'))])
        read_tire, _ = motor.command(0x20, bytes.fromhex('0300350400'))
        self.assertEqual(read_tire, [(0x20, bytes.fromhex('06003506c8080000'))])

        replies_dest, _ = motor.command(0x20, bytes.fromhex('060016a801010000'))
        self.assertEqual(replies_dest, [(0x20, bytes.fromhex('060016aa01010000'))])
        read_dest, _ = motor.command(0x20, bytes.fromhex('030016ac01'))
        self.assertEqual(read_dest, [(0x20, bytes.fromhex('060016ae01010000'))])
        self.assertEqual(motor.nvm_commits, 2)

    def test_unlinked_16_7c_drops_silently_and_linked_16_7c_responds(self):
        motor = LegacyMotor(self.image, display_slot=0x10, owner_slot=0xFF, pclink_level=0, auth_state=0)
        motor.model_params_seed = bytes([0x01, 0x02, 0x03, 0x04])
        unlinked_replies, _ = motor.command(0x20, bytes.fromhex('0200167c'))
        self.assertEqual(unlinked_replies, [])

        motor.set_session_state(owner_slot=0x20, pclink_level=1)
        linked_replies, _ = motor.command(0x20, bytes.fromhex('0200167c'))
        self.assertEqual(linked_replies, [(0x20, bytes.fromhex('0900167e01020304000000'))])

    def test_custom_assist_ratios_persist_across_preset_selection_on_display_slot(self):
        # Assist writes (16/98, 16/80) remain permitted from the display slot and preserve custom ratios.
        motor = LegacyMotor(self.image, display_slot=0x10, owner_slot=0x10, pclink_level=1, auth_state=0)
        r_boost, _ = motor.command(0x10, bytes.fromhex('0800169803e60046f401'))  # 230% Boost, 70 Nm, 500 W
        self.assertEqual(r_boost, [(0x10, bytes.fromhex('0900169a03e60046f40100'))])
        r_trail, _ = motor.command(0x10, bytes.fromhex('0800169802640046f401'))  # 100% Trail, 70 Nm, 500 W
        self.assertEqual(r_trail, [(0x10, bytes.fromhex('0900169a02640046f40100'))])
        r_pat, _ = motor.command(0x10, bytes.fromhex('0300168002'))  # Dynamic (2)
        self.assertEqual(r_pat, [(0x10, bytes.fromhex('0600168202000000'))])

        get_boost, _ = motor.command(0x10, bytes.fromhex('0300169c03'))
        self.assertEqual(get_boost, [(0x10, bytes.fromhex('0900169e03e60046f40100'))])
        get_trail, _ = motor.command(0x10, bytes.fromhex('0300169c02'))
        self.assertEqual(get_trail, [(0x10, bytes.fromhex('0900169e02640046f40100'))])


@unittest.skipUnless(
    os.environ.get('CRANKLINK_DU_E8000_460_IMAGE'),
    'set CRANKLINK_DU_E8000_460_IMAGE to decoded DUE8000-D.4.6.0 image for stock motor probes',
)
class StockDuE8000D460Tests(unittest.TestCase):
    def setUp(self):
        self.image = Path(os.environ['CRANKLINK_DU_E8000_460_IMAGE']).read_bytes()

    def test_display_slot_regulation_writes_succeed_before_4_9_0(self):
        motor = LegacyMotor(self.image, display_slot=0x10, owner_slot=0x10, pclink_level=1, auth_state=0)
        self.assertEqual(motor.profile_name, 'du-e8000-4.6.0')

        replies_tire, _ = motor.command(0x10, bytes.fromhex('06003500c8080000'))
        self.assertEqual(replies_tire, [(0x10, bytes.fromhex('06003502c8080000'))])
        read_tire, _ = motor.command(0x10, bytes.fromhex('0300350400'))
        self.assertEqual(read_tire, [(0x10, bytes.fromhex('06003506c8080000'))])

        replies_dest, _ = motor.command(0x10, bytes.fromhex('060016a801010000'))
        self.assertEqual(replies_dest, [(0x10, bytes.fromhex('060016aa01010000'))])
        read_dest, _ = motor.command(0x10, bytes.fromhex('030016ac01'))
        self.assertEqual(read_dest, [(0x10, bytes.fromhex('060016ae01010000'))])
        self.assertEqual(motor.nvm_commits, 2)
