import type { DeviceIdentity, MotorModel, SettingsModel, TransportType } from "../types.ts";

const MODELS: Record<number, { slug: MotorModel; name: string }> = {
  0x08: { slug: "e6000", name: "E6000 family" },
  0x0a: { slug: "e6001", name: "DU-E6001" },
  0x0c: { slug: "e6001", name: "E6001 family" },
  0x12: { slug: "e8000", name: "E8000 family" },
  0x15: { slug: "e6002", name: "E6002 family" },
  0x20: { slug: "e6100", name: "E6100 family" },
  0x21: { slug: "e7000", name: "DU-E7000" },
  0x23: { slug: "ep800-crg", name: "DU-EP800" },
  0x30: { slug: "ep600", name: "DU-EP600" },
  0x35: { slug: "ep801", name: "DU-EP801" },
  0x37: { slug: "ep500", name: "DU-EP500" },
  0x38: { slug: "e5100", name: "DU-E5100" },
};

export function isMotorStock(series: number, unit: number): boolean {
  return unit === 0 && MODELS[series] !== undefined;
}

/** Parse a four-part dotted numeric firmware version (`major.minor.patch.build`). */
export function parseFirmwareVersion(version: unknown): [number, number, number, number] | null {
  if (typeof version !== "string" || !/^\d+\.\d+\.\d+\.\d+$/.test(version)) return null;
  const parts = version.split(".").map(Number);
  if (parts.length !== 4 || !parts.every((part) => Number.isSafeInteger(part) && part >= 0 && part <= 65535)) {
    return null;
  }
  return parts as [number, number, number, number];
}

/**
 * DU-E8000 / DU-E8080 firmware 4.9.0.0 and newer rejects region and wheel-circumference
 * writes over normal Bluetooth routing, requiring a wired SM-PCE02 USB connection.
 * Returns true only when a valid four-part version strictly below 4.9.0.0 is detected.
 */
export function e8000AllowsNormalBleRegulationWrites(dcasVersion: string | undefined): boolean {
  const version = parseFirmwareVersion(dcasVersion);
  if (!version) return false;
  return version[0] < 4 || (version[0] === 4 && version[1] < 9);
}

/**
 * Gateways that stay on normal BLE routing for the whole retained connection
 * instead of forcing master mode (SC-E8000 0x12, SC-E7000 0x21, EW-EN100 0x22).
 */
export function isNormalRoutingGateway(
  bluetoothMasterSeries: number | null,
  bluetoothGatewayName: string | null,
): boolean {
  if (bluetoothMasterSeries !== null && [0x12, 0x21, 0x22].includes(bluetoothMasterSeries)) {
    return true;
  }
  const gatewayName = bluetoothGatewayName?.trim().toUpperCase();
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

/**
 * Operator-facing guidance when a non-E8000 motor is connected over a normal-routing
 * Bluetooth gateway, where region, wheel circumference, and lighting writes require USB.
 */
export function normalBleRoutingLimitationDescription(
  modelSlug: string | undefined,
  transport: TransportType | null,
  bluetoothSystem: "steps" | "di2" | null,
  bluetoothMasterSeries: number | null,
  bluetoothGatewayName: string | null,
): string | null {
  if (transport !== "ble" || !modelSlug || modelSlug === "e8000" || modelSlug === "e8000-pre41") {
    return null;
  }
  if (bluetoothSystem === "di2" || !isNormalRoutingGateway(bluetoothMasterSeries, bluetoothGatewayName)) {
    return null;
  }
  return "This Bluetooth route locks region, wheel size, and lights; use a wired SM-PCE02 USB adapter.";
}

/** Operator-facing guidance for the DU-E8000 / DU-E8080 settings support banner. */
export function e8000SettingsSupportDescription(
  modelSlug: string | undefined,
  transport: TransportType | null,
  dcasVersion: string | undefined,
): string | null {
  const wired = transport === "usb" || transport === "serial";
  if (modelSlug === "e8000") {
    const base = "Use Region & assist speed to select Europe (25 km/h) or United States (32 km/h). This changes the market region; an independent speed slider is not available.";
    if (wired) {
      return `${base} Region, wheel circumference, assist tuning, and lamp settings can be saved over this USB connection.`;
    }
    if (e8000AllowsNormalBleRegulationWrites(dcasVersion)) {
      return `${base} Region, wheel circumference, and assist tuning can be saved wirelessly; lamp settings require a wired USB (SM-PCE02) connection.`;
    }
    return `${base} On firmware 4.9.0 or newer, region, wheel circumference, and lamp settings require a wired USB (SM-PCE02) connection; assist tuning can still be saved wirelessly.`;
  }
  if (modelSlug === "e8000-pre41") {
    if (wired) {
      return "This firmware supports wheel circumference, mounting angle, and lamp settings over this USB connection. Region-based assist-speed selection requires D4.1.0 or later.";
    }
    return "This firmware supports wheel circumference, mounting angle, and lamp settings. Region-based assist-speed selection requires D4.1.0 or later. Wheel circumference can be saved wirelessly; lamp settings require a wired USB (SM-PCE02) connection.";
  }
  return null;
}

/** Catalogued model names, e.g. ST-6870-L or SW-M8150-R/IR; never contain quotes. */
export const CATALOG_NAME = /^[A-Z0-9]+(?:[-/][A-Z0-9]+)+$/;

/** Component names come from the Rust live identity resolver, never a motor fallback. */
export function detectDeviceIdentity(parsed: {
  model_series?: number; model_unit?: number; cargo?: unknown;
  model_name?: unknown; settings_model?: unknown;
  dcas_version?: unknown;
}): Pick<DeviceIdentity, "modelSlug" | "model" | "isCargo" | "isMotor" | "modelUnit"> {
  if (!Number.isInteger(parsed.model_series) || parsed.model_series! < 0 || parsed.model_series! > 255
      || !Number.isInteger(parsed.model_unit) || parsed.model_unit! < 0 || parsed.model_unit! > 255) {
    throw new Error("Component response lacks a complete stock identity.");
  }
  if (isMotorStock(parsed.model_series!, parsed.model_unit!)) {
    return { ...detectMotorIdentity(parsed), isMotor: true, modelUnit: 0 };
  }
  const name = typeof parsed.model_name === "string" ? parsed.model_name : "";
  if (!Number.isInteger(parsed.model_series) || !Number.isInteger(parsed.model_unit)
      || !CATALOG_NAME.test(name) || name.startsWith("DU-")
      || parsed.settings_model !== name) {
    throw new Error("Component identity and settings schema do not match.");
  }
  return { modelSlug: name as SettingsModel, model: name, isMotor: false, isCargo: false, modelUnit: parsed.model_unit! };
}

/** Series selects the schema; verified backend metadata distinguishes shared-series variants. */
export function detectMotorIdentity(parsed: { model_series?: number; model_unit?: number; cargo?: unknown; model_name?: unknown; settings_model?: unknown; dcas_version?: unknown }) {
  const model = parsed.model_series === undefined ? undefined : MODELS[parsed.model_series];
  if (!model || (parsed.model_unit !== undefined && parsed.model_unit !== 0)) {
    throw new Error("Settings are not supported for this drive-unit identity.");
  }
  let modelSlug = model.slug;
  if (parsed.model_series === 0x15 || parsed.model_series === 0x12) {
    const version = parseFirmwareVersion(parsed.dcas_version);
    if (!version) {
      throw new Error(`Cannot select ${parsed.model_series === 0x12 ? "E8000" : "E6002"} settings without a valid drive-unit firmware version.`);
    }
    modelSlug = parsed.model_series === 0x12
      ? version[0] > 4 || (version[0] === 4 && version[1] >= 1) ? "e8000" : "e8000-pre41"
      : version[0] > 3 || (version[0] === 3 && version[1] >= 3) ? "e6002" : "e6002-pre33";
  }
  if (parsed.settings_model !== undefined && parsed.settings_model !== modelSlug) {
    throw new Error("Drive-unit identity and settings schema do not match.");
  }
  const isCargo = parsed.cargo === true || /^(00|01)-CRG$/.test(String(parsed.cargo));
  const verifiedName = typeof parsed.model_name === "string" ? parsed.model_name.trim() : "";
  const name = verifiedName || `${model.name}${isCargo ? "-CRG" : ""}`;
  return { modelSlug, model: name, isCargo: isCargo || /-(CRG|TRK)$/.test(name) };
}

/** Models using the modern settings protocol: drive-unit authentication, modern destinations and torque levels. */
export function isModernModel(slug: string | undefined): boolean {
  return slug === "ep600" || slug === "ep801" || slug === "ep500";
}

export function friendlyMotorName(identity: DeviceIdentity | null): string {
  if (!identity) return "Shimano STEPS";
  if (identity.modelSlug === "ep800-crg") {
    return identity.isCargo ? "Shimano EP8 Cargo (DU-EP800-CRG)" : "Shimano EP8 (DU-EP800)";
  }
  return `Shimano ${identity.model}`;
}
