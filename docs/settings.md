# Settings

`cranklink settings schema --model <model>` lists each family's field names, units, ranges, choices, OEM flags, and read-only fields. Models can be motor family aliases (`ep800-crg`, `ep600`, etc.) or catalogued component names such as `ST-6870-L`. Unknown model names are rejected. `cranklink settings <command> --help` covers options.

## App descriptions and units

The Android and web apps explain what each setting controls beside its value and editor. Peak torque limits motor torque; assist character changes the response to pedaling effort; start response controls how assistance builds when pedaling begins. Character and start response are levels, without an established time or percentage equivalent.

App controls use physical units for values, ranges, increments, pending changes, and backup previews:

| Setting | App units and supported range | Existing CLI / backup representation |
| --- | --- | --- |
| Light power allocation | 1.35–27 W, increments of 0.01 W | 135–2700 in hundredths of a watt |
| Speedometer calibration | −5–5%, increments of 0.5% | −50–50 in tenths of a percent |
| Service year | 2000–2099 | 0–99, years since 2000 |

The apps convert at the input/display boundary. Protocol values, CLI commands, saved JSON backups, and existing restore behavior retain their established units. Fields already expressed in physical units, such as km/h, Nm, and rpm, are not scaled again. Supported ranges still come from the connected model; converting units does not expand them.

## Market regions

The market region sets which assist speeds (and, on some motors, maximum power) the motor allows. The CLI and backup files call it `destination` and store it as a number; the apps and the CLI show the region name and its maximum assist speed (for example "Europe · max 25 km/h"). The lower bound in the table below only limits the assist speed setting; assist still works below it.

| Code | Region | Assist speed setting range | Motors |
| --- | --- | --- | --- |
| 0 | Europe | 15–25 km/h | All with a speed setting |
| 1 | United States | 19–32 km/h | All with a speed setting |
| 2 | Japan | 14–24 km/h | EP600, EP801, EP500 |
| 3 | Region 3 (market not identified) | 15–25 km/h | All with a speed setting |
| 4 | Region 4 (market not identified) | 15–25 km/h | EP800, EP800-CRG, E5100 |
| 4 | Korea | no separate speed setting | E6002, E6012 |
| 5 | US Class 3 | 19–45 km/h | EP600, EP801, EP500 |

cranklink writes only speeds inside the selected region's range. Codes not listed for a motor are not accepted for it.

## Component settings

Use `-c <MODEL>` / `--component <MODEL>` with `probe` or `settings read`, `set`, `restore`, and `batch`. A slot from a fresh `units` inventory also works. Named selection uses cached identities to avoid querying unrelated ambiguous components. `units --stock-only` lists stock identities and unresolved candidates without optional part/model queries. When both selectors are supplied they must match the same connected component. Without an explicit selector the CLI retains its drive-unit selection behavior. As for drive units, `set` and batches containing a `set` require `-s <SERIAL>` (from `probe`); sibling components such as left and right levers share a schema, so a slot or model name alone does not identify the unit.

Component sessions use the stock identity and, where necessary, a part discriminator to select an exact catalog model. They read the component application version without issuing motor cargo/RX queries. Unknown or unresolved identities are rejected. A catalog entry does not automatically grant a settings layout: components without an implemented schema return no fields and `capabilities.settings_available: false` in full snapshots.

Generic component serial replies declare six identity bytes. A fixed-width BLE
notification may include a seventh trailing byte; component identity and backup
checks use the six declared bytes. Motor firmware and authentication keep their
strict DCAS serial-padding checks.

| Components | Fields |
| --- | --- |
| Classic wired ST/SW Di2 controls (6770, 6870, 9070, R785) | `switch-a-function`, `switch-b-function`; auxiliary C/S channels are read-only |
| 11-speed dual-control levers (R9150/R9170, R8050/R8070, RX815, R9171, R8071) | `switch-a-function`, `switch-b-function` (with D-Fly 10..13); `switch-c-function`, `switch-s-function` (with display controls 4/5, D-Fly and 15 disabled) |
| STEPS handlebar switches SW-E7000-L, SW-E6000, SW-E6010-L | `switch-mode`; `switch-a-function`, `switch-b-function` (0..3 shifting, 6/7 assist); `switch-c-function` on SW-E6000 and `switch-s-function` on SW-E6010-L (0..7) |
| SW-E7000-R | `switch-a-function`, `switch-b-function` (0..3 shifting only) |
| SW-E8000-L | `switch-a-function`, `switch-b-function` (6/7 assist only) |
| 10-, 11- and 12-speed rear derailleurs: 6770, 6870, 9070, M8050/M9050, R8050/R9150, RX805/RX815/RX817, R9250, R8150, R7150, RX825, RX827-SGS, RX717-SGS, RX828-SGS | `multi-shift-speed`; `wireless-mode` and `bluetooth-passkey` on the 12-speed models; current and maximum derailleur adjustment are read-only |
| 10-, 11- and 12-speed front derailleurs: 6770, 6870, 9070, M8070/M9050/M9070, R8050/R9150, RX815, R9250, R8150, R7150, RX825 | `synchro-shift-interval` where supported; current and maximum derailleur adjustment are read-only |
| SM-BMR1, SM-BMR2, BM-DN100, BT-DN110, BT-DN300 power units | `multi-shift-limit.up`, `multi-shift-limit.down` (2, 3, or 255 for unlimited) |
| MU-S705, MU-UR500, MU-UR510, MU-UR520 internal hubs | `hub-adjustment` (−4…4, live maximum must be 4); `hub-gear-count` on S705 (8/11) and UR500/UR510 (5/8/11) |
| SC-M9050/M9051, SC-E8000/E6100/E7000, SC-EM800, SC-EN500/EN600/EN610 cycle computers | Model-specific `display-beep`, `display-distance-unit`, `display-backlight`, `display-language`, `display-brightness`, and `display-time`; `bluetooth-passkey` on SC-E8000/E6100/E7000/EM800/EN600/EN610 |
| EW-WU101, EW-WU111, EW-EN100 wireless units | `bluetooth-passkey` (6-digit numeric PIN) |

The schema is authoritative for exact model variants. Components without a verified layout have no named settings: wired 12-speed levers (R9250, R8150) and the SW-EN600/SW-EM800 switches use six-bit function codes, and wireless 12-speed levers (R9270, R8170, R7170, RX825, R9271, R8171) are configured through another unit. Start gear and AutoShift cadence are drive-unit settings, not hub ones. Firmware may reject an individual service; a full read reports that field under `unavailable`. These layouts are covered by protocol tests, not hardware validation.

Switch A/B values are wire channels: 0 front up, 1 front down, 2 rear up, 3 rear down; SW-S705 accepts only 2/3. Writes preserve the sibling nibble and meaningful auxiliary channels, while reserved SET bytes stay zero instead of copying GET padding. Component edits also reject current values outside their writable schema so every accepted change has a restorable backup. Value meanings:

| Setting | Values |
| --- | --- |
| `switch-mode` | 0 shifting, 2 assist, 1 mixed (read-only: buttons A and B disagree). Writing 0 or 2 replaces both `switch-a-function` and `switch-b-function`, keeping a swapped A/B order. Make sure another switch still changes assist mode before setting a STEPS switch to shifting. |
| `switch-a-function`, `switch-b-function` | 0 front up, 1 front down, 2 rear up, 3 rear down (SW-S705: 2 or 3 only; 11-speed levers: 10..13 D-Fly; STEPS: 6 assist up, 7 assist down where the switch offers them) |
| `switch-c-function`, `switch-s-function` | 0..3 shifting, 4 display screen/left, 5 display mode/right; 11-speed levers add 10..13 D-Fly and 15 disabled, STEPS switches add 6/7 assist |
| `wireless-mode` | 1 ANT+ only, 2 Bluetooth only, 3 Bluetooth and ANT+; 0 (radio off) is shown but never offered. ANT+ only cannot be set or restored over Bluetooth, since it would end the session |
| `bluetooth-passkey` | Six digits; 000000 and 999999 are refused as new values. A change's backup keeps the previous passkey, never the new one |
| `display-time` | Minutes from midnight. The write is confirmed even if the clock ticks over a minute; clock backups are never restored |
| `multi-shift-speed` (rear) | 0 off, 1 very slow, 2 slow, 3 normal, 4 fast, 5 very fast, 6 super fast |
| `synchro-shift-interval` (front) | 0 normal, 1 slow, 2 very slow |
| `display-language` | 0 English, 1 French, 2 German, 3 Dutch, 4 Italian, 5 Spanish |
| `display-beep` | 0 off, 1 on |
| `display-distance-unit` | 0 kilometres, 1 miles |
| `display-backlight` | 0 off, 1 on, 2 manual |
| `display-brightness` | 20, 40, 60, 80 or 100 percent |
| `display-time` | 0..1439 (minutes from midnight, e.g. 1045 = 17:25) |
| `wireless-mode` | 0 BLE and ANT+, 1 ANT+ only |
| `bluetooth-passkey` | 6-digit numeric PIN (e.g. "123456", rejects 000000 and 999999) |

```sh
cranklink settings schema --model ST-6870-L
cranklink --port usb -c ST-6870-L -s <SERIAL> settings read
cranklink --port usb -c ST-6870-L -s <SERIAL> settings set switch-a-function 2 --backup lever-before.json
cranklink --port usb -c ST-6870-L -s <SERIAL> settings restore lever-before.json --backup lever-current.json
```

The web app uses the same Rust schemas. After connecting, select the target in **Active component**; discovery lists the connected models and slots. Refresh the inventory after changing the bus. Component selection reads a fresh identity and settings snapshot before displaying controls. Save or discard staged edits before switching targets. Read-only and unavailable fields cannot be staged, and catalogued models without a settings layout display an explicit unavailable message. Motor tuning and firmware actions appear only for drive units.

Browser saves create durable local backups before each SET and require verified receipts. The Backups page offers restore only for the selected model and serial, and only while no edits are staged; switching components retains other backups for download. Full configuration snapshots are downloadable records; restore uses the setting backups created before writes. Batches run in order (apart from the region-change ordering under [Batch plans](#batch-plans)) and can partially apply on failure, so keep their backups for recovery. Restoring a save restores all of its backups in one batch, so a region change is undone together with its speed or power limit. WebMCP exposes inventory and component selection through `cranklink_list_components` and `cranklink_select_component`, with the same target and staging guards.

Signed values can be supplied directly, for example `cranklink --port usb -c MU-UR500 -s <SERIAL> settings set hub-adjustment -3 --backup hub-before.json`. Hub adjustment can acknowledge acceptance before its actuator reaches the target. Cranklink sends one SET and polls GET for a three-second completion window, checking the live maximum on every reply. Individual transport calls retain their own timeouts. Setting the current value still sends one SET so it can cancel a different pending target; the receipt's `changed` field remains false. An unfinished adjustment reports an uncertain outcome and retains its backup; it is never automatically retried.

Stock-firmware simulator checks cover exact MU-UR500 and cycle-computer images, including CLI reads, writes, backups and restores. Browser tests additionally drive the current UI and WASM through SC-EM800 4.6.0 and MU-UR500 3.3.1 save, power-cycle, readback and restore flows, and an unfinished hub adjustment. See [simulator coverage](firmware-simulator.md) for executable versions and modeled storage/actuator boundaries. Catalog recognition alone does not imply firmware execution coverage.

## E8000 / E8080 drive units

E8000/E8080 implements wheel circumference, mounting angle, and lamp settings. From D4.1.0, including D4.6.0, it also exposes `destination`: `0` Europe or `1` United States. The apps label this **Region & assist speed**, with nominal assist limits of 25 and 32 km/h. This changes the market specification; it does not write an independent speed parameter. [ST Unlocker's E8000 firmware guidance](https://www.stunlocker.com/index.html) likewise distinguishes region changes on firmware newer than D4.3.2 from independent speed adjustment on older firmware.

Use offline schemas `--model e8000-pre41` and `--model e8000`. Live reads select the schema from the motor identity and D firmware. Japan, Taiwan, other region codes, and an arbitrary `speed-limit` setting are not enabled by this implementation. If the current region is outside the admitted EU/US choices, a change is refused before backup or SET so the original value remains restorable.

```sh
cranklink --port usb settings read destination
cranklink --port usb -s <SERIAL> settings set destination 1 --backup e8000-region-before.json
cranklink --port usb settings restore e8000-region-before.json --backup e8000-region-current.json
```

Automatic CLI routing selects master for region, wheel and lamp writes. On bikes with SC-E8000 displays, the web and Android apps automatically select normal Bluetooth routing. On DU-E8000/E8080 firmware below D4.9.0, region and wheel circumference saves/restores can run over that route with verified readback and backups; on D4.9.0 and newer, stock firmware rejects region and wheel circumference writes from the display slot over normal Bluetooth routing (`0x003A`) and requires a wired SM-PCE02 USB connection (assist tuning remains wireless), unless `--allow-e8000-ble-regulation-writes` is passed on the CLI for [patched firmware](e8000-ble-gate-patcher.md) or a non-display BLE gateway. Settings requiring bus master routing (such as lamp output) or bikes requiring master separation (such as DU-EP800 on SC-E7000/EW-EN100 displays) likewise provide guidance to connect using a USB PCE cable. See [Bluetooth routing](bluetooth.md#connection-mode).

On EP-series drive units (EP800, EP600, EP801, EP500), `assist-pattern` selects the active assist profile: `5` Profile 1 or `6` Profile 2. The apps label it **Active assist profile**; each profile keeps its own `profile1.*` or `profile2.*` torque, assist character and start response.

## Legacy assist tuning (E8000, E7000, E6100)

Older e-MTB and trekking drive units use dedicated assist opcodes rather than dual profile structures:

- **DU-E8000** (from D4.1.0) and **DU-E7000**:
  - `assist-pattern`: Preset mode (`2` Dynamic, `3` Explorer, `4` Custom). The apps label this **Assist mode preset**. Dynamic stages Boost High and Trail Low; Explorer stages Boost Medium and Trail Medium; manual Boost/Trail level changes select Custom. Unavailable assist levels are never auto-staged.
  - `boost-level`: Boost assist level (`0` Low, `1` Medium, `2` High).
  - `trail-level`: Trail assist level (`0` Low, `1` Medium, `2` High).
  - On DU-E8000, Boost levels correspond to assist ratios of 150%, 200%, and 300% at 70 Nm torque limit and 500 W power ceiling; Trail levels correspond to 70%, 90%, and 110%.
  - On DU-E7000, Boost levels correspond to assist ratios of 143%, 191%, and 238% at 60 Nm torque limit; Trail levels correspond to 76%, 91%, and 105%.
  - Custom assist ratios outside the three factory presets (0–300%, such as motors previously tuned with another tool) read and display as `"custom (N%)"` instead of being marked unavailable. Overwriting them with a preset preserves existing torque and power bytes in the same record, and restoring the pre-write backup writes the original custom ratio back.
- **DU-E6100**:
  - `assist-pattern`: Motor response pattern (`0` Comfort, `1` Sportive). Comfort delivers smooth, gradual assist ramp-up; Sportive delivers responsive, higher initial torque.

Offline schemas use `--model e8000`, `--model e7000`, or `--model e6100`. Earlier E8000 firmware (`--model e8000-pre41`) does not support assist mode tuning.

```sh
cranklink --port usb settings read assist-pattern
cranklink --port usb -s <SERIAL> settings set boost-level 2 --backup boost-before.json
cranklink --port usb settings restore boost-before.json --backup boost-current.json
```

## E6000-family drive units

E6000 and E6001/E6010/E6050 expose wheel circumference (2000–2400 mm), mounting angle (0–45°), and lamp off/on. E6002/E6012 additionally expose the [market region](#market-regions) (`destination`) from D3.3.0: `0` EU, `1` US, or `4` Korea. There is no independent assist-speed control. The browser chooses the schema from the live identity and D firmware, and changing region stages no speed-limit write.

Offline schemas use `--model e6000`, `e6001`, `e6002-pre33`, or `e6002`. Live identities distinguish the generations: `08/00` E6000, `0A/00` or `0C/00` E6001 family, and `15/00` E6002/E6012. Known product attributes distinguish shared-series variants; unsupported discriminator queries are omitted.

E6000/E6001-family writes require no motor authentication. E6002/E6012 use legacy authentication from D3.4.0 and none earlier. These additions have synthetic identity, authorization, backup and readback tests. Both board variants of E6002 D3.3.0/D3.4.0 also execute stock region storage and reload routines under a modeled resident ROM append service. Authentication, transport, erase/rollover and hardware remain outside that isolated check; see [simulator scope](firmware-simulator.md#older-family-region-storage).

## Protected writes

Fields flagged `oem` (factory limits) require drive-unit authentication. A `set`, `restore` or `batch` that writes one runs it automatically with the live serial; with `--no-auth` it is refused instead. `--unit-auth` (alias `--ble-unit-auth`) forces authentication before every connected settings command, reads included, except `set --dry-run`, and cannot be combined with `--no-auth`. The web app adds it for EP600, EP801 and EP500 motors to every save and restore, and to reads over Bluetooth. The protocol is chosen from the live motor identity; see [modern and legacy motors](../README.md#terms):

| Family | Authentication |
| --- | --- |
| EP800, EP800-CRG, E5100 | Legacy |
| EP600, EP600-CRG, EP801, EP801-CRG, EP500 | Modern |
| E8000, E8080 | Legacy from D4.7.0, none earlier |
| E7000, E6100, E6110, E6180 | Legacy from D4.4.0, none earlier |
| E6100-CRG, E6180-TRK | Legacy |
| E6000 family | None before D3.4.0; protected writes blocked on later firmware |

Only EP800-CRG settings are validated on hardware. Other families have protocol-test coverage; firmware execution is limited to the exact profiles and operations listed in [simulator coverage](firmware-simulator.md).

## Backups and restore

In short: every write saves a backup of the old value first, `settings restore <file>` puts it back, and you should power-cycle the bike and read again to confirm a change stuck. The detailed rules follow.

- `set` and batches containing a `set` require `-s <SERIAL>`, checked before connecting; `--dry-run`, reads and restores do not.
- `set --dry-run` reads the device and runs the same checks as the write (region limits, OEM torque bounds, drivetrain, calendar), then reports the current value and, for numeric fields, the `planned_parameters` the SET would send and whether it would change the value (`changed`). It takes no backup, sends no SET and skips unit authentication, but refuses `--no-auth` for a protected setting as the write does.
- Every `set` writes a new backup file (component serial, original value, planned value) before sending, then verifies by readback. Component backups also record the settings model. Backup files are never overwritten.
- Each write reads the serial for its backup right before the SET and refuses, with no backup and no SET, if it differs from the serial verified when the session started. In a batch, earlier writes stay applied.
- If the PC-link stop or Bluetooth disconnect fails after a command completed, its receipt (including the backup path) is still printed before the error, and the command exits with an error.
- Destination, assist-profile, profile-display and maximum-power replies must echo the requested record selector; a reply for another record is refused before the backup, and the SET always names the requested record.
- `restore` takes such a backup, checks the serial, and writes a new backup of the current value first.
- Without `--backup`, both write to a new file in the current directory: `set` to `backup-<setting>-<serial>-<ms>.json` (dots in the setting name become underscores), `restore` to `backup-restore-<serial>-<ms>.json`. The receipt prints the path.
- Component restores also require the same catalog model in the backup; shared fields changed since the backup are preserved. Existing motor backups remain compatible.
- A `settings read --output` snapshot is not a restore input.
- Readback does not prove persistence. Power-cycle the bike and read again.

## Batch plans

```json
[
  {"op": "read"},
  {"op": "set", "name": "profile1.eco.character", "value": 4},
  {"op": "restore", "file": "eco-before.json"}
]
```

```sh
cranklink -s <SERIAL> settings batch plan.json --backup-prefix run-01
```

1–128 operations run in order on one connection; relative `file` paths resolve from the plan's directory. One exception keeps region changes valid: when a region change (a `destination` write or restore) comes first, a later `speed-limit` or `max-power.*` write of the same change that fits both the current and the new region runs before it. It never moves past a read, another region change or an earlier write of the same setting; results and backup numbers keep plan order, and the journal's `order` lists the sequence that ran. In a plan with a region change, a step that would still fall outside its region is refused before any write. Each write gets its own backup. A batch is not atomic: on failure, earlier writes stay applied; restore them from their backups.

## Constraints

- Speed and maximum power are checked against the [market region](#market-regions). An EP800 with no region set cannot change speed; set a region first. The web and Android apps pick a compatible region automatically, and a staged region change moves the assist speed into the new range.
- A region change is refused while the current speed limit or maximum power is outside the new region's range: for example 32 km/h before switching to Europe (0), 15 km/h before switching to United States (1), or more than 400 W before switching to Region 3. Change the limit first, or put the region change and the new limit in one batch, region first. When neither order fits, as going from 15 km/h in Europe to 30 km/h in United States, the batch is refused before any write; first save a speed both regions allow (19–25 km/h here).
- On EP600, EP801 and EP500 ([modern motors](../README.md#terms)), per-mode torque must be one of the vendor levels for the motor's OEM torque bounds. Only the 20–85 and 20–50 Nm tables are verified; torque writes are refused on motors with other bounds.
- An unset maintenance calendar must be initialized with `maintenance-date YYYY-MM-DD` before editing year, month, or day individually.
- Bus slots can change after a power cycle. Select a component with `-c <MODEL>` or a slot from a fresh `cranklink units`.
