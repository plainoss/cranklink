/**
 * schema.ts - Classification, operator-facing labels, and device rules for settings.
 * Value formatting lives in settingFormat.ts.
 * Priority order:
 * 1. Geometry & Hardware (Tire Circumference, Destination, Speed Limit, Lighting, Walk Assist, Mounting Angle)
 * 2. Assist Profiles (Profile 1 & Profile 2 Eco/Trail/Boost Torque, Character, Start)
 * 3. Drivetrain & Shifting (Gear counts, Chainring/Cog teeth, Auto Gear Cadence, Di2 Start Mode)
 * 4. Service & Maintenance (Maintenance Alert, Distance, Scheduled Date)
 * 5. OEM Factory Bounds (OEM profile bounds & power caps)
 */

import type {
  SettingSpec,
  EnrichedSetting,
  SettingSectionId,
  SettingPreset,
  SettingsModel,
  ModernTorqueBounds,
} from "../types.ts";
import { isModernModel } from "./motorIdentity.ts";

export const TIRE_PRESETS: SettingPreset[] = [
  // Chart values are estimates; the loaded wheel's measured rollout is most accurate.
  { label: '29" × 2.1" (2288 mm)', value: 2288 },
  { label: '27.5" × 2.25" (2180 mm)', value: 2180 },
  { label: '26" × 2.0" (2055 mm)', value: 2055 },
  { label: '20" Cargo × 2.15" (1620 mm)', value: 1620 },
];

export function settingAcceptsValue(setting: EnrichedSetting, value: number): boolean {
  if (!Number.isFinite(value) || value < setting.userMin || value > setting.userMax) return false;
  if (setting.choices.length) return setting.choices.includes(value);
  const steps = (value - setting.userMin) / setting.userStep;
  return Math.abs(steps - Math.round(steps)) < 1e-7;
}

export function clampSettingValue(setting: EnrichedSetting, value: number): number {
  const bounded = Math.min(setting.userMax, Math.max(setting.userMin, value));
  const snapped = setting.userMin + Math.round((bounded - setting.userMin) / setting.userStep) * setting.userStep;
  return Math.min(setting.userMax, Math.max(setting.userMin, snapped));
}

export const E6002_DESTINATION_LABELS: Record<number, string> = {
  0: "Europe (EU)",
  1: "United States (US)",
  4: "Korea",
};

/** Markets known for a destination code; 3 and legacy 4 keep their number. */
export function destinationName(model: string | undefined, destination: number): string | undefined {
  if (destination === 0) return "Europe";
  if (destination === 1) return "United States";
  if (isModernModel(model) && destination === 2) return "Japan";
  if (isModernModel(model) && destination === 5) return "US Class 3";
  return undefined;
}

// Keep these ranges aligned with the destination validation in src/settings.rs.
export function destinationSpeedRange(model: string | undefined, destination: number): { min: number; max: number } | undefined {
  if (["e6000", "e6001", "e6002-pre33", "e6002", "e8000", "e8000-pre41"].includes(model ?? "")) return undefined;
  const modern = isModernModel(model);
  if (destination === 1) return { min: 19, max: 32 };
  if (destination === 0 || destination === 3 || (!modern && destination === 4)) {
    return { min: 15, max: 25 };
  }
  if (modern && destination === 2) return { min: 14, max: 24 };
  if (modern && destination === 5) return { min: 19, max: 45 };
  return undefined;
}

// Keep aligned with modern_torque_levels and validate_modern_torque in src/settings.rs.
/**
 * Peak-torque values an EP600/EP801 accepts for a mode; undefined where any Nm
 * value is allowed, and empty for OEM bounds without a verified vendor table,
 * whose torque writes the core refuses.
 */
export function modernTorqueLevels(
  model: string | undefined,
  mode: "eco" | "trail" | "boost",
  minimum: number,
  maximum: number,
): number[] | undefined {
  if (!isModernModel(model)) return undefined;
  const levels = minimum === 20 && maximum === 85
    ? [20, 27, 34, 42, 49, 56, 63, 70, 78, 85]
    : minimum === 20 && maximum === 50
      ? [20, 24, 27, 30, 33, 36, 40, 43, 46, 50]
      : [];
  return mode === "eco" ? levels.slice(0, 8) : mode === "boost" ? levels.slice(2) : levels;
}

export type ModernTorqueResolution =
  | { kind: "unconstrained" }
  | { kind: "levels"; levels: number[]; minimum: number; maximum: number }
  | { kind: "disabled"; reason: string; minimum?: number; maximum?: number };

/** Parse the `constraints` object returned by `settings read` or `query_torque_bounds`. */
export function parseModernTorqueBounds(raw: unknown): ModernTorqueBounds | null {
  if (!raw || typeof raw !== "object") return null;
  const record = raw as Record<string, unknown>;
  const min = Number(record.torque_minimum ?? record.torqueMinimum);
  const max = Number(record.torque_maximum ?? record.torqueMaximum);
  if (!Number.isFinite(min) || !Number.isFinite(max)) return null;
  const numArr = (value: unknown): number[] | null =>
    Array.isArray(value) && value.every((entry) => typeof entry === "number" && Number.isFinite(entry))
      ? value
      : null;
  return {
    torqueMinimum: min,
    torqueMaximum: max,
    verified: Boolean(record.verified),
    levels: numArr(record.levels),
    eco: numArr(record.eco),
    trail: numArr(record.trail),
    boost: numArr(record.boost),
    reason: typeof record.reason === "string" ? record.reason : null,
  };
}

/**
 * Resolve editable torque levels for a profile mode without silently falling back to 20–85 Nm.
 * On modern motors (EP600, EP801, EP500), unverified or missing live 17/1C bounds disable torque
 * editing rather than presenting an unverified or mismatched torque scale.
 */
export function resolveModernTorqueMode(
  model: string | undefined,
  mode: "eco" | "trail" | "boost",
  torqueBounds: ModernTorqueBounds | null | undefined,
  liveValues?: Record<string, { value: number | string | null } | undefined>,
): ModernTorqueResolution {
  if (!isModernModel(model)) return { kind: "unconstrained" };

  if (torqueBounds) {
    const levels = torqueBounds[mode] ?? modernTorqueLevels(model, mode, torqueBounds.torqueMinimum, torqueBounds.torqueMaximum);
    if (torqueBounds.verified && levels && levels.length > 0) {
      return {
        kind: "levels",
        levels,
        minimum: torqueBounds.torqueMinimum,
        maximum: torqueBounds.torqueMaximum,
      };
    }
    return {
      kind: "disabled",
      minimum: torqueBounds.torqueMinimum,
      maximum: torqueBounds.torqueMaximum,
      reason: torqueBounds.reason
        || `Torque editing is disabled: motor reports ${torqueBounds.torqueMinimum}–${torqueBounds.torqueMaximum} Nm, which does not have a verified level table yet.`,
    };
  }

  // Graceful fallback when running against mock/older WASM where live torque-minimum/maximum were supplied directly.
  const minRaw = liveValues?.["torque-minimum"]?.value;
  const maxRaw = liveValues?.["torque-maximum"]?.value;
  const min = minRaw === null || minRaw === undefined || minRaw === "" ? NaN : Number(minRaw);
  const max = maxRaw === null || maxRaw === undefined || maxRaw === "" ? NaN : Number(maxRaw);
  if (Number.isFinite(min) && Number.isFinite(max)) {
    const levels = modernTorqueLevels(model, mode, min, max);
    if (levels && levels.length > 0) {
      return { kind: "levels", levels, minimum: min, maximum: max };
    }
    return {
      kind: "disabled",
      minimum: min,
      maximum: max,
      reason: `Torque editing is disabled: motor reports ${min}–${max} Nm, which does not have a verified level table yet.`,
    };
  }

  return {
    kind: "disabled",
    reason: "Torque editing is disabled until live motor torque bounds (17/1C) are verified.",
  };
}

export function destinationForSpeed(model: string | undefined, speed: number, preferred: number, choices?: number[]): number | undefined {
  const candidates = [preferred, 0, 1, 2, 3, 4, 5];
  return candidates.find((destination) => {
    if (choices?.length && !choices.includes(destination)) return false;
    const range = destinationSpeedRange(model, destination);
    return range && Number.isFinite(speed) && speed >= range.min && speed <= range.max;
  });
}

interface SettingAnnotation {
  label: string;
  description: string;
  section: SettingSectionId;
  displayUnit?: string;
  presets?: SettingPreset[];
  choiceLabels?: Record<number, string>;
}

const ANNOTATIONS: Record<string, SettingAnnotation> = {
  "switch-mode": {
    label: "Switch operation mode",
    description: "Switch control function: shifting or motor assist mode.",
    section: "drivetrain",
    displayUnit: "",
    choiceLabels: { 0: "Shifting", 1: "Mixed (custom A/B)", 2: "Assist" },
  },
  ...Object.fromEntries(["a", "b", "c", "s"].map((channel) => [`switch-${channel}-function`, {
    label: `Switch ${channel.toUpperCase()} function`, description: "Button assignment for this control.", section: "drivetrain",
    displayUnit: "", choiceLabels: {
      0: "Front shift up",
      1: "Front shift down",
      2: "Rear shift up",
      3: "Rear shift down",
      4: "Display screen / left",
      5: "Display mode / right",
      6: "Assist mode up",
      7: "Assist mode down",
      10: "D-Fly channel 1",
      11: "D-Fly channel 2",
      12: "D-Fly channel 3",
      13: "D-Fly channel 4",
      15: "Disabled",
    },
  }])),
  "multi-shift-speed": {
    label: "Multi-shift speed", description: "How quickly repeated shifts are made while a button is held.", section: "drivetrain", displayUnit: "",
    choiceLabels: { 0: "Off", 1: "Very slow", 2: "Slow", 3: "Normal", 4: "Fast", 5: "Very fast", 6: "Super fast" },
  },
  "synchro-shift-interval": {
    label: "Synchronized shift interval", description: "Delay between coordinated front and rear shifts.", section: "drivetrain", displayUnit: "",
    choiceLabels: { 0: "Normal", 1: "Slow", 2: "Very slow" },
  },
  ...Object.fromEntries(["up", "down"].map((direction) => [`multi-shift-limit.${direction}`, {
    label: `Multi-shift ${direction} limit`, description: "Maximum gears shifted while holding the button.", section: "drivetrain", displayUnit: "",
    choiceLabels: { 2: "2 gears", 3: "3 gears", 255: "Unlimited" },
  }])),
  "derailleur-adjustment": { label: "Current derailleur adjustment", description: "Current adjustment reported by the derailleur.", section: "drivetrain", displayUnit: "steps" },
  "derailleur-adjustment-maximum": { label: "Maximum derailleur adjustment", description: "Adjustment limit reported by the derailleur.", section: "drivetrain", displayUnit: "steps" },
  "hub-adjustment": { label: "Hub adjustment target", description: "Target adjustment position. Applying the current position also cancels a different pending target.", section: "drivetrain", displayUnit: "steps" },
  "hub-gear-count": { label: "Hub gear count", description: "Number of gears supported by the connected hub.", section: "drivetrain", displayUnit: "gears" },
  "display-beep": { label: "Display beep", description: "Audible feedback from the cycle computer.", section: "geometry", displayUnit: "", choiceLabels: { 0: "Off", 1: "On" } },
  "display-distance-unit": { label: "Distance unit", description: "Units used by the cycle computer.", section: "geometry", displayUnit: "", choiceLabels: { 0: "Kilometres", 1: "Miles" } },
  "display-language": { label: "Display language", description: "Language used by the cycle computer.", section: "geometry", displayUnit: "", choiceLabels: { 0: "English", 1: "French", 2: "German", 3: "Dutch", 4: "Italian", 5: "Spanish" } },
  "display-backlight": { label: "Display backlight", description: "Backlight behavior on the cycle computer.", section: "geometry", displayUnit: "", choiceLabels: { 0: "Off", 1: "On", 2: "Manual" } },
  "display-brightness": { label: "Display brightness", description: "Cycle-computer screen brightness.", section: "geometry", displayUnit: "%" },
  "display-time": { label: "Display time", description: "Cycle-computer clock time in minutes from midnight (0–1439). It is written when you save, so save promptly after using the current time.", section: "geometry", displayUnit: "min" },
  "wireless-mode": { label: "Wireless mode", description: "Active radios on this derailleur. ANT+ only turns Bluetooth off, so it is only offered over USB; radio off is never offered.", section: "geometry", displayUnit: "", choiceLabels: { 0: "Radio off", 1: "ANT+ only", 2: "Bluetooth only", 3: "Bluetooth & ANT+" } },
  "bluetooth-passkey": { label: "Bluetooth passkey", description: "Six-digit numeric PIN for Bluetooth pairing and authentication.", section: "geometry", displayUnit: "" },
  "tire-circumference": {
    label: "Tire Circumference",
    description: "Distance the loaded tire travels in one full wheel turn. The motor uses this measurement for speed and distance readings.",
    section: "geometry",
    displayUnit: "mm",
    presets: TIRE_PRESETS,
  },
  "destination": {
    label: "Market Region",
    description: "Selects the market specification and its maximum assist speed. Choose the region that applies where you ride.",
    section: "geometry",
    displayUnit: "",
  },
  "speed-limit": {
    label: "Assist Speed Limit",
    description: "Speed above which the motor stops helping. It does not limit how fast you can pedal or coast.",
    section: "geometry",
    displayUnit: "km/h",
    presets: [
      { label: "20 km/h", value: 20 },
      { label: "25 km/h (EU)", value: 25 },
      { label: "32 km/h (US Cl.1)", value: 32 },
    ],
  },
  "mounting-angle": {
    label: "Motor Mounting Angle",
    description: "Angle at which the motor is installed in the frame. Use the bike manufacturer's installation specification.",
    section: "geometry",
    displayUnit: "deg",
  },
  "display-speed-adjustment": {
    label: "Speedometer Calibration",
    description: "Percentage correction applied to the speedometer reading. This is separate from tire circumference and the assist speed limit.",
    section: "geometry",
    displayUnit: "0.1%",
  },
  "lamp": {
    label: "Wired Light Port",
    description: "Enables the motor's power connection for wired lights. Auto is available only on motors that report it as a supported option.",
    section: "geometry",
    displayUnit: "",
    choiceLabels: { 0: "Off", 1: "On", 2: "Auto" },
  },
  "light-output": {
    label: "Light Port Power Allocation",
    description: "Power budget reserved for a headlight and taillight connected to the motor, in watts. Match the bike's lighting specification.",
    section: "geometry",
    displayUnit: "0.01 W",
  },
  "lighting-time": {
    label: "Lighting Reserve",
    description: "Lighting time reserved after low battery stops motor assistance, in minutes. The motor reserves energy for the wired lights.",
    section: "geometry",
    displayUnit: "min",
  },
  "walk-assist": {
    label: "Walk Assist",
    description: "Allows motor support while you walk beside the bike and hold its walk-assist control. This does not set the normal riding assistance level.",
    section: "geometry",
    displayUnit: "",
    choiceLabels: { 0: "Disabled", 2: "Enabled" },
  },
  "assist-pattern": {
    label: "Active Assist Profile",
    description: "Which of the two assist profiles the motor rides with. Each profile keeps its own torque, assist character and start response.",
    section: "profiles",
    displayUnit: "",
    choiceLabels: { 5: "Profile 1", 6: "Profile 2" },
  },
  "boost-level": {
    label: "Boost Assist Level",
    description: "Assistance output level for Boost mode.",
    section: "profiles",
    displayUnit: "",
    choiceLabels: { 0: "Low", 1: "Medium", 2: "High" },
  },
  "trail-level": {
    label: "Trail Assist Level",
    description: "Assistance output level for Trail mode.",
    section: "profiles",
    displayUnit: "",
    choiceLabels: { 0: "Low", 1: "Medium", 2: "High" },
  },
  "torque-minimum": {
    label: "Minimum Profile Torque",
    description: "Factory lower bound for the peak torque you can select in an assist profile. Torque is the motor's turning force, measured in newton-metres.",
    section: "oem",
    displayUnit: "Nm",
  },
  "torque-maximum": {
    label: "Maximum Profile Torque",
    description: "Factory upper bound for the peak torque you can select in an assist profile. Each mode's torque setting must stay within this limit.",
    section: "oem",
    displayUnit: "Nm",
  },
  "shifting-system": {
    label: "Shifting System",
    description: "Identifies the mechanical or Di2 gear system installed on the bike. Select the system actually fitted so motor and shifting functions agree.",
    section: "drivetrain",
    displayUnit: "",
    choiceLabels: {
      0: "Mechanical",
      1: "Di2 IGH",
      2: "Di2 Derailleur",
      3: "Di2 Auto IGH",
      4: "Di2 LinkGlide",
      5: "Di2 Auto",
    },
  },
  "rear-max-gear": {
    label: "Rear Gears",
    description: "Number of available rear gears: sprockets on a cassette or gears inside the hub. Match the installed drivetrain.",
    section: "drivetrain",
    displayUnit: "gears",
  },
  "front-teeth": {
    label: "Front Chainring",
    description: "Number of teeth on the front chainring. This describes the gearing fitted to the bike.",
    section: "drivetrain",
    displayUnit: "T",
  },
  "rear-teeth": {
    label: "Smallest Rear Cog",
    description: "Number of teeth on the smallest rear sprocket. Use the tooth count of the installed cassette.",
    section: "drivetrain",
    displayUnit: "T",
  },
  "rear-teeth-pattern": {
    label: "Cassette Progression Pattern",
    description: "Identifies the cassette's sequence of sprocket sizes. The numbered patterns are Shimano drivetrain options, not tooth counts.",
    section: "drivetrain",
    displayUnit: "",
  },
  "auto-gear-mode": {
    label: "Automatic Shifting Mode",
    description: "Selects whether a compatible electronic drivetrain starts in manual or automatic shifting mode.",
    section: "drivetrain",
    displayUnit: "",
    choiceLabels: { 0: "Manual", 1: "Auto" },
  },
  "auto-gear-cadence": {
    label: "Auto-Shift Target Cadence",
    description: "Pedaling rate that compatible Di2 automatic shifting aims to maintain, in crank revolutions per minute.",
    section: "drivetrain",
    displayUnit: "rpm",
  },
  "shifting-advice": {
    label: "Shift Timing Indicator",
    description: "Shows suggested gear changes on a compatible cycle computer. The prompts advise you when to shift; they do not shift the gears.",
    section: "drivetrain",
    displayUnit: "",
    choiceLabels: { 0: "Off", 1: "On" },
  },
  "start-mode": {
    label: "Start Gear After Stopping",
    description: "Gear a compatible Di2 system selects after you stop, ready for the next start. Off leaves the current gear selected.",
    section: "drivetrain",
    displayUnit: "gear",
  },
  "shift-limit-up": {
    label: "Multi-Shift Upshift Limit",
    description: "Maximum number of gear changes made while you hold the upshift switch. No Limit allows shifting to continue through the available gears.",
    section: "drivetrain",
    displayUnit: "",
    choiceLabels: { 2: "2 Gears", 3: "3 Gears", 255: "No Limit" },
  },
  "shift-limit-down": {
    label: "Multi-Shift Downshift Limit",
    description: "Maximum number of gear changes made while you hold the downshift switch. No Limit allows shifting to continue through the available gears.",
    section: "drivetrain",
    displayUnit: "",
    choiceLabels: { 2: "2 Gears", 3: "3 Gears", 255: "No Limit" },
  },
  "maintenance-alert": {
    label: "Service Reminder",
    description: "Enables the service reminder on the cycle computer. Its distance and date settings determine when the reminder is due.",
    section: "maintenance",
    displayUnit: "",
    choiceLabels: { 0: "Disabled", 1: "Enabled" },
  },
  "maintenance-distance": {
    label: "Distance Until Service",
    description: "Distance to the next service reminder, in kilometres. This sets a reminder; it does not perform or record a service.",
    section: "maintenance",
    displayUnit: "km",
  },
  "maintenance-date": {
    label: "Scheduled Service Date",
    description: "Date for the next service reminder. Enter YYYY-MM-DD, or unset to clear the scheduled date.",
    section: "maintenance",
    displayUnit: "",
  },
  "maintenance-year": {
    label: "Service Year",
    description: "Calendar year for the next service reminder. It forms the scheduled date together with the service month and day.",
    section: "maintenance",
    displayUnit: "",
  },
  "maintenance-month": {
    label: "Service Month",
    description: "Month for the next service reminder, from 1 for January to 12 for December. It is part of the scheduled service date.",
    section: "maintenance",
    displayUnit: "mo",
  },
  "maintenance-day": {
    label: "Service Day",
    description: "Day of the month for the next service reminder. Combine it with the service month and year to form a valid date.",
    section: "maintenance",
    displayUnit: "day",
  },
};

const GEOMETRY_SORT_ORDER = [
  "tire-circumference",
  "destination",
  "speed-limit",
  "mounting-angle",
  "display-speed-adjustment",
  "lamp",
  "light-output",
  "lighting-time",
  "walk-assist",
];

function formatProfileSetting(name: string): {
  label: string;
  description: string;
  section: SettingSectionId;
  displayUnit: string;
  choiceLabels?: Record<number, string>;
} | null {
  if (name === "profile1.name" || name === "profile2.name") {
    const p = name.startsWith("profile1") ? 1 : 2;
    return {
      label: `Profile ${p} Label`,
      description: `Name shown for assist profile ${p}. Use up to 10 basic Latin letters, numbers, or supported punctuation.`,
      section: "profiles",
      displayUnit: "",
    };
  }

  const displayMatch = name.match(/^profile([12])\.display(-oem)?$/);
  if (displayMatch) {
    const p = displayMatch[1];
    const isOem = !!displayMatch[2];
    return {
      label: `Profile ${p} Mode Names${isOem ? " (OEM)" : ""}`,
      description: isOem ? "Factory setting for the assist-mode names available on the cycle computer. This changes the labels, not the mode's torque or response." : "Names used for the assist modes on the cycle computer. This changes the labels, not the mode's torque or response.",
      section: isOem ? "oem" : "profiles",
      displayUnit: "",
      choiceLabels: { 0: "Eco / Normal / High", 1: "Eco / Trail / Boost" },
    };
  }

  const modeMatch = name.match(/^profile([12])\.(eco|trail|boost)\.(torque|character|start)(-oem)?$/);
  if (modeMatch) {
    const [, p, mode, field, oemSuffix] = modeMatch;
    const isOem = !!oemSuffix;
    const modeTitle = mode.charAt(0).toUpperCase() + mode.slice(1);
    const fieldMap: Record<string, { title: string; desc: string; unit: string }> = {
      torque: {
        title: "Peak Torque",
        desc: `Maximum turning force the motor may provide in ${modeTitle} mode, measured in newton-metres. Actual support also depends on your pedaling and the assist character.`,
        unit: "Nm",
      },
      character: {
        title: "Assist Character",
        desc: `How much assistance the motor provides for your pedaling effort in ${modeTitle} mode. This adjusts the support response within the mode's torque limit.`,
        unit: "lvl",
      },
      start: {
        title: "Start Response",
        desc: `Controls how quickly assistance builds when you start pedaling in ${modeTitle} mode. It affects the initial response rather than the mode's maximum torque.`,
        unit: "lvl",
      },
    };
    const f = fieldMap[field];
    return {
      label: `Profile ${p} ${modeTitle} ${f.title}${isOem ? " (OEM)" : ""}`,
      description: isOem ? `Factory setting for ${modeTitle} ${f.title.toLowerCase()}. ${f.desc}` : f.desc,
      section: isOem ? "oem" : "profiles",
      displayUnit: f.unit,
    };
  }

  const maxPowerMatch = name.match(/^max-power\.(eco|trail|boost)$/);
  if (maxPowerMatch) {
    const mode = maxPowerMatch[1];
    const modeTitle = mode.charAt(0).toUpperCase() + mode.slice(1);
    return {
      label: `${modeTitle} Maximum Electrical Power`,
      description: `Factory limit for electrical power supplied to the motor in ${modeTitle} mode, in watts. This is separate from the mode's torque limit.`,
      section: "oem",
      displayUnit: "W",
    };
  }

  return null;
}

/** Known presentation metadata is also available when inspecting backups without a live schema. */
export function settingAnnotation(name: string): SettingAnnotation | null {
  return ANNOTATIONS[name] ?? formatProfileSetting(name);
}

function enrichSetting(
  spec: SettingSpec,
  modelSlug: SettingsModel = "ep800-crg",
): EnrichedSetting {
  const scale = spec.wire_units_per_input || 1.0;
  const userMin = spec.min_raw / scale;
  const userMax = spec.max_raw / scale;
  const userStep = spec.step_raw / scale;

  const explicit = ANNOTATIONS[spec.name];
  const profileMeta = formatProfileSetting(spec.name);

  let section: SettingSectionId = "geometry";
  let label = spec.name;
  const words = spec.name.replace(/[.-]/g, " ");
  let description = spec.read_only
    ? `Current ${words} reported by the connected component.`
    : `Vendor-specific ${words} setting. Refer to this component's documentation for its effect.`;
  let displayUnit = spec.unit === "enum" || spec.unit === "bool" || spec.unit === "raw index" ? "" : spec.unit;
  let choiceLabels: Record<number, string> | null = null;
  let presets: SettingPreset[] | null = null;

  if (explicit) {
    section = explicit.section;
    label = explicit.label;
    description = explicit.description;
    if (explicit.displayUnit !== undefined) displayUnit = explicit.displayUnit;
    if (explicit.choiceLabels) choiceLabels = explicit.choiceLabels;
    if (explicit.presets) presets = explicit.presets;
  } else if (profileMeta) {
    section = profileMeta.section;
    label = profileMeta.label;
    description = profileMeta.description;
    displayUnit = profileMeta.displayUnit;
    if (profileMeta.choiceLabels) choiceLabels = profileMeta.choiceLabels;
  } else if (spec.oem) {
    section = "oem";
  }

  if (spec.name === "destination") {
    if (modelSlug === "e8000") {
      description = "Region-based assist-speed selection: Europe uses a nominal 25 km/h limit and the United States 32 km/h. This motor has no implemented independent speed control. Choose the region that applies where the bike is ridden.";
      choiceLabels = { 0: "Europe · 25 km/h", 1: "United States · 32 km/h" };
      label = "Region & assist speed";
    } else {
      if (modelSlug === "e6002") description = "Motor market selection. Choose the region that applies where the bike is ridden.";
      // E6002 exposes verified markets without a separate speed-limit setting.
      // Other motors show the maximum of the range enforced by the core, as the CLI prints it.
      choiceLabels = Object.fromEntries(spec.choices.flatMap((choice) => {
        if (modelSlug === "e6002") return E6002_DESTINATION_LABELS[choice] ? [[choice, E6002_DESTINATION_LABELS[choice]]] : [];
        const range = destinationSpeedRange(modelSlug, choice);
        const name = destinationName(modelSlug, choice) ?? `Region ${choice}`;
        return range ? [[choice, `${name} · max ${range.max} km/h`]] : [];
      }));
    }
  }

  if (spec.name === "assist-pattern") {
    if (modelSlug === "e6100") {
      label = "Assist Pattern";
      description = "Selects between smooth, gradual assist ramp-up (Comfort) or responsive, higher initial torque delivery (Sportive).";
      choiceLabels = { 0: "Comfort", 1: "Sportive" };
    } else if (modelSlug === "e8000" || modelSlug === "e7000") {
      label = "Assist Mode Preset";
      description = "Selects a riding characteristic preset or custom assist tuning for Boost and Trail modes.";
      choiceLabels = { 2: "Dynamic", 3: "Explorer", 4: "Custom" };
    }
  }

  if (!choiceLabels && (spec.unit === "bool" || (spec.min_raw === 0 && spec.max_raw === 1 && spec.step_raw === 1 && spec.value_type === "number" && !spec.name.includes("display")))) {
    choiceLabels = { 0: "Off", 1: "On" };
  }

  return {
    ...spec,
    section,
    label,
    description,
    displayUnit,
    userMin,
    userMax,
    userStep,
    choiceLabels,
    presets,
  };
}

export function enrichSchema(
  specs: SettingSpec[],
  modelSlug: SettingsModel = "ep800-crg",
): EnrichedSetting[] {
  const enriched = specs.map((s) => enrichSetting(s, modelSlug));
  return enriched.sort((a, b) => {
    if (a.section === "geometry" && b.section === "geometry") {
      const ia = GEOMETRY_SORT_ORDER.indexOf(a.name);
      const ib = GEOMETRY_SORT_ORDER.indexOf(b.name);
      if (ia !== -1 && ib !== -1) return ia - ib;
      if (ia !== -1) return -1;
      if (ib !== -1) return 1;
    }
    return 0;
  });
}
