/**
 * sessionController.ts - Deterministic Finite State Machine & Session Controller.
 *
 * Unifies transport selection, automatic probing, schema binding, full register
 * reading, inline staging, single-session batch commits (with automatic pre-write
 * backups), and synchronized dual-MCU firmware operations.
 */

import type {
  InstrumentState,
  TransportType,
  SettingsModel,
  ComponentUnit,
  SimulatorOptions,
  DeviceIdentity,
  SettingEntry,
  ModernTorqueBounds,
  JournalSnapshot,
  InspectedFirmwareFile,
  OperationFailure,
  OperationKind,
} from "../types.ts";
import {
  enrichSchema,
  destinationForSpeed,
  destinationSpeedRange,
  parseModernTorqueBounds,
  resolveModernTorqueMode,
  settingAcceptsValue,
} from "../domain/schema.ts";
import { formatValue, formatSetting, isRegulatedSetting, listText, settingLabel, unwritableValues } from "../domain/settingFormat.ts";
import { isFlashCritical, isLinkLost } from "../domain/errors.ts";
import {
  CATALOG_NAME,
  detectDeviceIdentity,
  e8000AllowsNormalBleRegulationWrites,
  isMotorStock,
  isModernModel,
  parseFirmwareVersion,
} from "../domain/motorIdentity.ts";
import {
  classifyFirmwareRole,
  evaluateCompanionPair,
  buildSynchronizedFlashPlan,
  formatVersion,
  shellQuote,
} from "../domain/firmwarePackage.ts";
import {
  requestScreenWakeLock,
  releaseScreenWakeLock,
} from "./platform.ts";

export interface TerminalHost {
  run: (line: string) => Promise<{ code: number; error?: string | null; uncertainOutcome?: boolean }>;
  files: {
    list: () => Array<{ path: string; size?: number }>;
    bytes: (path: string) => Uint8Array;
    import: (path: string, bytes: Uint8Array) => Promise<void>;
    initialize: () => Promise<void>;
  };
  status: () => {
    ready: boolean;
    busy: boolean;
    usbSelected: boolean;
    transport: string | null;
  };
  /** Registers how the host asks the operator for the Bluetooth passkey. */
  setPasskeyPrompt: (prompt: (signal: AbortSignal) => Promise<string | null>) => void;
  /** Registers how the host reports an unplug of the selected USB or serial adapter. */
  setAdapterDisconnectHandler?: (handler: (error: string) => void) => void;
  /** Live 17/1C modern torque bounds query over the retained BLE session. */
  queryTorqueBounds?: (modelSlug: string, slot?: number) => Promise<{ ok: boolean; data?: any; error?: string } | null>;
  /** Pure-Rust domain query helper exported by WASM. */
  queryDomain?: (request: Record<string, unknown>) => Promise<{ ok: boolean; data?: any; error?: string } | null>;
  simulator?: any;
  configureSimulator?: (opts: any) => void;
}

/** The same physical component: serial, schema, slot and stock identity all match. */
function sameComponent(a: DeviceIdentity | null, b: DeviceIdentity | null): boolean {
  return !!a && !!b && a.serial === b.serial && a.modelSlug === b.modelSlug && a.slot === b.slot
    && a.modelSeries === b.modelSeries && a.modelUnit === b.modelUnit;
}

function sameBytes(a: Uint8Array, b: Uint8Array): boolean {
  return a.length === b.length && a.every((byte, i) => byte === b[i]);
}

export class SessionController {
  private state: InstrumentState;
  private listeners: Set<(state: InstrumentState) => void> = new Set();
  private terminal: TerminalHost | null = null;
  private logCounter = 0;
  private toastCounter = 0;
  private activeCapture: { stdout: string; stderr: string; echo: string } | null = null;
  private execQueue: Promise<any> = Promise.resolve();
  private pendingPasskey: ((value: string | null) => void) | null = null;
  private pendingBluetoothSystem: ((value: "steps" | "di2" | null) => void) | null = null;
  private syncInProgress: Promise<DeviceIdentity | null> | null = null;
  private speedDestinationBeforeAuto: { staged: number | string | undefined } | null = null;
  private assistPresetAutoStaged: { prevBoost: number | string | undefined; prevTrail: number | string | undefined } | null = null;
  /** An unplug of the selected adapter during an operation, and the failure shown when it came. */
  private adapterLoss: { error: string; failure: OperationFailure | null } | null = null;
  /** True while disconnect() runs; agent reviews are refused until it settles. */
  private disconnecting = false;
  /** The chip the latest flash progress line belongs to. */
  private flashStep: { echo: string; done: number; chip: string } | null = null;
  /**
   * The component a reconnect reopens and its staged edits. A failed attempt
   * keeps them for the next connect, which restores them only when the same
   * component answers.
   */
  private held: { identity: DeviceIdentity; staged: Array<[string, number | string]>; afterFailure?: boolean } | null = null;

  constructor() {
    this.state = {
      phase: "disconnected",
      bluetoothDisconnectNotice: false,
      statusMessage: "Select a physical adapter or start the simulator.",
      failure: null,
      linkLost: false,
      toast: null,
      transport: null,
      simulatorOptions: {
        model: "ep800-crg",
        initialPreset: "eu_default",
        fault: "none",
      },
      bluetoothBike: "auto",
      bluetoothSystem: null,
      bluetoothSystemSource: null,
      bluetoothMasterSeries: null,
      bluetoothGatewayName: null,
      bluetoothSystemPrompt: null,
      identity: null,
      units: [],
      schema: [],
      liveValues: {},
      torqueBounds: null,
      unavailableValues: {},
      stagedValues: {},
      firmware: {
        dcasFile: null,
        rxFile: null,
        companionValid: false,
        companionMessage: "Select a matched DCAS (-D) and RX (-M) firmware pair to begin.",
        dryRunPassed: false,
        dryRunSerial: null,
        lastFlashReceipt: null,
        operation: null,
        lastCheck: null,
      },
      snapshots: [],
      logs: [],
      mcpApproval: null,
      passkeyPromptOpen: false,
    };
  }

  public getState(): InstrumentState {
    return this.state;
  }
  public setBluetoothBike(bike: "auto" | "steps" | "di2"): void {
    if (!["disconnected", "error"].includes(this.state.phase)) {
      throw new Error("Disconnect before choosing a different bike type.");
    }
    this.update({ bluetoothBike: bike });
  }

  public subscribe(listener: (state: InstrumentState) => void): () => void {
    this.listeners.add(listener);
    listener(this.state);
    return () => this.listeners.delete(listener);
  }

  private update(patch: Partial<InstrumentState>): void {
    this.state = { ...this.state, ...patch };
    if (patch.phase === "flashing" || patch.phase === "committing") {
      requestScreenWakeLock().catch(() => {});
    } else if (patch.phase === "ready" || patch.phase === "error" || patch.phase === "disconnected") {
      releaseScreenWakeLock();
    }
    for (const listener of this.listeners) {
      listener(this.state);
    }
    // After the operation's current step, which may still change the state.
    if (this.adapterLoss) queueMicrotask(() => this.showAdapterLoss());
  }

  /**
   * Record a failure with enough context for the UI to explain the bike's
   * state. `status` builds the status line from the error text.
   */
  private fail(
    kind: OperationKind,
    err: unknown,
    patch: Partial<InstrumentState> & { status?: (error: string) => string; settings?: string[]; uncertainOutcome?: boolean } = {},
  ): void {
    const error = err instanceof Error ? err.message : String(err);
    const { status, settings, uncertainOutcome, ...rest } = patch;
    const isUncertain = uncertainOutcome ?? Boolean((err as { uncertainOutcome?: unknown } | null)?.uncertainOutcome);
    const failure: OperationFailure = {
      kind,
      error,
      ...(settings ? { settings } : {}),
      ...(isUncertain ? { uncertainOutcome: true } : {}),
    };
    this.update({
      failure,
      // Sticky: an unrelated rejection (e.g. staging while offline) must not
      // mark a dead link healthy. Connecting or a successful read clears it.
      linkLost: this.state.linkLost || isLinkLost(error, kind, this.state.transport),
      statusMessage: status ? status(error) : error,
      ...rest,
    });
  }

  /** Record why an operation was refused before it started, so the banner explains it. */
  private refuse(kind: OperationKind, message: string): never {
    this.fail(kind, message);
    throw new Error(message);
  }

  private startOperation(patch: Partial<InstrumentState>): void {
    this.update({ failure: null, toast: null, ...patch });
  }

  private notify(message: string, action?: "backup"): void {
    this.update({ toast: { id: ++this.toastCounter, message, ...(action ? { action } : {}) } });
  }

  public dismissToast(): void {
    if (this.state.toast) this.update({ toast: null });
  }

  public dismissError(): void {
    this.update({ failure: null });
  }

  public attachTerminal(term: TerminalHost): void {
    this.terminal = term;
    term.setPasskeyPrompt((signal) => this.requestPasskey(signal));
    term.setAdapterDisconnectHandler?.((error) => this.adapterDisconnected(error));
    if (typeof window !== "undefined") {
      const prevPrint = (window as any).estepsTerminalPrint;
      (window as any).estepsTerminalPrint = (text: string, stream: "stdout" | "stderr" | "notice" = "stdout") => {
        if (prevPrint) prevPrint(text, stream);
        if (this.activeCapture && stream !== "notice") {
          this.activeCapture[stream] += text;
          // exec() already logged this command; the host echoes it to stdout.
          if (stream === "stdout" && text.trim() === this.activeCapture.echo) return;
        }
        this.appendLog(stream, text);
      };
    }
    this.refreshSnapshots();
  }

  /**
   * The selected USB or serial adapter was unplugged: mark the link lost as
   * soon as no operation runs, not at the next operation. Staged edits are
   * kept for the reconnect.
   */
  public adapterDisconnected(error: string): void {
    const { transport, failure } = this.state;
    if (transport !== "usb" && transport !== "serial") return;
    this.adapterLoss = { error, failure };
    this.showAdapterLoss();
  }

  /**
   * Show a recorded unplug once the session is idle. An operation that failed
   * meanwhile keeps its own failure, which says what reached the bike, and an
   * interrupted flash keeps its recovery steps: a reconnect cannot find a
   * motor in its bootloader.
   */
  private showAdapterLoss(): void {
    const loss = this.adapterLoss;
    if (!loss || this.activeCapture || this.syncInProgress || this.disconnecting || this.state.phase !== "ready") return;
    this.adapterLoss = null;
    const { failure, linkLost, transport } = this.state;
    if (linkLost || (failure && isFlashCritical(failure.error, failure.kind, transport))) return;
    if (failure && failure !== loss.failure) this.update({ linkLost: true });
    else this.fail("adapter", loss.error);
  }

  /** Ask the operator for the Bluetooth passkey; resolves null when cancelled or aborted. */
  public requestPasskey(signal: AbortSignal): Promise<string | null> {
    if (this.pendingPasskey) return Promise.reject(new Error("A passkey prompt is already open"));
    return new Promise((resolve) => {
      const settle = (value: string | null) => {
        signal.removeEventListener("abort", onAbort);
        this.pendingPasskey = null;
        this.update({ passkeyPromptOpen: false });
        resolve(value);
      };
      const onAbort = () => settle(null);
      if (signal.aborted) return resolve(null);
      signal.addEventListener("abort", onAbort, { once: true });
      this.pendingPasskey = settle;
      this.update({ passkeyPromptOpen: true });
    });
  }

  /** Answer the open passkey prompt; null cancels it. */
  public answerPasskey(value: string | null): void {
    this.pendingPasskey?.(value);
  }

  public answerBluetoothSystem(system: "steps" | "di2" | null): void {
    this.pendingBluetoothSystem?.(system);
  }

  private async detectBluetoothSystem(): Promise<void> {
    if (this.state.bluetoothBike !== "auto") {
      this.update({ bluetoothSystem: this.state.bluetoothBike, bluetoothSystemSource: "manual" });
      return;
    }
    this.update({ statusMessage: "Detecting the bike system before entering connection mode…" });
    const result = await this.exec("ble detect-system");
    if (result.code !== 0) throw new Error(`${result.stderr || "Bike-system detection failed."}\nDetection did not start a service session. For an unsupported gateway, choose a manual override in Bluetooth options before reconnecting.`);
    const detected = this.extractLastJsonObject(result.stdout);
    if (!["steps", "shifting-only", "unknown"].includes(detected?.system)
        || detected.service_started !== false
        || !(Number.isInteger(detected.master_series) && detected.master_series >= 0 && detected.master_series <= 255)) {
      throw new Error("Bike-system detection returned an invalid result; no service mode was started.");
    }
    this.update({ bluetoothMasterSeries: detected.master_series });
    if (detected.system !== "unknown") {
      this.update({ bluetoothSystem: detected.system === "steps" ? "steps" : "di2", bluetoothSystemSource: "detected" });
      return;
    }
    const system = await new Promise<"steps" | "di2" | null>((resolve) => {
      this.pendingBluetoothSystem = (value) => {
        this.pendingBluetoothSystem = null;
        this.update({ bluetoothSystemPrompt: null });
        resolve(value);
      };
      this.update({ bluetoothSystemPrompt: "The gateway did not identify a supported bike system. Choose the system before starting a service session. Bluetooth will stay connected." });
    });
    if (!system) {
      throw new Error("Connection cancelled before entering service mode.");
    }
    this.update({ bluetoothSystem: system, bluetoothSystemSource: "manual" });
  }

  public appendLog(stream: "stdout" | "stderr" | "notice" | "cmd", text: string): void {
    const trimmed = text.replace(/\n$/, "");
    if (!trimmed) return;
    const entry = {
      id: ++this.logCounter,
      timestamp: new Date().toISOString().slice(11, 19),
      stream,
      text: trimmed,
    };
    const nextLogs = [...this.state.logs.slice(-299), entry];
    // Progress notices update the connection status; standing disclaimers do not.
    const isProgress = stream === "notice" && !/^Experimental /.test(trimmed);
    // A flash reports progress on stderr; without it a minutes-long write looks hung.
    const flashed = stream === "stderr" && this.state.phase === "flashing"
      ? [...trimmed.matchAll(/^Programming (\d+)\/(\d+) bytes \((\d+)%\)$/gm)].at(-1)
      : undefined;
    let chip = "";
    if (flashed) {
      const echo = this.activeCapture?.echo ?? "";
      const done = Number(flashed[1]);
      const step = this.flashStep?.echo === echo ? this.flashStep : null;
      // ble-pair and wired-pair write DCAS, then RX, whose byte count starts again.
      chip = / firmware flash rx /.test(echo) || step?.chip === "RX" || (!!step && done < step.done) ? "RX" : "DCAS";
      this.flashStep = { echo, done, chip };
    }
    this.update({
      logs: nextLogs,
      ...(isProgress && ["connecting", "probing"].includes(this.state.phase)
        ? { statusMessage: trimmed }
        : flashed
          ? { statusMessage: `Writing ${chip} firmware: ${flashed[3]}% (${flashed[1]} of ${flashed[2]} bytes)` }
          : {}),
    });
  }

  private async exec(
    commandLine: string,
  ): Promise<{ code: number; stdout: string; stderr: string; uncertainOutcome?: boolean }> {
    if (!this.terminal) {
      throw new Error("WASM host is not initialized.");
    }
    const runTask = async () => {
      const echo = `cranklink> ${commandLine}`;
      this.appendLog("cmd", echo);
      const capture = { stdout: "", stderr: "", echo };
      this.activeCapture = capture;
      try {
        const res = await this.terminal!.run(commandLine);
        // Strip echoed prompt line from stdout
        const cleanStdout = capture.stdout
          .replace(/^(cranklink|esteps)> [^\n]*\n/, "")
          .trim();
        return {
          code: res.code,
          stdout: cleanStdout,
          stderr: capture.stderr.trim() || res.error || "",
          ...(res.uncertainOutcome ? { uncertainOutcome: true } : {}),
        };
      } finally {
        this.activeCapture = null;
      }
    };

    const nextPromise = this.execQueue.then(runTask, runTask);
    this.execQueue = nextPromise.catch(() => {});
    return nextPromise;
  }

  /**
   * Consolidated Zero-Click Handshake:
   * 1. Opens physical link or simulator
   * 2. Runs `probe` and parses actual JSON identity
   * 3. Loads the verified model schema (`ep800-crg`, `ep600`, or `ep801`)
   * 4. Runs `settings read` (with automatic unit auth on modern BLE/Sim models)
   *    and populates all live parameter values
   */
  public async connectAndSync(
    transport: TransportType,
    simOpts?: Partial<SimulatorOptions>,
  ): Promise<DeviceIdentity | null> {
    if (this.disconnecting) throw new Error("Wait for disconnect to finish before connecting.");
    const task = this.doConnectAndSync(transport, simOpts).then((next) => this.resumeHeld(next));
    this.syncInProgress = task;
    try {
      return await task;
    } finally {
      if (this.syncInProgress === task) {
        this.syncInProgress = null;
      }
      this.showAdapterLoss();
    }
  }

  private async doConnectAndSync(
    transport: TransportType,
    simOpts?: Partial<SimulatorOptions>,
  ): Promise<DeviceIdentity | null> {
    let bluetoothOpened = false;
    const mergedSim: SimulatorOptions = {
      ...this.state.simulatorOptions,
      ...simOpts,
    };

    this.state.mcpApproval?.resolve(false);
    // An unplug of the previous port says nothing about this connection.
    this.adapterLoss = null;
    this.startOperation({
      phase: "connecting",
      bluetoothDisconnectNotice: false,
      bluetoothSystem: null,
      bluetoothSystemSource: null,
      bluetoothMasterSeries: null,
      bluetoothGatewayName: null,
      bluetoothSystemPrompt: null,
      transport,
      linkLost: false,
      simulatorOptions: mergedSim,
      statusMessage:
        transport === "sim"
          ? `Starting simulated ${mergedSim.model.toUpperCase()}…`
          : transport === "ble"
            ? "Choose your bike in the browser’s Bluetooth list…"
            : `Opening ${transport.toUpperCase()} adapter…`,
    });

    try {
      if (transport === "sim") {
        this.terminal?.configureSimulator?.(mergedSim);
        const conn = await this.exec(`connect sim ${mergedSim.model}`);
        if (conn.code !== 0) {
          throw new Error(conn.stderr || `Simulator connect failed (${conn.code})`);
        }
        if (mergedSim.fault && this.terminal?.simulator?.setFault) {
          this.terminal.simulator.setFault(mergedSim.fault);
        }
      } else {
        const conn = await this.exec(`connect ${transport}`);
        if (conn.code !== 0) {
          throw new Error(conn.stderr || `Connection failed (${conn.code})`);
        }
        bluetoothOpened = transport === "ble";
        if (bluetoothOpened) {
          const connInfo = this.extractFirstJsonObject(conn.stdout);
          const gatewayName = typeof connInfo?.name === "string" && connInfo.name.trim()
            ? connInfo.name.trim()
            : null;
          this.update({ bluetoothGatewayName: gatewayName });
        }
      }

      if (transport === "ble") await this.detectBluetoothSystem();
      this.update({
        phase: "probing",
        statusMessage: "Discovering connected components…",
      });
      const units = await this.readInventory();
      const preferred = units.find((unit) => isMotorStock(unit.model_series, unit.model_unit))
        ?? units.find((unit) => (unit.model || unit.model_candidates.length) && ![unit.model, ...unit.model_candidates].some((name) => name?.startsWith("DU-")));
      if (!preferred) {
        this.update({ phase: "ready", statusMessage: "Connected. Select a catalogued component from the inventory." });
        return null;
      }
      // An unsupported target does not discard a successful connection or its
      // inventory: the operator can choose another component.
      return await this.doSelectComponent(preferred).catch(() => null);
    } catch (err: any) {
      if (bluetoothOpened) {
        try {
          const closed = await this.exec("disconnect");
          if (closed.code !== 0) throw new Error(closed.stderr || "Bluetooth cleanup was not confirmed.");
        } catch (cleanup: any) {
          err = new Error(`${err?.message || err}\nCleanup also failed: ${cleanup?.message || cleanup}`);
        }
      }
      this.fail("connect", err, { phase: "error", status: (error) => `Handshake failed: ${error}` });
      // A cancelled chooser or a failed connection loses nothing: the next
      // connect to the same component restores the held edits.
      const held = this.held;
      if (held && held.staged.length > 0) {
        held.afterFailure = true;
        const { model, serial } = held.identity;
        this.update({ failure: { ...this.state.failure!, stagedHeld: { model, serial } } });
      } else {
        this.held = null;
      }
      throw err;
    }
  }

  /**
   * Reopen the session after the link closed, keeping staged edits when the
   * same component answers, now or at a later connect.
   */
  public async reconnect(): Promise<void> {
    const { transport, identity, stagedValues, simulatorOptions } = this.state;
    if (!transport) throw new Error("No previous connection to reopen.");
    // disconnect() clears the staged edits. Without an identity, an earlier
    // failed attempt already holds them.
    if (identity) this.held = { identity, staged: Object.entries(stagedValues) };
    await this.disconnect().catch(() => {});
    await this.connectAndSync(transport, transport === "sim" ? simulatorOptions : undefined);
  }

  /** After a connect, select the held component and restore its edits, all or nothing. */
  private async resumeHeld(next: DeviceIdentity | null): Promise<DeviceIdentity | null> {
    const held = this.held;
    this.held = null;
    if (!held) return next;
    const { identity, staged, afterFailure } = held;
    // A failed read of the previous component is the cause worth showing; say the edits went with it.
    const discarded = () => {
      const failure = this.state.failure;
      if (failure && staged.length > 0) this.update({ failure: { ...failure, stagedDiscarded: true } });
    };
    const samePrevious = (candidate: DeviceIdentity | null) => !!candidate
      && candidate.serial === identity.serial && candidate.modelSlug === identity.modelSlug
      && candidate.modelSeries === identity.modelSeries && candidate.modelUnit === identity.modelUnit;
    if (!samePrevious(next)) {
      const chosen = next;
      const candidates = this.state.units.filter((unit) => unit.model_series === identity.modelSeries && unit.model_unit === identity.modelUnit
        && (identity.isMotor || unit.model === identity.model || unit.model_candidates.includes(identity.model)))
        .sort((a, b) => Number(b.slot === identity.slot) - Number(a.slot === identity.slot));
      for (const previous of candidates) {
        if (previous.slot === next?.slot) continue;
        // One unreadable candidate must not end the search for the previous serial.
        try {
          next = await this.selectComponent(previous.slot);
        } catch {
          continue;
        }
        if (samePrevious(next)) break;
      }
      // A connect after a failed attempt may reach another bike. Without the
      // previous component, the one this connect chose stays selected.
      if (afterFailure && chosen && next !== chosen && !samePrevious(next)) {
        try {
          next = await this.selectComponent(chosen.slot);
        } catch {
          // Its read failure is shown with the discarded edits.
        }
      }
    }
    if (staged.length === 0) return next;
    if (!samePrevious(next)) {
      if (this.state.failure) discarded();
      else this.fail("stage", `${identity.model} (serial ${identity.serial}) did not answer this connection, so your unsaved changes were discarded.`);
      return next;
    }
    // All or nothing: half of a related pair, such as swapped buttons, is worse than neither.
    const dropped: string[] = [];
    for (const [name, value] of staged) {
      try {
        this.stageParameter(name, value);
      } catch {
        dropped.push(settingLabel(this.state.schema, name));
      }
    }
    if (dropped.length > 0) {
      // Before fail(): discarding clears a "stage" failure.
      this.discardAllStaged();
      this.fail("stage", `Your unsaved changes were discarded after reconnecting: ${dropped.join(", ")} could not be staged again.`);
    }
    return next;
  }


  private async readInventory(): Promise<ComponentUnit[]> {
    const result = await this.exec(`${this.bluetoothSessionFlags()}units`);
    if (result.code !== 0) throw new Error(result.stderr || "Component discovery failed.");
    const parsed = this.extractLastJsonObject(result.stdout);
    if (!Array.isArray(parsed?.units)) throw new Error("Component discovery returned no valid inventory.");
    const slots = new Set<number>();
    const units: ComponentUnit[] = parsed.units.map((unit: any) => {
      const validName = (name: unknown) => typeof name === "string" && CATALOG_NAME.test(name);
      if (!Number.isInteger(unit.slot) || unit.slot < 0 || unit.slot > 31 || slots.has(unit.slot)
          || !Number.isInteger(unit.model_series) || unit.model_series < 0 || unit.model_series > 255
          || !Number.isInteger(unit.model_unit) || unit.model_unit < 0 || unit.model_unit > 255
          || (unit.model !== null && !validName(unit.model))
          || !Array.isArray(unit.model_candidates) || !unit.model_candidates.every(validName)) {
        throw new Error("Component discovery returned an invalid identity.");
      }
      slots.add(unit.slot);
      return unit as ComponentUnit;
    });
    if (this.state.transport === "ble" && this.state.bluetoothSystemSource === "detected") {
      const series = this.state.bluetoothMasterSeries;
      if (this.state.bluetoothSystem === "steps" && !units.some((unit) => unit.model_series === series && unit.model_unit === 0)) {
        throw new Error("Component inventory disagrees with the detected STEPS master. Disconnect before reconnecting.");
      }
      if (this.state.bluetoothSystem === "di2" && units.some((unit) => isMotorStock(unit.model_series, unit.model_unit))) {
        throw new Error("A drive unit appeared in a system detected as shifting only. Disconnect before reconnecting.");
      }
    }
    this.update({ units });
    return units;
  }

  public async refreshUnits(): Promise<ComponentUnit[]> {
    this.requireIdleTargetChange();
    this.startOperation({ phase: "probing", statusMessage: "Refreshing component inventory…" });
    try {
      const units = await this.readInventory();
      this.update({ phase: "ready", statusMessage: `Found ${units.length} connected components.` });
      return units;
    } catch (error) {
      this.fail("read", error, { phase: "ready" });
      throw error;
    }
  }

  private requireIdleTargetChange(): void {
    if (!this.state.transport || this.state.phase !== "ready") throw new Error("Wait for the current operation before selecting a component.");
    if (Object.keys(this.state.stagedValues).length) throw new Error("Save or discard staged changes before selecting a component.");
    if (this.state.linkLost) throw new Error("Reconnect before selecting a component.");
    if (this.state.mcpApproval) throw new Error("Finish the pending change review before selecting a component.");
  }

  public async selectComponent(slot: number): Promise<DeviceIdentity> {
    this.requireIdleTargetChange();
    const unit = this.state.units.find((entry) => entry.slot === slot);
    if (!unit || (!unit.model && !unit.model_candidates.length)) throw new Error("Select a catalogued component from the current inventory.");
    const task = this.doSelectComponent(unit);
    // A connect that restores held edits selects through here and still runs.
    const outer = this.syncInProgress;
    this.syncInProgress = task;
    try { return await task; }
    finally {
      if (this.syncInProgress === task) this.syncInProgress = outer;
      this.showAdapterLoss();
    }
  }

  private async doSelectComponent(unit: ComponentUnit): Promise<DeviceIdentity> {
    const transport = this.state.transport!;
    this.startOperation({ phase: "reading", statusMessage: `Reading ${unit.model || `component at slot ${unit.slot}`}…` });
    try {
      const target = `--slot ${unit.slot} ${unit.model ? `--component ${shellQuote(unit.model)} ` : ""}`;
      // As in buildSessionFlags: only Bluetooth reads of a modern motor authenticate;
      // wired reads never needed it, and a failed handshake would hide the motor.
      const unitAuth = (transport === "ble" || transport === "sim")
        && isMotorStock(unit.model_series, unit.model_unit) && [0x30, 0x35, 0x37].includes(unit.model_series);
      const result = await this.exec(`${this.bluetoothSessionFlags()}${target}${unitAuth ? "--ble-unit-auth " : ""}settings read`);
      if (result.code !== 0) throw new Error(result.stderr || "Component settings read failed.");
      const snapshot = this.extractLastJsonObject(result.stdout);
      const identity = this.parseIdentity(snapshot?.identity);
      if (identity.slot !== unit.slot || identity.modelSeries !== unit.model_series || identity.modelUnit !== unit.model_unit
          || (unit.model && identity.model !== unit.model)
          || (!identity.isMotor && !unit.model && unit.model_candidates.length && !unit.model_candidates.includes(identity.model))) {
        throw new Error("The component identity changed. Refresh the inventory before selecting it.");
      }
      const schema = await this.loadSchema(identity.modelSlug, identity.isMotor);
      // Validate before replacing the old target's identity and values.
      if (!snapshot?.values || typeof snapshot.values !== "object" || Array.isArray(snapshot.values)) throw new Error("Component response lacks a valid settings snapshot.");
      this.speedDestinationBeforeAuto = null;
      this.assistPresetAutoStaged = null;
      const keepDryRun = identity.isMotor
        && this.state.firmware.dryRunPassed
        && this.state.firmware.dryRunSerial === identity.serial
        && this.state.firmware.lastCheck?.passed === true
        && this.state.firmware.lastCheck.installed.dcas === identity.dcasVersion
        && this.state.firmware.lastCheck.installed.rx === identity.rxVersion;
      this.update({
        identity,
        schema,
        stagedValues: {},
        torqueBounds: null,
        firmware: keepDryRun
          ? { ...this.state.firmware, lastFlashReceipt: null }
          : { ...this.state.firmware, dryRunPassed: false, dryRunSerial: null, lastFlashReceipt: null, lastCheck: null },
      });
      this.applyParameterSnapshot(snapshot, identity);
      await this.refreshTorqueBounds(transport, identity);
      this.refreshSnapshots();
      return identity;
    } catch (error) {
      this.fail("connect", error, { phase: "ready" });
      throw error;
    }
  }

  private parseIdentity(parsed: any): DeviceIdentity {
    if (!parsed || !Number.isInteger(parsed.slot) || parsed.slot < 0 || parsed.slot > 31
        || !/^[0-9a-f]{12}$/i.test(String(parsed.serial || ""))) {
      throw new Error("Component response lacks a verified serial identity.");
    }
    return {
      slot: parsed.slot,
      ...detectDeviceIdentity(parsed),
      serial: String(parsed.serial).toUpperCase(),
      dcasVersion: String(parsed.dcas_version || "—"),
      rxVersion: String(parsed.rx_version || "—"),
      modelSeries: parsed.model_series,
    };
  }

  private async loadSchema(modelSlug: SettingsModel, isMotor: boolean) {
    if (isMotor) {
      try {
        const res = await fetch(`./schemas/${modelSlug}.json`);
        if (res.ok) {
          const rawSpecs = await res.json();
          return enrichSchema(rawSpecs, modelSlug);
        }
      } catch {
        // Offline schema queries use the same Rust model gate as live reads.
      }
    }
    const schemaRes = await this.exec(`settings schema --model ${shellQuote(modelSlug)}`);
    if (schemaRes.code === 0) {
      const arr = JSON.parse(schemaRes.stdout);
      return enrichSchema(arr, modelSlug);
    }
    throw new Error(schemaRes.stderr || `Could not load the ${modelSlug} settings schema.`);
  }

  public async readAllParameters(
    transportOverride?: TransportType | null,
    identityOverride?: DeviceIdentity | null,
  ): Promise<Record<string, SettingEntry>> {
    const transport = transportOverride ?? this.state.transport;
    const identity = identityOverride ?? this.state.identity;
    if (!transport || !identity) {
      throw new Error("Connect to a component before reading parameters.");
    }

    const wasReady = this.state.phase === "ready";
    if (wasReady) {
      this.startOperation({
        phase: "reading",
        statusMessage: "Reading settings from the component…",
      });
    }

    let superseded = false;
    try {
      const prefixFlags = this.buildSessionFlags(transport, identity, false);
      const readRes = await this.exec(`${prefixFlags}settings read`);
      // Another component was selected while this read was queued: its values
      // must not replace the new target's, and its state belongs to that operation.
      if (!sameComponent(this.state.identity, identity)) {
        superseded = true;
        throw new Error("The selected component changed during the read; its values were discarded.");
      }
      if (readRes.code !== 0) {
        throw new Error(readRes.stderr || `Settings read failed (${readRes.code})`);
      }

      const snapshot = this.extractLastJsonObject(readRes.stdout);
      const values = this.applyParameterSnapshot(snapshot, identity);
      await this.refreshTorqueBounds(transport, identity);
      this.update({ linkLost: false });
      return values;
    } catch (err: any) {
      if (!superseded) {
        this.fail("read", err, { phase: wasReady ? "ready" : "error", status: (error) => `Read error: ${error}` });
      }
      throw err;
    }
  }

  private applyParameterSnapshot(snapshot: any, identity: DeviceIdentity): Record<string, SettingEntry> {
    if (!snapshot?.values || typeof snapshot.values !== "object" || Array.isArray(snapshot.values)) {
      throw new Error("Component response lacks a valid settings snapshot.");
    }
    const actual = this.parseIdentity(snapshot.identity);
    if (actual.serial !== identity.serial || actual.modelSlug !== identity.modelSlug || actual.slot !== identity.slot
        || actual.modelSeries !== identity.modelSeries || actual.modelUnit !== identity.modelUnit) {
      throw new Error("Settings snapshot belongs to a different component.");
    }
    const liveValues: Record<string, SettingEntry> = {};
    const unavailableValues: Record<string, string> = {};
    for (const [key, entry] of Object.entries<any>(snapshot.values)) {
      liveValues[key] = { value: entry?.value ?? null, raw: entry?.raw ?? "" };
    }
    for (const [key, reason] of Object.entries<any>(snapshot.unavailable || {})) {
      unavailableValues[key] = String(reason);
    }
    const torqueBounds = identity.isMotor && isModernModel(identity.modelSlug)
      ? parseModernTorqueBounds(snapshot.constraints)
      : null;
    this.update({
      liveValues,
      torqueBounds,
      unavailableValues,
      ...(this.state.phase === "reading" ? {
        phase: "ready" as const,
        statusMessage: `Synced with ${identity.model} (${Object.keys(liveValues).length} parameters read).`,
      } : {}),
    });
    return liveValues;
  }

  /**
   * Query live 17/1C torque bounds via WASM when `settings read` did not already embed `constraints`.
   * Gracefully skips when running against mocks or older WASM packages without `query_torque_bounds`.
   */
  private async refreshTorqueBounds(transport: TransportType, identity: DeviceIdentity): Promise<void> {
    if (!identity.isMotor || !isModernModel(identity.modelSlug)) return;
    if (this.state.torqueBounds !== null) return;
    if ((transport !== "ble" && transport !== "sim") || !this.terminal?.queryTorqueBounds) return;
    try {
      const response = await this.terminal.queryTorqueBounds(identity.modelSlug, identity.slot);
      if (!sameComponent(this.state.identity, identity)) return;
      if (response?.ok && response.data) {
        const parsed = parseModernTorqueBounds(response.data);
        if (parsed) this.update({ torqueBounds: parsed });
      }
    } catch {
      // Leave torqueBounds null so the UI disables modern torque editing safely instead of assuming 20–85 Nm.
    }
  }

  private buildSessionFlags(
    transport: TransportType,
    identity: DeviceIdentity,
    requiresUnitAuth: boolean = false,
  ): string {
    const cleanSerial = identity.serial.replace(/[-:\s]/g, "");
    const component = identity.isMotor ? "" : `--component ${shellQuote(identity.model)} `;
    const normalRouting = transport === "ble" && this.bluetoothSessionFlags() === "--ble-master=normal ";
    const target = `${normalRouting ? "--ble-master=normal " : ""}--slot ${identity.slot} ${component}--expect-serial ${cleanSerial} `;
    if (identity.isMotor && isModernModel(identity.modelSlug) && (transport === "ble" || transport === "sim" || requiresUnitAuth)) {
      return `${target}--ble-unit-auth `;
    }
    return target;
  }

  private isNormalRoutingGateway(): boolean {
    if (this.state.bluetoothMasterSeries !== null && [0x12, 0x21, 0x22].includes(this.state.bluetoothMasterSeries)) {
      return true;
    }
    const gatewayName = this.state.bluetoothGatewayName?.trim().toUpperCase();
    if (!gatewayName) return false;
    for (const prefix of ["SC-E8000", "SC-E7000", "EW-EN100"]) {
      if (gatewayName === prefix) return true;
      if (gatewayName.startsWith(prefix)) {
        const next = gatewayName[prefix.length];
        if (next === "-" || next === " " || next === "_") return true;
      }
    }
    return false;
  }

  private bluetoothSessionFlags(): string {
    // The motor simulator follows the STEPS gateway workflow from its first
    // command; protected writes must not switch a retained normal connection.
    if (this.state.transport === "sim") return "--ble-master=master ";
    if (this.state.transport !== "ble") return "";
    if (!this.state.bluetoothSystem) throw new Error("Choose the Bluetooth bike system before discovering components.");
    // Normal-routing gateways (SC-E8000 0x12, SC-E7000 0x21, EW-EN100 0x22) keep
    // normal routing for the whole retained connection instead of forcing master mode.
    return this.state.bluetoothSystem === "di2" || this.isNormalRoutingGateway()
      ? "--ble-master=normal " : "--ble-master=master ";
  }

  public async disconnect(): Promise<void> {
    if (this.pendingBluetoothSystem) throw new Error("Choose the bike system or cancel the open connection prompt first.");
    if (this.disconnecting) return;
    const wasBluetooth = this.state.transport === "ble";
    let cleanupError: string | null = null;
    this.disconnecting = true;
    this.update({ phase: "disconnecting", statusMessage: "Closing the connection and ending the bike session…", toast: null });
    // Refuse the review now: approving it while the disconnect runs would
    // queue the write behind it.
    this.state.mcpApproval?.resolve(false);
    try {
      if (this.terminal) {
        const result = await this.exec("disconnect");
        if (result.code !== 0) {
          throw new Error(result.stderr || `Bluetooth cleanup failed (${result.code}). Check the bike before reconnecting.`);
        }
      }
    } catch (err: any) {
      cleanupError = err?.message || String(err);
      throw err;
    } finally {
      this.disconnecting = false;
      this.speedDestinationBeforeAuto = null;
      this.assistPresetAutoStaged = null;
      this.adapterLoss = null;
      // A review shown for this session must not authorize a write in the next one.
      this.state.mcpApproval?.resolve(false);
      this.update({
        phase: "disconnected",
        bluetoothDisconnectNotice: wasBluetooth && !cleanupError,
        bluetoothGatewayName: null,
        transport: null,
        identity: null,
        units: [],
        schema: [],
        liveValues: {},
        torqueBounds: null,
        unavailableValues: {},
        stagedValues: {},
        failure: cleanupError ? { kind: "disconnect", error: cleanupError } : null,
        linkLost: false,
        toast: null,
        statusMessage: cleanupError ? "Disconnected, but bike cleanup was not confirmed." : "Disconnected.",
      });
    }
  }

  public dismissBluetoothDisconnectNotice(): void {
    this.update({ bluetoothDisconnectNotice: false });
  }

  /**
   * Stage or unstage a parameter modification.
   * If the new value equals the live value on the motor, it automatically unstages.
   */
  public stageParameter(name: string, value: number | string): void {
    const reject = (message: string): never => { this.fail("stage", message); throw new Error(message); };
    const spec = this.state.schema.find((setting) => setting.name === name);
    if (this.state.phase !== "ready" || this.state.linkLost) reject("Wait for a connected, idle component before staging settings.");
    if (!spec || spec.read_only || this.state.unavailableValues[name] || !this.state.liveValues[name]) {
      return reject(`Setting ${name} is unavailable or read-only on this component.`);
    }
    const trimmed = String(value).trim();
    const liveValue = this.state.liveValues[name]?.value;
    const isNumericSpec = spec.value_type === "number" || spec.value_type === "enum";
    const sameValue = name !== "hub-adjustment" && liveValue !== undefined && liveValue !== null
      && trimmed !== ""
      && (isNumericSpec ? Number(trimmed) === Number(liveValue) : String(liveValue) === String(value));
    if (isNumericSpec) {
      if (trimmed === "" || (!sameValue && !settingAcceptsValue(spec, Number(trimmed)))) {
        reject(`Setting ${name} is outside the permitted range or choices.`);
      }
      value = Number(trimmed);
    }
    const model = this.state.identity?.modelSlug;
    const torqueMatch = name.match(/^profile[12]\.(eco|trail|boost)\.torque(?:-oem)?$/);
    if (torqueMatch && !sameValue && isModernModel(model)) {
      const torque = resolveModernTorqueMode(model, torqueMatch[1] as "eco" | "trail" | "boost", this.state.torqueBounds, this.state.liveValues);
      if (torque.kind === "disabled") reject(torque.reason);
      if (torque.kind === "levels" && !torque.levels.includes(Number(value))) {
        reject(`Setting ${name} must be one of the motor's verified torque levels (${torque.levels.join(", ")} Nm).`);
      }
    }
    const nextStaged = { ...this.state.stagedValues };
    const stage = (key: string, next: number | string) => {
      const live = this.state.liveValues[key]?.value;
      if (key !== "hub-adjustment" && live !== undefined && String(live) === String(next)) delete nextStaged[key];
      else nextStaged[key] = next;
    };
    if (name === "speed-limit") {
      const priorAuto = this.speedDestinationBeforeAuto;
      // Recompute from the user's destination choice, so reverting speed also
      // removes a destination change that was only needed by the faster speed.
      if (this.speedDestinationBeforeAuto) {
        const previous = this.speedDestinationBeforeAuto.staged;
        if (previous === undefined) delete nextStaged.destination;
        else nextStaged.destination = previous;
        this.speedDestinationBeforeAuto = null;
      }
      const current = Number(nextStaged.destination ?? this.state.liveValues.destination?.value);
      const choices = this.state.schema.find((s) => s.name === "destination")?.choices;
      const compatible = destinationForSpeed(model, Number(value), current, choices);
      if (compatible === undefined) {
        if (!sameValue) {
          this.speedDestinationBeforeAuto = priorAuto;
          reject(`No supported destination permits ${value} km/h.`);
        }
      } else if (compatible !== current) {
        this.speedDestinationBeforeAuto = { staged: nextStaged.destination };
        stage("destination", compatible);
      }
    } else if (name === "destination") {
      this.speedDestinationBeforeAuto = null;
      const range = destinationSpeedRange(model, Number(value));
      const speed = Number(nextStaged["speed-limit"] ?? this.state.liveValues["speed-limit"]?.value);
      if (range && Number.isFinite(speed) && this.state.schema.some((setting) => setting.name === "speed-limit")) {
        stage("speed-limit", Math.min(range.max, Math.max(range.min, speed)));
      }
    } else if (model === "e8000" || model === "e7000") {
      const canAutoStage = (key: string) => {
        const target = this.state.schema.find((s) => s.name === key);
        return Boolean(target && !target.read_only && this.state.liveValues[key] && !this.state.unavailableValues[key]);
      };
      if (name === "assist-pattern") {
        const p = Number(value);
        const alreadySame = sameValue && this.state.stagedValues["assist-pattern"] === undefined;
        if (sameValue && this.assistPresetAutoStaged) {
          const { prevBoost, prevTrail } = this.assistPresetAutoStaged;
          if (prevBoost === undefined) delete nextStaged["boost-level"];
          else nextStaged["boost-level"] = prevBoost;
          if (prevTrail === undefined) delete nextStaged["trail-level"];
          else nextStaged["trail-level"] = prevTrail;
          this.assistPresetAutoStaged = null;
        } else if (!alreadySame && (p === 2 || p === 3)) {
          if (!this.assistPresetAutoStaged) {
            this.assistPresetAutoStaged = {
              prevBoost: nextStaged["boost-level"],
              prevTrail: nextStaged["trail-level"],
            };
          }
          if (p === 2) {
            if (canAutoStage("boost-level")) stage("boost-level", 2);
            if (canAutoStage("trail-level")) stage("trail-level", 0);
          } else {
            if (canAutoStage("boost-level")) stage("boost-level", 1);
            if (canAutoStage("trail-level")) stage("trail-level", 1);
          }
        } else if (this.assistPresetAutoStaged) {
          const { prevBoost, prevTrail } = this.assistPresetAutoStaged;
          if (prevBoost === undefined) delete nextStaged["boost-level"];
          else nextStaged["boost-level"] = prevBoost;
          if (prevTrail === undefined) delete nextStaged["trail-level"];
          else nextStaged["trail-level"] = prevTrail;
          this.assistPresetAutoStaged = null;
        }
      } else if (name === "boost-level" || name === "trail-level") {
        const currentEffective = this.state.stagedValues[name] ?? liveValue;
        const unchanged = sameValue && (currentEffective === undefined || String(currentEffective) === String(value));
        if (!unchanged) {
          this.assistPresetAutoStaged = null;
          const currentPattern = Number(nextStaged["assist-pattern"] ?? this.state.liveValues["assist-pattern"]?.value);
          if (currentPattern !== 4 && canAutoStage("assist-pattern")) {
            stage("assist-pattern", 4);
          }
        }
      }
    }
    stage(name, value);
    if (name === "assist-pattern" && nextStaged["assist-pattern"] === undefined) {
      this.assistPresetAutoStaged = null;
    }
    this.update({ stagedValues: nextStaged, failure: this.state.failure?.kind === "stage" ? null : this.state.failure });
  }

  public revertParameter(name: string): void {
    const live = this.state.liveValues[name]?.value;
    if ((name === "speed-limit" || name === "destination") && live !== undefined && live !== null) {
      this.stageParameter(name, live);
      return;
    }
    const nextStaged = { ...this.state.stagedValues };
    const model = this.state.identity?.modelSlug;
    if (name === "assist-pattern" && (model === "e8000" || model === "e7000")) {
      if (this.assistPresetAutoStaged) {
        const { prevBoost, prevTrail } = this.assistPresetAutoStaged;
        if (prevBoost === undefined) delete nextStaged["boost-level"];
        else nextStaged["boost-level"] = prevBoost;
        if (prevTrail === undefined) delete nextStaged["trail-level"];
        else nextStaged["trail-level"] = prevTrail;
        this.assistPresetAutoStaged = null;
      } else {
        const stagedPattern = Number(nextStaged["assist-pattern"]);
        if (stagedPattern === 2) {
          if (nextStaged["boost-level"] === 2) delete nextStaged["boost-level"];
          if (nextStaged["trail-level"] === 0) delete nextStaged["trail-level"];
        } else if (stagedPattern === 3) {
          if (nextStaged["boost-level"] === 1) delete nextStaged["boost-level"];
          if (nextStaged["trail-level"] === 1) delete nextStaged["trail-level"];
        }
      }
    }
    delete nextStaged[name];
    this.update({ stagedValues: nextStaged });
  }

  public discardAllStaged(): void {
    this.speedDestinationBeforeAuto = null;
    this.assistPresetAutoStaged = null;
    this.update({ stagedValues: {}, failure: this.state.failure?.kind === "stage" ? null : this.state.failure });
  }

  /**
   * Executes all staged parameter changes in a single WASM `settings batch` session.
   * Automatically creates pre-state backup snapshots and journals every operation.
   */
  public async commitStagedBatch(): Promise<any> {
    if (this.syncInProgress) {
      await this.syncInProgress.catch(() => {});
    }
    if (this.state.phase === "committing") {
      // Not refuse(): the running save owns the status line and the banner.
      throw new Error("A save is already running. Wait for it to finish.");
    }
    const { transport, identity, stagedValues } = this.state;
    if (!transport || !identity) this.refuse("save", "No active component session.");
    if (this.state.phase !== "ready" || this.state.linkLost) this.refuse("save", "Reconnect to an idle component before saving.");
    const entries = Object.entries(stagedValues);
    if (entries.length === 0) return null;
    for (const [name] of entries) {
      const spec = this.state.schema.find((setting) => setting.name === name);
      if (!spec || spec.read_only || this.state.unavailableValues[name]) this.refuse("save", `Setting ${name} is unavailable or read-only on this component.`);
    }
    this.requireWriteRouting("save", entries.map(([name]) => name));

    // Destination is written before speed-limit so ceiling checks use the updated destination.
    const sortedEntries = [...entries].sort(([a], [b]) => {
      if (a === "destination") return -1;
      if (b === "destination") return 1;
      return 0;
    });
    const plural = entries.length > 1 ? "s" : "";
    // Their backups cannot be written back, so the confirmation must not imply they can.
    const unwritable = unwritableValues(this.state.schema, entries.map(([name]) => [name, this.state.liveValues[name]?.value]),
      { model: identity.modelSlug, live: this.state.liveValues });

    this.startOperation({
      phase: "committing",
      statusMessage: `Backing up and writing ${entries.length} setting${plural}…`,
    });

    try {
      const operations = sortedEntries.map(([name, value]) => ({
        op: "set" as const,
        name,
        value: String(value),
      }));

      const stamp = `${fileStamp()}-${Math.random().toString(36).slice(2, 6)}`;
      const planFile = `tx_${stamp}.plan.json`;
      const backupPrefix = `tx_${stamp}`;

      await this.terminal!.files.import(
        planFile,
        new TextEncoder().encode(JSON.stringify(operations, null, 2)),
      );

      const flags = this.buildSessionFlags(transport, identity, true);
      const batchRes = await this.exec(
        `${flags}settings batch ${shellQuote(planFile)} --backup-prefix ${shellQuote(backupPrefix)}`,
      );

      if (batchRes.code !== 0) {
        const err = Object.assign(
          new Error(batchRes.stderr || `Batch write failed (${batchRes.code})`),
          batchRes.uncertainOutcome ? { uncertainOutcome: true } : {},
        );
        throw err;
      }

      const resultJson = this.extractLastJsonObject(batchRes.stdout);
      // Rust reads back a nullable setting written as "unset" as null.
      const readbackMatches = (after: unknown, value: string) => after === null ? value === "unset" : String(after) === value;

      if (resultJson?.completed !== operations.length || !Array.isArray(resultJson?.results)
          || resultJson.results.length !== operations.length
          || !resultJson.results.every((receipt: any, index: number) => receipt?.setting === operations[index].name && receipt.after !== undefined
            && readbackMatches(receipt.after, operations[index].value))) {
        throw new Error("Save did not return a complete set of verified setting receipts. Read the component before deciding what to retry.");
      }
      // Update liveValues only from complete, verified readbacks.
      const nextLive = { ...this.state.liveValues };
      if (resultJson?.results && Array.isArray(resultJson.results)) {
        for (const r of resultJson.results) {
          if (r && r.setting !== undefined && r.after !== undefined) {
            nextLive[r.setting] = {
              value: r.after,
              raw: nextLive[r.setting]?.raw || "",
            };
          }
        }
      }

      this.refreshSnapshots();
      this.speedDestinationBeforeAuto = null;
      this.assistPresetAutoStaged = null;
      this.update({
        phase: "ready",
        liveValues: nextLive,
        stagedValues: {},
        linkLost: false,
        statusMessage: `Committed ${entries.length} change${plural} (${backupPrefix}).`,
      });
      this.notify(`Saved ${entries.length} setting${plural} to the bike. A backup of the previous values was created${
        unwritable.length ? `, but cranklink cannot write back the previous ${listText(unwritable)}` : ""}.`, "backup");

      return resultJson;
    } catch (err: any) {
      this.refreshSnapshots();
      this.fail("save", err, {
        phase: "ready",
        settings: sortedEntries.map(([name]) => name),
        status: (error) => `Transaction halted: ${error}`,
      });
      throw err;
    }
  }

  public async captureManualSnapshot(): Promise<string> {
    if (this.syncInProgress) {
      await this.syncInProgress.catch(() => {});
    }
    const { transport, identity } = this.state;
    if (!transport || !identity) {
      throw new Error("Connect to a component to capture a snapshot.");
    }
    this.startOperation({
      phase: "reading",
      statusMessage: "Reading every setting into a backup…",
    });
    try {
      const filename = `snapshot_${identity.modelSlug}_${identity.serial}_${fileStamp()}.json`;
      const flags = this.buildSessionFlags(transport, identity, false);
      const res = await this.exec(`${flags}settings read --output ${shellQuote(filename)}`);
      if (res.code !== 0) {
        throw new Error(res.stderr || `Snapshot failed (${res.code})`);
      }
      this.refreshSnapshots();
      this.update({
        phase: "ready",
        statusMessage: `Saved full snapshot ${filename}.`,
      });
      this.notify("Full backup saved in this browser.");
      return filename;
    } catch (err: any) {
      this.fail("capture", err, { phase: "ready" });
      throw err;
    }
  }

  /**
   * Restore one save's backups in a single `settings batch`, so the core can
   * order a region change against its speed and power limits (one file at a
   * time, undoing a region raise is refused). Each restore creates its own
   * rollback backup first, then settings are read once to show the result.
   */
  public async restoreBackupFiles(filenames: string[]): Promise<void> {
    if (this.syncInProgress) {
      await this.syncInProgress.catch(() => {});
    }
    const { transport, identity } = this.state;
    if (!transport || !identity) this.refuse("restore", "Connect to the target component before restoring a backup.");
    if (filenames.length === 0) return;
    if (this.state.phase !== "ready" || this.state.linkLost) this.refuse("restore", "Reconnect to an idle component before restoring.");
    if (Object.keys(this.state.stagedValues).length) this.refuse("restore", "Save or discard staged changes before restoring a backup.");
    const settings = new Map<string, unknown>();
    for (const filename of filenames) {
      let bytes: Uint8Array;
      try {
        bytes = this.terminal!.files.bytes(filename);
      } catch (error) {
        this.refuse("restore", `Backup ${filename} could not be read: ${error instanceof Error ? error.message : String(error)}`);
      }
      let backup: any;
      try {
        backup = JSON.parse(new TextDecoder().decode(bytes));
      } catch {
        this.refuse("restore", `Backup ${filename} is not valid JSON.`);
      }
      if (!["cranklink-setting-backup-v1", "esteps-setting-backup-v1"].includes(backup?.format)
          || String(backup.serial).toUpperCase() !== identity.serial
          || (!identity.isMotor && backup.settings_model !== identity.modelSlug)
          || (backup.settings_model !== undefined && backup.settings_model !== identity.modelSlug)) {
        this.refuse("restore", "Backup model or serial does not match the selected component.");
      }
      settings.set(filename, backup.setting);
    }
    this.requireWriteRouting("restore", [...settings.values()]);
    filenames = planOrder(filenames, settings);
    this.startOperation({
      phase: "committing",
      statusMessage: `Restoring ${filenames.length} backup file${filenames.length > 1 ? "s" : ""}…`,
    });
    try {
      const backupPrefix = `pre_restore_${fileStamp()}`;
      const planFile = `${backupPrefix}.plan.json`;
      await this.terminal!.files.import(
        planFile,
        new TextEncoder().encode(JSON.stringify(filenames.map((file) => ({ op: "restore", file })), null, 2)),
      );
      const flags = this.buildSessionFlags(transport, identity, true);
      const res = await this.exec(`${flags}settings batch ${shellQuote(planFile)} --backup-prefix ${shellQuote(backupPrefix)}`);
      if (res.code !== 0) {
        const err = Object.assign(
          new Error(res.stderr || `Restore failed (${res.code})`),
          res.uncertainOutcome ? { uncertainOutcome: true } : {},
        );
        throw err;
      }
      await this.readAllParameters(transport, identity);
      this.refreshSnapshots();
      this.update({
        phase: "ready",
        statusMessage: `Restored ${filenames.join(", ")}.`,
      });
      this.notify("Restored the backup. The values it replaced were backed up first.", "backup");
    } catch (err: any) {
      this.refreshSnapshots();
      this.fail("restore", err, { phase: "ready" });
      throw err;
    }
  }

  public refreshSnapshots(): void {
    if (!this.terminal?.files) return;
    const rawList = this.terminal.files.list() || [];
    const snapshots: JournalSnapshot[] = [];
    const decoder = new TextDecoder();

    for (const item of rawList) {
      const path = typeof item === "string" ? item : item.path;
      if (!path || path.endsWith(".plan.json")) continue;

      let bytes: Uint8Array<ArrayBufferLike> = new Uint8Array();
      try {
        bytes = this.terminal.files.bytes(path);
      } catch {
        continue;
      }

      let kind: JournalSnapshot["kind"] = "journal";
      let serial: string | undefined;
      let settingsModel: string | undefined;
      let setting: string | undefined;
      let before: number | string | null = null;
      let summary = `${(bytes.length / 1024).toFixed(1)} KiB`;

      if (path.endsWith(".dat") || path.endsWith(".bin")) {
        kind = "firmware";
        summary = `Firmware image (${(bytes.length / 1024).toFixed(1)} KiB)`;
      } else if (path.endsWith(".json")) {
        try {
          const parsed = JSON.parse(decoder.decode(bytes));
          if (parsed.format === "cranklink-setting-backup-v1" || parsed.format === "esteps-setting-backup-v1") {
            kind = "setting-backup";
            serial = parsed.serial;
            settingsModel = parsed.settings_model;
            setting = String(parsed.setting);
            before = parsed.before ?? null;
            summary = `${formatSetting(this.state.schema, setting, before)} before the change`;
          } else if (parsed.values) {
            kind = "full-snapshot";
            serial = parsed.identity?.serial ?? parsed.serial;
            settingsModel = parsed.identity?.settings_model ?? parsed.settings_model;
            summary = `Full configuration (${Object.keys(parsed.values).length} parameters)`;
          }
        } catch {
          // ignore parse error
        }
      } else if (path.endsWith(".jsonl")) {
        kind = "journal";
        const lines = decoder.decode(bytes).trim().split("\n").filter(Boolean);
        summary = `Operation log (${lines.length} events)`;
      }

      snapshots.push({
        filename: path,
        kind,
        group: snapshotGroup(path),
        createdAt: parseFileStamp(path),
        serial,
        settingsModel,
        summary,
        ...(setting !== undefined ? { setting, before } : {}),
        sizeBytes: bytes.length,
      });
    }

    snapshots.sort((a, b) => (b.createdAt?.getTime() ?? 0) - (a.createdAt?.getTime() ?? 0));
    this.update({ snapshots });
  }

  /** Normal routing remains fixed for the lifetime of the retained connection. */
  private requireWriteRouting(kind: "save" | "restore", names: unknown[]): void {
    if (this.state.transport !== "ble" || !this.state.identity?.isMotor
        || this.bluetoothSessionFlags() !== "--ble-master=normal ") return;
    const identity = this.state.identity!;
    const isE8000 = ["e8000", "e8000-pre41"].includes(identity.modelSlug);
    const e8000AllowsReg = isE8000 && e8000AllowsNormalBleRegulationWrites(identity.dcasVersion);
    const masterSetting = names.find((name) => typeof name === "string"
      && ["destination", "tire-circumference", "lamp", "lighting-time"].includes(name)
      && !(e8000AllowsReg && ["destination", "tire-circumference"].includes(name)));
    if (masterSetting) {
      const label = settingLabel(this.state.schema, String(masterSetting));
      if (isE8000 && ["destination", "tire-circumference"].includes(String(masterSetting))) {
        const reason = parseFirmwareVersion(identity.dcasVersion)
          ? `on DU-E8000 firmware 4.9.0 or newer (${identity.dcasVersion} detected)`
          : "without a verified DU-E8000 firmware version below 4.9.0";
        this.refuse(kind,
          `${label} cannot be changed over Bluetooth ${reason} and requires a USB connection on this bike. Connect using a wired SM-PCE02 USB adapter instead.`);
      }
      this.refuse(kind,
        `${label} requires a USB connection on this bike. Please connect using a USB PCE cable to modify ${label}.`);
    }
  }

  /**
   * Synchronized Dual-MCU Firmware Ingestion:
   * Accepts one or more firmware files (.dat), computes SHA-256 digests,
   * runs `inspect` in WASM, pairs DCAS (-D) and RX (-M) automatically,
   * and validates companion compatibility when both are present.
   */
  public async importFirmwarePackageFiles(files: FileList | File[]): Promise<void> {
    if (!this.terminal?.files) {
      throw new Error("Virtual storage not initialized.");
    }

    let dcasFile = this.state.firmware.dcasFile;
    let rxFile = this.state.firmware.rxFile;
    // Another tab may have stored one of these names since the last command.
    await this.terminal.files.initialize();

    for (const file of Array.from(files)) {
      const bytes = new Uint8Array(await file.arrayBuffer());
      const hashBuffer = await crypto.subtle.digest("SHA-256", bytes);
      const sha256 = Array.from(new Uint8Array(hashBuffer))
        .map((b) => b.toString(16).padStart(2, "0"))
        .join("");

      // The store never replaces a file, so a different image under a stored
      // name gets a hash-tagged name; inspect must read the bytes just hashed.
      const store = this.terminal.files;
      const holds = (path: string) => store.list().some((f) => f.path === path);
      let filename = file.name;
      if (holds(filename) && !sameBytes(store.bytes(filename), bytes)) {
        const dot = filename.lastIndexOf(".");
        const tag = sha256.slice(0, 12);
        filename = dot > 0 ? `${filename.slice(0, dot)}.${tag}${filename.slice(dot)}` : `${filename}.${tag}`;
      }
      if (!holds(filename)) await store.import(filename, bytes);
      else if (!sameBytes(store.bytes(filename), bytes)) {
        const error = `${filename} already holds a different image.`;
        this.fail("firmware", error);
        throw new Error(error);
      }

      const inspectRes = await this.exec(`firmware inspect ${shellQuote(filename)}`);
      let metadata = null;
      let inspectErr: string | undefined;
      if (inspectRes.code === 0) {
        metadata = this.extractLastJsonObject(inspectRes.stdout);
      } else {
        inspectErr = inspectRes.stderr || "Invalid firmware image format";
      }

      const role = classifyFirmwareRole(file.name, metadata);
      const inspected: InspectedFirmwareFile = {
        filename,
        sizeBytes: bytes.length,
        sha256,
        role,
        metadata,
        error: inspectErr,
      };

      if (role === "dcas") {
        dcasFile = inspected;
      } else if (role === "rx") {
        rxFile = inspected;
      } else if (!dcasFile) {
        dcasFile = inspected;
      } else {
        rxFile = inspected;
      }
    }

    // If both D and M are loaded, run WASM companion cross-validation
    let companionEval = evaluateCompanionPair(dcasFile, rxFile);
    if (dcasFile && rxFile && !dcasFile.error && !rxFile.error) {
      const pairCheck = await this.exec(
        `firmware inspect ${shellQuote(dcasFile.filename)} --companion ${shellQuote(rxFile.filename)}`,
      );
      if (pairCheck.code !== 0) {
        companionEval = {
          valid: false,
          message: pairCheck.stderr || "Companion validation rejected by WASM firmware guard.",
        };
      }
    }

    this.refreshSnapshots();
    this.update({
      firmware: {
        ...this.state.firmware,
        dcasFile,
        rxFile,
        companionValid: companionEval.valid,
        companionMessage: companionEval.message,
        dryRunPassed: false,
        dryRunSerial: null,
        lastCheck: null,
      },
    });
  }

  public async executeFirmwareSync(
    write: boolean,
    overrideSingleTarget?: "dcas" | "rx" | null,
  ): Promise<void> {
    if (this.state.phase === "flashing") {
      // Not refuse(): the running operation owns the status line and the banner.
      throw new Error("A firmware operation is already running. Wait for it to finish.");
    }
    const { transport, identity, firmware } = this.state;
    if (!transport || !identity) this.refuse("firmware", "Connect to a drive unit before running firmware operations.");
    if (this.state.phase !== "ready" || this.state.linkLost) {
      this.refuse("firmware", "Reconnect to an idle drive unit before running firmware operations.");
    }
    if (!identity.isMotor) this.refuse("firmware", "Firmware operations are available only for supported drive units.");
    if (!firmware.dcasFile || !firmware.rxFile || !firmware.companionValid) {
      this.refuse("firmware", "Load a validated DCAS (-D) + RX (-M) firmware companion pair first.");
    }
    if (write && (!firmware.dryRunPassed || firmware.dryRunSerial !== identity.serial)) {
      this.refuse("firmware", "Complete a non-erasing compatibility check on this drive unit before programming.");
    }

    if (transport === "ble" && (this.state.bluetoothSystem === "di2" || this.isNormalRoutingGateway())) {
      this.refuse(
        "firmware",
        "Bluetooth firmware flashing requires BLE master routing, which is not available on this normal-routing connection. Connect a wired SM-PCE02 USB adapter instead.",
      );
    }

    const prefix = `fw_${write ? "write" : "check"}_${Date.now()}`;
    const plan = buildSynchronizedFlashPlan({
      transport,
      serial: identity.serial,
      dcas: firmware.dcasFile,
      rx: firmware.rxFile,
      write,
      prefix,
      overrideSingleTarget,
    });

    // The check enters the bootloaders like a write, so it keeps the flashing
    // phase and its guards; the dialog and the result name it as a check.
    const checked = {
      serial: identity.serial,
      installed: { dcas: identity.dcasVersion, rx: identity.rxVersion },
      images: { dcas: formatVersion(firmware.dcasFile.metadata?.version), rx: formatVersion(firmware.rxFile.metadata?.version) },
    };
    this.startOperation({
      phase: "flashing",
      statusMessage: plan.description,
      firmware: { ...firmware, operation: write ? "write" : "check", lastCheck: null },
    });

    try {
      let lastOutput: any = null;
      for (const cmd of plan.commands) {
        const res = await this.exec(cmd);
        if (res.code !== 0) {
          const err = Object.assign(
            new Error(res.stderr || `Firmware command failed (${res.code})`),
            res.uncertainOutcome ? { uncertainOutcome: true } : {},
          );
          throw err;
        }
        lastOutput = this.extractLastJsonObject(res.stdout) || res.stdout;
      }

      this.refreshSnapshots();
      // `firmware flash ble-pair` always stops PC-link and closes GATT on completion.
      const closedBluetoothLink = plan.mode === "ble-pair";
      this.update({
        phase: "ready",
        linkLost: closedBluetoothLink ? true : this.state.linkLost,
        statusMessage: closedBluetoothLink
          ? (write
            ? "Synchronized firmware programming and verification complete. Bluetooth closed — reconnect to read updated versions and settings."
            : "Non-erasing dual-MCU compatibility check passed. Bluetooth closed after the check — reconnect to program.")
          : (write
            ? "Synchronized firmware programming and verification complete."
            : "Non-erasing dual-MCU compatibility check passed. Ready to program."),
        firmware: {
          ...this.state.firmware,
          dryRunPassed: !write ? true : false,
          dryRunSerial: !write ? identity.serial : null,
          lastFlashReceipt: lastOutput,
          operation: null,
          lastCheck: write ? null : { passed: true, ...checked },
        },
      });
    } catch (err: any) {
      this.refreshSnapshots();
      this.fail("firmware", err, {
        phase: "ready",
        status: (error) => `Firmware operation stopped: ${error}`,
        firmware: {
          ...this.state.firmware, dryRunPassed: false, dryRunSerial: null, operation: null,
          lastCheck: write ? null : { passed: false, ...checked, error: err instanceof Error ? err.message : String(err) },
        },
      });
      throw err;
    }
  }

  public downloadVirtualFile(filename: string): void {
    this.exec(`download ${shellQuote(filename)}`).catch(() => {});
  }

  public async runRawCommand(cmd: string): Promise<void> {
    if (!cmd.trim()) return;
    await this.exec(cmd);
    this.refreshSnapshots();
  }

  public requestMcpApproval(
    tool: string,
    params: any,
    diff: Array<{ name: string; before: any; after: any }>,
  ): Promise<boolean> {
    return new Promise((resolve, reject) => {
      const identity = this.state.identity;
      if (!identity || this.disconnecting) {
        reject(new Error("Select a connected component first."));
        return;
      }
      const enrichedDiff = diff.map((d) => {
        const spec = this.state.schema.find((s) => s.name === d.name);
        return {
          name: d.name,
          label: settingLabel(this.state.schema, d.name),
          before: formatValue(spec, d.before),
          after: formatValue(spec, d.after),
          regulated: isRegulatedSetting(spec, d.name),
        };
      });
      this.update({
        mcpApproval: {
          id: Math.random().toString(36).slice(2, 10),
          tool,
          params,
          diff: enrichedDiff,
          target: { model: identity.model, slot: identity.slot, serial: identity.serial },
          unwritable: unwritableValues(this.state.schema, diff.map((d) => [d.name, d.before]), { model: identity.modelSlug, live: this.state.liveValues }),
          resolve: (ok: boolean) => {
            this.update({ mcpApproval: null });
            resolve(ok);
          },
          reject: (err: Error) => {
            this.update({ mcpApproval: null });
            reject(err);
          },
        },
      });
    });
  }

  public respondMcpApproval(approved: boolean): void {
    if (this.state.mcpApproval) {
      this.state.mcpApproval.resolve(approved);
    }
  }

  private extractFirstJsonObject(text: string): any | null {
    const start = text.indexOf("{");
    if (start < 0) return null;
    let depth = 0;
    let inString = false;
    let escaped = false;
    for (let i = start; i < text.length; i++) {
      const ch = text[i];
      if (inString) {
        if (escaped) escaped = false;
        else if (ch === "\\") escaped = true;
        else if (ch === "\"") inString = false;
        continue;
      }
      if (ch === "\"") inString = true;
      else if (ch === "{") depth++;
      else if (ch === "}") {
        depth--;
        if (depth === 0) {
          try {
            return JSON.parse(text.slice(start, i + 1));
          } catch {
            return null;
          }
        }
      }
    }
    return null;
  }

  private extractLastJsonObject(text: string): any | null {
    const trimmed = text.trim();
    if (!trimmed) return null;
    try {
      return JSON.parse(trimmed);
    } catch {
      // Find first `{` or `[` that parses cleanly to the end
      for (let i = 0; i < trimmed.length; i++) {
        if (trimmed[i] === "{" || trimmed[i] === "[") {
          try {
            return JSON.parse(trimmed.slice(i));
          } catch {
            // continue scanning
          }
        }
      }
    }
    return null;
  }
}

/** UTC timestamp used in every file this session writes: YYYYMMDDHHMMSS. */
function fileStamp(date = new Date()): string {
  return date.toISOString().replace(/[-:T.Z]/g, "").slice(0, 14);
}

function parseFileStamp(path: string): Date | null {
  const match = path.match(/(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})/);
  if (!match) return null;
  const [, y, mo, d, h, mi, se] = match.map(Number);
  const date = new Date(Date.UTC(y, mo - 1, d, h, mi, se));
  return Number.isNaN(date.getTime()) ? null : date;
}

/** Files from one operation share the prefix before their per-setting index. */
function snapshotGroup(path: string): string {
  return path.replace(/(?:\.\d{3})?\.(?:backup\.json|journal\.jsonl|plan\.json)$/, "");
}

/**
 * A save's backups in its plan order with the destination first, which the
 * core expects to order a region change. This session's file list holds them
 * in write order, and lowering a region writes the speed first; a CLI batch
 * may also plan the speed first. Restored in either order, the old speed is
 * refused against the region it was lowered to.
 */
function planOrder(filenames: string[], settings: Map<string, unknown>): string[] {
  const index = (path: string) => Number(path.match(/\.(\d{3})\.backup\.json$/)?.[1] ?? 0);
  const region = (path: string) => (settings.get(path) === "destination" ? 0 : 1);
  return [...filenames].sort((a, b) => region(a) - region(b) || index(a) - index(b));
}
