"""Bench-calibrated EW-WU111 gateway peer for the real Cranklink BLE client.

Every reply below was observed on a physical EW-WU111 (gateway firmware 4.6.0.0)
powered by an SM-PCE02 with no drive unit (``wu111-bench-2026-12-07.json``).
No WU111 firmware executes here: the gateway handlers live behind the separate
Nordic radio application and are not profiled. The peer therefore models only:

* the gateway's 10-byte PCE notification buffer, which is never cleared.
  Each reply overwrites only its own length, so the tail repeats bytes from
  earlier replies, including replies from earlier connections;
* normal/slave and normal/master routing (``03``/``04``), PnP and its empty
  bitmap (``1D``/``1B``), revision, local stock GET, PC-link start, target
  selection and the bus-master metadata;
* the powered bench topology: SM-PCE02 (stock ``20/09``) is the bus master at
  logical slot zero. It answers the routed stock GET but never the routed
  connected-unit query ``01/14``.

Reply lengths are the minimal lengths consistent with every captured
overwrite; ``1D`` is 3 bytes because its last two buffer bytes never differed.
Radio, pairing and the PIN challenge reuse the synthetic GattEndpoint model.
"""
import json
import os
import socket
import sys
from collections import deque
from pathlib import Path
from .gatt import GattEndpoint, PCE_RESPONSE, FREE_RESPONSE, read_request_line
from .machine import require

BUS_MASTER_STOCK = (0x20, 0x09)  # SM-PCE02 legacy stock identity
GATEWAY_STOCK = (0x10, 0x08)  # EW-WU111
GATEWAY_REVISION = bytes([0x46, 0, 0, 0])  # 4.6.0.0
SLAVE_SLOT = 13


class Wu111Device:
    """State that survives GATT reconnects: routing role and the stale buffer."""
    def __init__(self, buffer=bytes.fromhex('0000000000ffff2809ff')):
        require(len(buffer) == 10, 'WU111 PCE notification buffer is 10 bytes')
        self.buffer = bytearray(buffer)
        self.master = False
        self.connections = 0
        self.lifecycle = []
        self.active_endpoint = None


class Wu111BenchEndpoint(GattEndpoint):
    modeled = ('bench-calibrated WU111 gateway replies, not firmware execution',
               'GATT radio/pairing/notification delivery', 'fixed synthetic PIN/challenge',
               'SM-PCE02 bus master without a drive unit', 'logical timing')

    def __init__(self, device=None):
        self.device = device if device is not None else Wu111Device()
        require(self.device.active_endpoint is None, 'modeled WU111 already has an active connection')
        self.device.connections += 1
        self.connection_id = self.device.connections
        self.device.active_endpoint = self
        self.subscriptions, self.queue = set(), deque()
        self.auth_stage, self.access, self.closed = 0, False, False
        self.fault, self.drop_replies = None, False
        self.service, self.target = False, None
        self.pnp_done = False
        self.events = []
        self._lifecycle('gatt-connect')

    def _lifecycle(self, kind, **fields):
        self.device.lifecycle.append(dict(kind=kind, connection=self.connection_id, **fields))

    def _reply(self, payload):
        self.device.buffer[:len(payload)] = payload
        self.notify(PCE_RESPONSE, bytes(self.device.buffer))

    def pce(self, data):
        require(data[:1] == b'\0' and len(data) >= 2, 'only unfragmented PCE commands supported')
        control, params = data[1], data[2:]
        self._lifecycle('pce', bytes=data.hex())
        if control == 0x03 and params in (b'\0', b'\x20'):
            self.device.master = params == b'\x20'
            self.service, self.target, self.pnp_done = False, None, False
            return self._reply(b'\x23\0')
        if control == 0x04 and not params:
            return self._reply(bytes([0x24, 0xa0 if self.device.master else 0x80 | SLAVE_SLOT]))
        if control == 0x05 and not params:
            return self._reply(b'\x25' + GATEWAY_REVISION)
        if control == 0x13 and params == b'\x01\x1c\0':
            return self._reply(bytes([0x33, 1, 0x1e, *GATEWAY_STOCK]))
        if control == 0x0d and params == b'\0':
            # Battery/power flag, master series, compatibility flag.
            return self._reply(bytes([0x2d, 1, BUS_MASTER_STOCK[0], 0xff, 0]))
        if control == 0x1d and params == b'\0' and self.device.master:
            self.pnp_done = True
            return self._reply(b'\x3d\0\0')
        if control == 0x1b and not params and self.device.master:
            require(self.pnp_done, 'unmodeled 1B before PnP')
            return self._reply(b'\x3b\0\0\0\0')  # No remote component answered PnP.
        if control == 0x0c and params == b'\x01' and not self.device.master:
            self.service = True
            return self._reply(b'\x2c\0')
        if control == 0x06 and len(params) == 1 and self.service:
            self.target = params[0]
            return self._reply(b'\x26\0')
        raise RuntimeError('unmodeled WU111 gateway command ' + data.hex())

    def free(self, data):
        require(self.service and data[:1] == bytes([self.target]), 'acknowledged target selection required')
        self._lifecycle('free', bytes=data.hex())
        if data == b'\0\x01\x1c\0':
            # Captured verbatim, including the radio buffer's trailing bytes.
            self.notify(FREE_RESPONSE, bytes.fromhex('00011e2009ffff9009df'))
            return
        if data == b'\0\x01\x14\0':
            self._lifecycle('unanswered-routed-query', target=0)
            return
        raise RuntimeError('unmodeled WU111 routed command ' + data.hex())

    def close(self):
        if self.closed:
            return
        self.closed = True
        self.device.active_endpoint = None
        self._lifecycle('gatt-disconnect', master=self.device.master)


def serve(socket_path):
    """Serve the WU111 bench peer; one device persists across connections."""
    path = Path(socket_path).absolute()
    listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    old_umask = os.umask(0o077)
    try:
        listener.bind(str(path))
    finally:
        os.umask(old_umask)
    device = Wu111Device()
    try:
        listener.listen(1)
        print(f'WU111 bench peer ready: --port ble-sim:{path} --passkey 000000 '
              '(no drive unit; SM-PCE02 is the bus master)', flush=True)
        while True:
            connection, _ = listener.accept()
            endpoint = Wu111BenchEndpoint(device)
            try:
                connection.settimeout(30)
                with connection:
                    while line := read_request_line(connection):
                        failed = False
                        try:
                            response = endpoint.request(json.loads(line))
                        except (ValueError, RuntimeError, KeyError, TypeError) as error:
                            response, failed = dict(ok=False, error=str(error)), True
                        connection.sendall(json.dumps(response, separators=(',', ':')).encode() + b'\n')
                        if failed or endpoint.closed:
                            break
            except (OSError, ValueError, RuntimeError) as error:
                print(f'WU111 session failed: {error}', file=sys.stderr, flush=True)
            finally:
                connection.close()
                endpoint.close()
    finally:
        listener.close()
        path.unlink(missing_ok=True)
