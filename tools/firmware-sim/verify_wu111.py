#!/usr/bin/env python3
"""Replay the WU111 bench captures: run the real CLI against the bench-calibrated
WU111 peer and require the same gateway frames, exit codes and errors.

One modeled device serves every case in capture order, so the gateway's stale
notification buffer must carry across connections exactly as on hardware.
"""
import argparse
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
from fw_sim.gatt import read_request_line
from fw_sim.wu111_gatt import Wu111BenchEndpoint, Wu111Device

HERE = Path(__file__).resolve().parent
FIXTURE = HERE / 'wu111-bench-2026-12-07.json'
NAMES = {0x2AFF: 'feature', 0x2AFA: 'pce', 0x2AF9: 'pce_response', 0x2AFE: 'free', 0x2AFD: 'free_response'}


def frames(entries):
    return [(f['dir'], f['ch'], f['bytes']) for f in entries]


def trace_frames(path):
    out = []
    for line in path.read_text().splitlines():
        d = json.loads(line)
        ch = int(d['characteristic'][4:8], 16)
        out.append((d['direction'], NAMES[ch], d['bytes']))
    return out


def seed_buffer(fixture):
    """Bytes the buffer held before the first captured reply (03/00 -> 2 bytes)."""
    first = next(f for f in fixture['cases']['detect-system']['frames'] if f['dir'] == 'rx')
    data = bytes.fromhex(first['bytes'])
    return bytes(2) + data[2:]


def run_case(binary, device, case, folder):
    sock = Path(folder) / 'wu111.sock'
    sock.unlink(missing_ok=True)
    trace = Path(folder) / 'trace.jsonl'
    trace.unlink(missing_ok=True)
    listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    listener.bind(str(sock))
    listener.listen(1)
    listener.settimeout(20)
    failures, endpoints = [], []

    def serve():
        try:
            connection, _ = listener.accept()
            endpoint = Wu111BenchEndpoint(device)
            endpoints.append(endpoint)
            with connection:
                while line := read_request_line(connection):
                    try:
                        response = endpoint.request(json.loads(line))
                    except (ValueError, RuntimeError, KeyError, TypeError) as error:
                        response = dict(ok=False, error=str(error))
                        failures.append(str(error))
                    connection.sendall(json.dumps(response).encode() + b'\n')
                    if endpoint.closed:
                        break
        except Exception as error:  # noqa: BLE001 - reported to the caller
            failures.append(str(error))
        finally:
            for endpoint in endpoints:
                endpoint.close()

    worker = threading.Thread(target=serve, daemon=True)
    worker.start()
    try:
        process = subprocess.run(
            [str(binary.resolve()), '--port', 'ble-sim:' + str(sock), '--read-only', '--passkey', '000000',
             '--json', '--trace', str(trace)] + case['args'],
            capture_output=True, text=True, timeout=60)
        worker.join(10)
        if worker.is_alive():
            raise RuntimeError('WU111 peer did not terminate')
    finally:
        listener.close()
    error = next((l.removeprefix('error: ') for l in process.stderr.splitlines() if l.startswith('error: ')), None)
    return dict(exit=process.returncode, error=error, failures=failures,
                frames=trace_frames(trace) if trace.exists() else [])


def replay(binary, fixture_path=FIXTURE):
    fixture = json.loads(fixture_path.read_text())
    device = Wu111Device(seed_buffer(fixture))
    results = {}
    with tempfile.TemporaryDirectory(prefix='wu111-') as folder:
        for name, case in fixture['cases'].items():
            got = run_case(binary, device, case, folder)
            want = frames(case['frames'])
            mismatch = next((i for i, (a, b) in enumerate(zip(got['frames'], want)) if a != b), None)
            if mismatch is None and len(got['frames']) != len(want):
                mismatch = min(len(got['frames']), len(want))
            results[name] = dict(
                frames_match=mismatch is None, first_mismatch=mismatch,
                got=got['frames'][mismatch] if mismatch is not None and mismatch < len(got['frames']) else None,
                want=want[mismatch] if mismatch is not None and mismatch < len(want) else None,
                exit_match=got['exit'] == case['exit'], error_match=got['error'] == case['error'],
                sim_error=got['error'], peer_failures=got['failures'], frames=len(want))
    return dict(fixture=fixture_path.name, firmware_executed=False, cases=results,
                passed=all(r['frames_match'] and r['exit_match'] and r['error_match'] and not r['peer_failures']
                           for r in results.values()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--binary', type=Path, required=True)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    report = replay(args.binary)
    text = json.dumps(report, indent=2)
    if args.output:
        args.output.write_text(text + '\n')
    print(text)
    raise SystemExit(0 if report['passed'] else 1)


if __name__ == '__main__':
    main()
