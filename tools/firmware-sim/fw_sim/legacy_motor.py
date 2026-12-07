"""Isolated, hash-pinned DU-E8000 D-controller probes, not a full-chip emulator.

Only E-TUBE frame send, inter-MCU queueing, delay stubs and physical NVM
commit/ready boundaries are modeled. Unchanged stock MN101 instructions execute
command dispatch, ownership/routing checks, settings handlers, validation,
NVM staging and reply builders. Full boot, interrupts and physical bus timing
remain outside this probe's coverage.
"""
import hashlib
from .mn101 import MN101Machine, unpack_pc

PROFILES = {
    'du-e8000-4.10.0': {
        'size': 88346,
        'sha256': '50ee8cdfb65aca45e8ac1196626edd94eb2d5acf56f554f5c41eccc4189f86b3',
        'dispatch': 0x0B612,
        'drain': 0x0E078,
        'send_builder': 0x0BC2E,
        'tx_hook': 0x061B3,
        'delay_hook': 0x0BCB0,
        'nvm_commit': 0x0A515,
        'nvm_status': 0x0A521,
        'rx_uart_hook': 0x12F5C,
        'model_params_hook': 0x12427,
        'ram_model_params': 0x1065,
        'ram_display_slot': 0x0E2D,
        'ram_owner_slot': 0x0E33,
        'ram_pclink_level': 0x004D,
        'ram_auth_state': 0x154D,
        'ram_dest_selector': 0x107E,
        'ram_auth_result': 0x1084,
        'tramp_auth_receipt': 0x5BDA,
        'tramp_dest_reply': 0x5BB6,
    },
    'du-e8000-4.6.0': {
        'size': 68667,
        'sha256': '0862a31f8210ff316b2c5ef25a87dcf0f3be6bff22af79fab08c61fe62613d88',
        'dispatch': 0x0AF30,
        'drain': 0x0D5F8,
        'send_builder': 0x0B515,
        'tx_hook': 0x05B6A,
        'delay_hook': 0x0B597,
        'nvm_commit': 0x09EC0,
        'nvm_status': 0x09ECC,
        'rx_uart_hook': None,
        'model_params_hook': None,
        'ram_model_params': None,
        'ram_display_slot': 0x0DE5,
        'ram_owner_slot': 0x0DEB,
        'ram_pclink_level': 0x004D,
        'ram_auth_state': None,
        'ram_dest_selector': None,
        'ram_auth_result': None,
        'tramp_auth_receipt': None,
        'tramp_dest_reply': None,
    },
}


def identify_profile(image):
    digest = hashlib.sha256(image).hexdigest()
    for name, profile in PROFILES.items():
        if len(image) == profile['size'] and digest == profile['sha256']:
            return name, profile
    raise RuntimeError('unsupported DU-E8000 probe image SHA-256')


class LegacyMotor(MN101Machine):
    def __init__(self, image, display_slot=0x10, owner_slot=0x10, pclink_level=1, auth_state=2, profile=None):
        if profile is None:
            self.profile_name, self.profile = identify_profile(image)
        elif isinstance(profile, tuple):
            self.profile_name, self.profile = profile
        else:
            self.profile_name, self.profile = profile.get('name', 'custom'), profile
        if len(image) != self.profile['size']:
            raise RuntimeError('DU-E8000 probe image length mismatch for selected profile')
        super().__init__(image, ram_start=0, ram_end=0x2800, address_bits=20)
        self.output = []
        self.boundaries = []
        self.nvm_commits = 0
        self.model_params_seed = bytes([0, 0, 0, 0])
        self.set_session_state(
            display_slot=display_slot,
            owner_slot=owner_slot,
            pclink_level=pclink_level,
            auth_state=auth_state,
        )

    def set_session_state(self, display_slot=None, owner_slot=None, pclink_level=None, auth_state=None):
        """Seed synthetic bus-session RAM state; no physical boot or bus handshake is claimed."""
        p = self.profile
        if display_slot is not None:
            self.write(p['ram_display_slot'], display_slot)
        if owner_slot is not None:
            self.write(p['ram_owner_slot'], owner_slot)
        if pclink_level is not None:
            self.write(p['ram_pclink_level'], pclink_level)
        if auth_state is not None and p['ram_auth_state'] is not None:
            self.write(p['ram_auth_state'], auth_state)
        if p['ram_dest_selector'] is not None:
            self.write(p['ram_dest_selector'], 1)
        if p['ram_auth_result'] is not None:
            self.write(p['ram_auth_result'], 0, 2)

    def _ret(self):
        self.pc = unpack_pc(self.pop(3), 20)

    def step(self):
        p = self.profile
        if self.pc == p['tx_hook'] * 2:
            dest_slot = self.d[0]
            buf = self.a[0]
            length = self.read(buf)
            frame = bytes(self.read(buf + i) for i in range(length + 2))
            self.output.append((dest_slot, frame))
            self.boundaries.append(('modeled-tx', dest_slot, len(frame)))
            self.d[0] = 1
            self._ret()
            return
        if self.pc == p['delay_hook'] * 2:
            self.boundaries.append(('modeled-delay',))
            self._ret()
            return
        if self.pc == p['nvm_commit'] * 2:
            self.nvm_commits += 1
            self.boundaries.append(('modeled-nvm-commit', self.nvm_commits))
            self._ret()
            return
        if self.pc == p['nvm_status'] * 2:
            self.boundaries.append(('modeled-nvm-status',))
            self.d[0] = 1
            self._ret()
            return
        if p['rx_uart_hook'] is not None and self.pc == p['rx_uart_hook'] * 2:
            self.boundaries.append(('modeled-rx-queue', self.d[0]))
            self._ret()
            return
        if p['model_params_hook'] is not None and self.pc == p['model_params_hook'] * 2:
            self.boundaries.append(('modeled-model-params',))
            for i, b in enumerate(self.model_params_seed):
                self.write(p['ram_model_params'] + i, b)
            self._ret()
            return
        super().step()

    def execute(self, entry, budget=50000):
        self.sp = 0x2600
        result = self.run(entry, budget=budget)
        if not result['returned']:
            raise RuntimeError(result['error'])
        return result

    def send_reply_builder(self, trampoline_addr, dest_slot):
        """Invoke a stock reply builder trampoline to exercise shared TX buffer behavior."""
        start = len(self.output)
        self.a[0] = trampoline_addr
        self.d[0] = dest_slot
        result = self.execute(self.profile['send_builder'] * 2)
        return self.output[start:], result

    def command(self, source_slot, payload, drain=True):
        """Deliver one framed E-TUBE command ([len, flags, group, opcode, ...]) and drain queued replies."""
        if not 4 <= len(payload) <= 20:
            raise ValueError('motor probe frame must contain 4..20 bytes')
        buf = 0x2000
        for i, byte in enumerate(payload):
            self.write(buf + i, byte)
        self.d[0] = source_slot
        self.a[0] = buf
        start = len(self.output)
        result = self.execute(self.profile['dispatch'] * 2)
        if drain:
            self.execute(self.profile['drain'] * 2)
        return self.output[start:], result
