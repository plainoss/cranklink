# Shimano STEPS DU-EP800 (D4.2.0) Protocol Architecture Overview

## 1. Executive Summary

This document summarizes the high-level protocol architecture and behavioral model of the **Shimano STEPS DU-EP800 (D4.2.0)** drive unit as observed on the E-TUBE bus and exercised by Cranklink's client and offline test harness.

The drive unit runs two coordinated microcontrollers:
- **D Application Processor**: An ARM Cortex-M communication microcontroller executing Thumb code. It acts as the E-TUBE bus node for the drive unit (bus identity `23/00`: series `0x23`, unit `0x00`), handling packet framing, node registration, PC-link session state, authentication, setting validation and persistence, and assist profile configuration.
- **M Motor Inverter Processor**: A motor-control microcontroller (Renesas RX24T family) dedicated to three-phase BLDC PWM generation, field-oriented control (FOC), and low-level torque sensing.

---

## 2. Bus Identity & High-Level Responsibilities

On the E-TUBE bus, the DU-EP800 / DU-EP800-CRG reports:
- **Series / Unit Identity**: `23/00` (series `0x23`, unit `0x00`, bus role = Drive Unit).
- **Product Attributes (`16/7C`)**: 7-byte product discriminator distinguishing standard (`"00\0\0\0\0\0"`) and cargo (`"00-CRG\0"`) variants.
- **Version Queries (`01/2C`, `01/84`)**: Reports both the D application version (e.g. `4.2.0.0`) and the paired M compatibility version.

The D processor maintains runtime state for:
- Connected peer slots and the active bus master/owner slot during PC-link sessions.
- Session authentication state (legacy challenge-response authentication for protected OEM fields).
- Cached configuration values hydrated from non-volatile storage on startup (assist profiles, market region, speed limit, wheel circumference, mounting angle, lamp output, and maintenance reminders).
- Bounded ingress packet fragment queues and outgoing wire reply buffers.

---

## 3. Communication Protocol & Command Persistence

### 3.1. Packet Framing & Command Dispatch

Packets arriving over the E-TUBE wire carry a length byte, routing/target slot header, command group and opcode bytes, and command-specific payload bytes:
- Standard read (`GET`) and write (`SET`) commands are grouped by subsystem (for example, group `0x01` for universal unit identity, `0x16` and `0x17` for drive-unit configuration and limits, `0x32` for PC-link session lifecycle, `0x35` for front wheel circumference, and `0x48` for maintenance odometer/date settings).
- The D processor validates the sender's bus role, active PC-link ownership, authentication level (for OEM-protected fields), and parameter bounds before applying any change.

### 3.2. Per-Setting Persistence & Non-Atomic Batches

Settings writes on the DU-EP800 are persisted **per command**, not via a client-driven atomic multi-setting transaction:

1. **Individual `SET` Execution**:
   - Each `SET` command validates its payload, stages the corresponding non-volatile storage record, commits that record immediately, updates the runtime cache upon commit confirmation, and returns a status reply.
   - Changing a setting requires no separate client-side commit packet before the value takes effect and persists.
2. **Client-Side Sequential Execution & Backups**:
   - Cranklink writes settings sequentially one command at a time: before each `SET`, it saves a backup of the current value, sends the `SET`, and confirms the result with a `GET` readback.
   - `cranklink settings batch` (and staged multi-setting saves in the web and Android apps) is **not atomic** on the wire: each operation executes in order with its own pre-write backup. If a later write fails, earlier writes remain applied and can be reverted using their saved backups. See [Batch plans](settings.md#batch-plans) for ordering rules and recovery details.

---

## 4. Assist Profiles & Speed Limit Behavior

The DU-EP800 supports **two independent user assist profiles** (Profile 1 and Profile 2), selected via `assist-pattern` (`5` = Profile 1, `6` = Profile 2).

### 4.1. Assist Profile Parameters

For each profile and assist mode (ECO, TRAIL, BOOST), the drive unit exposes per-mode tuning parameters (`0x16/0xF8`) alongside profile display labels and power/torque limits:

| Parameter | Range | Function |
| :--- | :--- | :--- |
| **Max Torque** | 20 – 85 Nm | Maximum motor shaft torque ceiling for the mode (bounded by OEM min/max torque limits). |
| **Assist Character** | 0 – 9 (raw index) | Scales motor torque contribution relative to rider pedal effort. |
| **Start Assist** | 0 – 4 (raw index) | Controls how quickly assistance ramps up when pedaling begins. |
| **Profile Display** | 0 or 1 | Display label style (`0` = ECO/NORMAL/HIGH, `1` = ECO/TRAIL/BOOST). |
| **Max Power Ceiling** | Region-bounded (W) | Electrical power ceiling enforced per market region (OEM-protected). |

See [Settings](settings.md) for the authoritative field names, units, and per-model constraints.

### 4.2. Speed Limiter Behavior

Speed limiting is governed by the motor's configured market region (`destination`), speed-limit setting (`speed-limit`), and wheel circumference (`tire-circumference`):
- The drive unit calculates road speed from rear wheel circumference (in millimeters) and drivetrain speed/cadence inputs.
- Market regions constrain the valid speed-limit range (for example, 15–25 km/h for Europe, 19–32 km/h for United States; see [Market regions](settings.md#market-regions)).
- As road speed approaches the active speed ceiling, assistance tapers smoothly before clamping to zero at or above the ceiling.
- On startup, the saved speed-limit setting is clamped against the firmware's configured ceiling.

---

## 5. Non-Volatile Storage Model

Configuration records are stored in a circular, wear-leveled flash journal rather than at fixed flash offsets:
- Storage rotates across **three circular 6 KiB banks** with an active page index tracking write progression.
- Each stored record carries metadata and integrity checks so interrupted or corrupted entries can be detected.
- **Compaction History Retention**: During bank rotation and compaction:
  - Record `0x05` retains up to **7 historical snapshots**.
  - Record `0x06` retains up to **3 historical snapshots**.
  - Record `0x0A` retains up to **7 historical snapshots**.
  - Remaining record types retain only their current active value.
- If a journal entry is interrupted mid-write, the storage layer discards the incomplete entry and falls back to the previous intact record.

---

## 6. Packet Admission & Legacy Authentication

### 6.1. Dual-Lane Ingress Fragment Admission

Incoming multi-byte bus packets are split into 3-byte transport fragments and admitted into two bounded ingress capacity lanes:
- **Primary Lane**: Capacity of **15 fragments**.
- **Secondary Lane**: Capacity of **5 fragments**.

Fragment count is determined by payload length:
- 1–3 bytes: 1 fragment
- 4–6 bytes: 2 fragments
- 7–9 bytes: 3 fragments

**Admission Invariant**: Capacity for all fragments of a packet is checked before accepting the first fragment (`count + fragments <= capacity`). If insufficient space remains, the entire packet is rejected rather than admitting a partial sequence.

### 6.2. Legacy Authentication Challenge Construction

Protected OEM writes on the DU-EP800 use Shimano's legacy challenge-response exchange (`16/D8` challenge request → `16/DA` 16-byte nonce → `16/E0` encrypted proof → `16/E2` receipt):
- Challenge nonces (16 bytes) are derived deterministically from the component's six identity bytes and a wrapping 16-bit sequence counter.
- Even sequence values apply an 8-bit shift while odd sequence values apply a 0-bit shift across eight 16-bit composite words combining identity bytes, bitwise inversions, and incrementing counter terms.
- The client derives its AES key material from the component's six-byte DCAS serial number and returns the encrypted challenge response to unlock protected writes for the current session.
