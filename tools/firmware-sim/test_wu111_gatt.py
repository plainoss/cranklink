"""The bench-calibrated WU111 peer must reproduce every captured gateway reply."""
import json
import unittest
from fw_sim.gatt import FREE_COMMAND, FREE_RESPONSE, PCE_COMMAND, PCE_RESPONSE
from fw_sim.wu111_gatt import Wu111BenchEndpoint, Wu111Device
from verify_wu111 import FIXTURE, seed_buffer

WRITE = {'pce': PCE_COMMAND, 'free': FREE_COMMAND}
NOTIFY = {PCE_RESPONSE: 'pce_response', FREE_RESPONSE: 'free_response'}


def replay_frames(device, case):
    """Feed the captured client writes; return the peer's notifications in order."""
    endpoint = Wu111BenchEndpoint(device)
    endpoint.access = True  # Captures omit the authentication challenge.
    endpoint.subscriptions = {PCE_RESPONSE, FREE_RESPONSE}
    observed = []
    for frame in case['frames']:
        if frame['dir'] == 'tx' and frame['ch'] in WRITE:
            data = bytes.fromhex(frame['bytes'])
            (endpoint.pce if frame['ch'] == 'pce' else endpoint.free)(data)
            while endpoint.queue:
                n = endpoint.queue.popleft()
                observed.append((NOTIFY[n['characteristic']], bytes(n['value']).hex()))
    endpoint.close()
    return observed


class Wu111BenchReplayTests(unittest.TestCase):
    def setUp(self):
        self.fixture = json.loads(FIXTURE.read_text())

    def test_every_captured_reply_matches_across_reconnects(self):
        device = Wu111Device(seed_buffer(self.fixture))
        for name, case in self.fixture['cases'].items():
            with self.subTest(case=name):
                want = [(f['ch'], f['bytes']) for f in case['frames'] if f['dir'] == 'rx']
                self.assertEqual(replay_frames(device, case), want)

    def test_master_routing_round_trip_restores_slave(self):
        device = Wu111Device()
        endpoint = Wu111BenchEndpoint(device)
        endpoint.subscriptions = {PCE_RESPONSE}
        for command in ('000320', '0004', '001d00', '001b', '000300', '0004'):
            endpoint.pce(bytes.fromhex(command))
        replies = [bytes(n['value'])[:2].hex() for n in endpoint.queue]
        self.assertEqual(replies, ['2300', '24a0', '3d00', '3b00', '2300', '248d'])
        self.assertFalse(device.master)

    def test_buffer_tail_is_stale_not_cleared(self):
        device = Wu111Device(bytes.fromhex('2d0120ff00ffff2809ff'))
        endpoint = Wu111BenchEndpoint(device)
        endpoint.subscriptions = {PCE_RESPONSE}
        endpoint.pce(bytes.fromhex('000300'))
        self.assertEqual(bytes(endpoint.queue.popleft()['value']).hex(), '230020ff00ffff2809ff')

    def test_pnp_and_bitmap_require_master_routing(self):
        endpoint = Wu111BenchEndpoint(Wu111Device())
        with self.assertRaisesRegex(RuntimeError, 'unmodeled WU111 gateway command'):
            endpoint.pce(bytes.fromhex('001d00'))

    def test_routed_commands_require_service_and_target(self):
        endpoint = Wu111BenchEndpoint(Wu111Device())
        with self.assertRaisesRegex(RuntimeError, 'target selection'):
            endpoint.free(bytes.fromhex('00011c00'))


if __name__ == '__main__':
    unittest.main()
