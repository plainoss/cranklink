/**
 * errors.ts - Operator messages for failures; complete errors stay in Diagnostics.
 */

import type { EnrichedSetting, OperationFailure, TransportType } from "../types.ts";
import { settingLabel } from "./settingFormat.ts";

const CLEANUP_UNCONFIRMED = /PC-link stop.*not.*confirmed|stop could not be confirmed|cleanup.*(?:failed|not.*confirmed)/i;
const LINK_CLOSED = /GATT Server is disconnected|Bluetooth disconnected|Bluetooth connection is closed|BLE session failed|disconnect and inspect/i;
const OWNERSHIP_UNCONFIRMED = /BLE component did not confirm (?:local PC ownership|PC owner zero)/i;
/** WebUSB and Web Serial ports report an unplugged SM-PCE02 this way (usb.js, serial.js, app.js). */
const WIRED_CLOSED = /(?:USB|Serial) (?:device )?disconnected|(?:USB|Serial) port is closed/i;
/** usb.js and serial.js close the port for good after an uncertain write or a receive error. */
const WIRED_POISONED = /(?:USB|Serial) session (?:cannot reopen|changed during write)|(?:USB|Serial) write (?:timed out|incomplete|failed|returned)|(?:USB|Serial) receive |Serial close (?:timed out|interrupted)|FTDI UART line error|Truncated FTDI status header|Invalid FTDI USB packet size/i;
/** Every core message for a motor that refused the drive-unit authentication handshake. */
const AUTH_REJECTED = /authentication (?:challenge|reply) rejected/i;
/** Status 0x003A (LE 3a00) returned when a drive unit rejects a write over the current BLE route. */
const BLE_ROUTE_WRITE_REJECTED = /rejected BLE [^:\n]*: reply [0-9a-f]{6}3a00[0-9a-f]*|(?:setting write|rejected BLE)[^\n]*\bstatus\s+0x0*3a\b/i;
const STATUS_003A_REJECTED = /\bstatus\s+0x0*3a\b|reply [0-9a-f]{6}3a00[0-9a-f]*/i;
/** motor_support refuses these before any write. */
const IDENTITY_UNSUPPORTED = /unsupported for this motor identity/i;
const FIRMWARE_UNSUPPORTED = /protected writes require an unambiguous/i;
/** The CLI's interrupted-flash warning; its full text carries the recovery command. */
const FLASH_INTERRUPTED = /FLASH WRITE INTERRUPTED|DO NOT POWER CYCLE/i;
/** The CLI's probe-then-reset steps after a bootloader entry or return failed. */
const BOOTLOADER_GUIDANCE = /may remain in its DCAS bootloader/i;
/** A flash progress line: the erase and write had started. */
const FLASH_STARTED = /^Programming \d+\/\d+ bytes \(\d+%\)/m;
/** Matches both "outcome may be uncertain" and "outcome uncertain". */
const OUTCOME_UNCERTAIN = /outcome (?:may be )?uncertain/i;

export function isUncertainOutcome(error: string, uncertainOutcome?: boolean): boolean {
  return uncertainOutcome === true || OUTCOME_UNCERTAIN.test(error);
}

/** Repository root for CLI, firmware utilities, and additional motor options. */
export const REPO_URL = "https://github.com/plainoss/cranklink";
/** Direct link to the README section on using a coding agent / CLI for more options and troubleshooting. */
export const REPO_MORE_OPTIONS_URL = `${REPO_URL}#coding-agent`;
/** README steps for a motor stuck in its bootloader; recovery runs only in the CLI. */
export const RECOVERY_URL = `${REPO_URL}#recover-a-motor-stuck-in-bootloader-mode`;

/** Flash progress lines and the rules around the CLI's warning only bury it here. */
const TERMINAL_NOISE = /^(?:Programming \d+\/\d+ bytes \(\d+%\)|=+)[ \t]*(?:\n|$)/gm;

function rawError(error: string): string {
  return error
    .replace(TERMINAL_NOISE, "")
    .replace(/\n{3,}/g, "\n\n")
    .trim()
    .split(/\n\s*at |\nError:/)[0]
    .replace(/^error:\s*/i, "")
    .replace(/\s*\[exit \d+\]\s*$/, "")
    .trim();
}

/** Concise operator message for a raw error. */
export function userFacingError(error: string, transport: TransportType | null = null): string {
  const link = transport === "sim" ? "The simulated Bluetooth link" : "The Bluetooth link";
  const wired = transport === "usb" || transport === "serial";
  // Never summarise away the do-not-power-cycle warning or a recovery command.
  if (FLASH_INTERRUPTED.test(error) || BOOTLOADER_GUIDANCE.test(error)) return rawError(error);
  if (WIRED_CLOSED.test(error)) {
    return "The USB adapter disconnected. Plug it back in and reconnect to read the bike’s current settings.";
  }
  if (CLEANUP_UNCONFIRMED.test(error)) {
    if (wired) {
      return "The bike did not confirm it was released over USB. Check the adapter, then reconnect to read its current settings.";
    }
    const cleanup = `${link} closed before the bike confirmed it was released. Turn on the bike’s connection mode, then reconnect to read its current settings.`;
    // connectAndSync appends cleanup errors after the original failure. Preserve
    // that cause without exposing raw stack traces or replacing recovery advice.
    const cause = error.split(/\n(?:This )?cleanup also failed:/i);
    return cause.length > 1 ? `${userFacingError(cause[0], transport)} ${cleanup}` : cleanup;
  }
  if (WIRED_POISONED.test(error)) {
    return "The USB adapter link was closed after a transfer error. Reconnect to read the bike’s current settings before trying again.";
  }
  if (/BLE authentication failed|BLE passkey must|passkey.*(?:invalid|incorrect)/i.test(error)) {
    return "Bluetooth PIN was not accepted. Reconnect and enter the bike’s six-digit PIN again.";
  }
  if (IDENTITY_UNSUPPORTED.test(error)) {
    return "Settings aren’t supported for this motor identity yet. No change was sent.";
  }
  if (FIRMWARE_UNSUPPORTED.test(error)) {
    return "Saving this setting isn’t supported on this motor firmware yet. No change was sent.";
  }
  // Outside a flash, which isFlashCritical reports first, only pre-write checks report a mismatch this way.
  if (/serial mismatch/i.test(error)) {
    return "The connected motor’s serial doesn’t match the one this session expects. No change was sent.";
  }
  if (AUTH_REJECTED.test(error)) {
    return "The motor rejected authorization for this change. Nothing was retried; check Diagnostics for details.";
  }
  if (!wired && BLE_ROUTE_WRITE_REJECTED.test(error)) {
    return "The motor rejected this write over the current Bluetooth route. Connect using a wired SM-PCE02 USB adapter to change this setting.";
  }
  if (OWNERSHIP_UNCONFIRMED.test(error)) {
    return "The bike did not confirm this connection owns the component’s service session. Disconnect, then reconnect before reading settings again. Details are in Diagnostics & Logs.";
  }
  if (/BLE response timeout|notification overflow/i.test(error)) {
    return `${link} stopped responding. Reconnect to read the bike’s current settings.`;
  }
  if (LINK_CLOSED.test(error)) {
    return `${link} closed. Turn on the bike’s connection mode and reconnect.`;
  }
  if (/globally disabled/i.test(error)) {
    return "Web Bluetooth is disabled globally in this browser. Use Google Chrome or Microsoft Edge to connect wirelessly, or check your browser's Bluetooth settings.";
  }
  if (/browser host operation ble.open failed|Connection attempt failed/i.test(error)) {
    return "Couldn’t connect to the bike. Turn on its Bluetooth connection mode and try again.";
  }
  return rawError(error);
}

/**
 * True when a failure may have left the motor in its bootloader. The CLI prints
 * an interrupted-flash warning for wired and ble-pair writes; over Bluetooth,
 * any firmware failure after the write started also counts, in case the
 * warning never reached us (e.g. the worker died first).
 */
export function isFlashCritical(error: string, kind?: OperationFailure["kind"], transport?: TransportType | null): boolean {
  return FLASH_INTERRUPTED.test(error)
    || (kind === "firmware" && (transport === "ble" || transport === "sim") && FLASH_STARTED.test(error));
}

/**
 * True when the transport is gone and further commands need a reconnect. An
 * interrupted flash needs recovery instead: the motor may be in its
 * bootloader, where a reconnect cannot find it.
 */
export function isLinkLost(error: string, kind?: OperationFailure["kind"], transport?: TransportType | null): boolean {
  if (isFlashCritical(error, kind, transport)) return false;
  return OWNERSHIP_UNCONFIRMED.test(error) || CLEANUP_UNCONFIRMED.test(error) || LINK_CLOSED.test(error) || WIRED_CLOSED.test(error) || WIRED_POISONED.test(error);
}

export interface FailureDescription {
  title: string;
  /** What happened to the bike, stated first. */
  outcome: string | null;
  message: string;
  linkLost: boolean;
  /** The motor may be in its bootloader: CLI recovery is the only safe next step. */
  critical: boolean;
}

const TITLES: Record<OperationFailure["kind"], string> = {
  connect: "Couldn’t connect",
  read: "Couldn’t read settings",
  stage: "Can’t stage that value",
  save: "Save stopped",
  restore: "Restore stopped",
  capture: "Backup failed",
  firmware: "Firmware operation stopped",
  disconnect: "Disconnect not confirmed",
  adapter: "USB adapter disconnected",
};

/** Lead with the state of the bike, then the cause, so the next step is clear. */
export function describeFailure(
  failure: OperationFailure,
  transport: TransportType | null,
  schema: EnrichedSetting[],
): FailureDescription {
  const { kind, error } = failure;
  const critical = isFlashCritical(error, kind, transport);
  let outcome: string | null = null;

  const batch = error.match(/batch stopped at operation (\d+); (\d+) completed operations? remain applied/i);
  if (kind === "save" && batch) {
    const failedIndex = Number(batch[1]) - 1;
    const applied = Number(batch[2]);
    const settings = failure.settings ?? [];
    const total = Math.max(settings.length, failedIndex + 1);
    const failedName = settings[failedIndex];
    const failedLabel = failedName ? settingLabel(schema, failedName) : `Change ${failedIndex + 1}`;
    const failedText = isUncertainOutcome(error, failure.uncertainOutcome)
      ? `${failedLabel} may or may not have been written.`
      : `${failedLabel} was not written.`;
    const appliedText = total === 1
      ? ""
      : applied === 0
        ? `None of the ${total} changes were applied. `
        : `${applied} of ${total} changes were applied before the error. `;
    outcome = appliedText + failedText;
  } else if (critical) {
    outcome = "The motor may be left in recovery mode. Do not power-cycle it. The web app cannot recover it: on a computer "
      + "with an SM-PCE02, follow the recovery steps with the cranklink CLI"
      + (FLASH_INTERRUPTED.test(error) ? ", using the command below with that computer’s --port." : ".");
  } else if (kind === "save" && (IDENTITY_UNSUPPORTED.test(error) || FIRMWARE_UNSUPPORTED.test(error) || AUTH_REJECTED.test(error) || STATUS_003A_REJECTED.test(error) || /authentication failed/i.test(error))) {
    outcome = "No change was written. Your staged values are kept.";
  }
  if (failure.stagedDiscarded) outcome = `${outcome ? `${outcome} ` : ""}Your unsaved changes were discarded.`;
  if (failure.stagedHeld) {
    const { model, serial } = failure.stagedHeld;
    outcome = `${outcome ? `${outcome} ` : ""}Your unsaved changes are kept: connect to ${model} (serial ${serial}) again to restore them. Connecting to another component discards them.`;
  }

  return {
    title: TITLES[kind],
    outcome,
    // A summary such as "reconnect" must not replace the cause of a critical failure.
    message: critical ? rawError(error) : userFacingError(error, transport),
    linkLost: isLinkLost(error, kind, transport),
    critical,
  };
}
