# DU-E8000 4.10.0 BLE regulation-gate patcher

`tools/patch_e8000_ble_gate.py` patches stock **DUE8000-D 4.10.0.0** (Board 1 and Board 2)
offline so `destination` (`16/A8`) and `tire-circumference` (`35/00`) writes are accepted
over normal Bluetooth LE routing when the connected BLE gateway is also the bike's
registered display (`owner_slot == display_slot`), such as `SC-E8000`.

> **Safety warning (`ProtocolVerified`, `physically_tested: false`):**
> No `DU-E8000` firmware flash has been validated on physical hardware, and unlike `DU-EP800`,
> `DU-E8000` does not support `32/8C` resident bootloader dumps and has no documented hardware
> recovery procedure if flashing fails. Use at your own risk.

## Supported images

Only exact, unmodified stock `DUE8000-D.4.10.0` images matching the built-in SHA-256 hashes
are accepted (raw `.bin` or encrypted `.dat` containers):

| Profile | Board | Decoded bytes | Stock SHA-256 |
|---|---|---|---|
| `du-e8000-d-4.10.0-b1` | 1 | 88,346 | `50ee8cdfb65aca45e8ac1196626edd94eb2d5acf56f554f5c41eccc4189f86b3` |
| `du-e8000-d-4.10.0-b2` | 2 | 88,346 | `0df812b21bf2b7f613e27e1e65de7dde60850284e3241c4d100a87b76bd17588` |

Both boards contain identical MN101 application code (differing only in the `0x000CD` board byte)
and require `DUE8000-M 4.9.4`. Because the patched image retains version `4.10.0.0`, no
M-controller firmware change is required when updating from stock `4.10.0`.

## What changes

Stock `DUE8000-D 4.9.0+` checks `source_slot == owner_slot` (`0x0E33`) and then rejects writes
when `owner_slot == display_slot` (`0x0E2D`) with status `0x003A`. The patch replaces only the
4-nibble `branch eq` instruction (`owner_slot == display_slot`) with two MN101 2-nibble `nop`s
(`00 00`):

- **`destination` (`16/A8`)**: PC `0x0d3a8.1`, file offset `0x93a8..0x93aa` (`81 1a 63` → `01 00 60`)
- **`tire-circumference` (`35/00`)**: PC `0x0cc85.1`, file offset `0x8c85..0x8c87` (`81 7a a3` → `01 00 a0`)
- **`lighting-time` (`16/A0`, optional via `--include-lighting-time`)**: PC `0x0d34e.0`, file offset `0x934e..0x934f` (`a8 33` → `00 00`)

`source_slot == owner_slot` and drive-unit authentication checks remain intact.

## Create and verify a patched image

```sh
python3 tools/patch_e8000_ble_gate.py \
  --input due8000_d.4.10.0.dat \
  --output due8000_d.4.10.0.ble-patched.dat \
  --verify
```

For `.dat` inputs/outputs, install `tools/firmware-sim/requirements-test.txt` (PyCryptodome).
Inspect the resulting container before considering a wired `SM-PCE02` flash:

```sh
cranklink firmware inspect due8000_d.4.10.0.ble-patched.dat \
  --companion due8000_m.4.9.4.dat
```

Flashing `DU-E8000` still requires `--port usb` (`SM-PCE02`) and `--allow-unverified-model`
(plus `--expect-sha256` from `firmware inspect`). Over normal BLE on `DU-E8000` (`0x12`),
master mode (`--ble-master`) triggers a bus-master collision on `DU-E8000`, and `DUE8000-D`
does not implement `01/C0` slot retention (returning `0x3B`), which wired `boot_start_at`
now tolerates.

## Using Cranklink CLI over BLE after flashing

Because a patched `4.10.0` motor still reports version `4.10.0.0`, pass
`--allow-e8000-ble-regulation-writes` with `--ble-master=normal` when changing
`destination` or `tire-circumference` over BLE:

```sh
cranklink --port ble:<DEVICE_ID> --ble-master=normal --allow-e8000-ble-regulation-writes \
  settings set destination 1 --backup e8000-before.json
```

This override is also usable when connecting via a non-display BLE gateway (such as `EW-WU111`
/ `EW-WU101`, `unit = 0x08`) on stock `DU-E8000 4.9.0+`.

## Run regression tests

```sh
python3 -m unittest discover -s tools/firmware-sim -p 'test_e8000_ble_gate_patcher.py' -v
```

Set `CRANKLINK_DU_E8000_DAT` or `CRANKLINK_DU_E8000_IMAGE` to run the stock image round-trip
and `LegacyMotor` simulator verification test.
