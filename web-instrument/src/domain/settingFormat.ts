/**
 * settingFormat.ts - Operator-facing names and values for settings.
 *
 * Every place that shows a setting (rows, review, backups, overview) uses
 * these helpers so a value reads the same way everywhere.
 */

import type { EnrichedSetting } from "../types.ts";
import { destinationSpeedRange, settingAcceptsValue, settingAnnotation } from "./schema.ts";

type Value = number | string | null | undefined;

const SCALED_UNIT = /^(0\.\d+)\s*(.+)$/;
type DisplaySpec = Pick<EnrichedSetting, "name" | "displayUnit"> & Partial<Pick<EnrichedSetting, "choiceLabels" | "value_type">>;

function presentation(spec: DisplaySpec | undefined): { factor: number; offset: number; unit: string } {
  const source = spec?.displayUnit ?? "";
  const scaled = source.match(SCALED_UNIT);
  const unit = scaled?.[2] ?? source;
  return {
    factor: scaled ? Number(scaled[1]) : 1,
    offset: spec?.name === "maintenance-year" ? 2000 : 0,
    unit: unit === "percent" ? "%" : unit === "deg" || unit === "degrees" ? "°"
      : unit === "lvl" ? "level" : unit === "T" ? "teeth" : unit,
  };
}

/** Physical units at the UI boundary; schema, staging, and backups keep their canonical values. */
export function settingDisplayUnit(spec: DisplaySpec | undefined): string {
  return presentation(spec).unit;
}

export function toDisplayValue(spec: DisplaySpec | undefined, canonical: number): number {
  const { factor, offset } = presentation(spec);
  return factor === 1 && offset === 0 ? canonical : Number((canonical * factor + offset).toPrecision(15));
}

export function fromDisplayValue(spec: DisplaySpec | undefined, physical: number): number {
  const { factor, offset } = presentation(spec);
  return factor === 1 && offset === 0 ? physical : Number(((physical - offset) / factor).toPrecision(15));
}

export function settingDisplayRange(spec: EnrichedSetting | undefined): { min: number; max: number; step: number } {
  const { factor } = presentation(spec);
  return {
    min: toDisplayValue(spec, spec?.userMin ?? 0),
    max: toDisplayValue(spec, spec?.userMax ?? 100),
    step: Number(((spec?.userStep ?? 1) * factor).toPrecision(15)),
  };
}

export function settingLabel(schema: EnrichedSetting[], name: string): string {
  const label = schema.find((setting) => setting.name === name)?.label ?? settingAnnotation(name)?.label;
  if (label && label !== name) return label;
  return name
    .split(/[.-]/)
    .map((word) => word.charAt(0).toUpperCase() + word.slice(1))
    .join(" ");
}

export function formatValue(spec: DisplaySpec | undefined, value: Value): string {
  if (value === null || value === undefined || value === "") return "—";
  if (
    spec?.value_type === "string" ||
    spec?.value_type === "date" ||
    spec?.name.endsWith(".name") ||
    spec?.name === "maintenance-date" ||
    spec?.name === "bluetooth-passkey"
  )
    return String(value);
  const numeric = typeof value === "number" ? value : Number(value);
  const isNumeric = Number.isFinite(numeric) && String(value).trim() !== "";

  if (spec?.choiceLabels && isNumeric && spec.choiceLabels[numeric] !== undefined) {
    return spec.choiceLabels[numeric];
  }
  if (!isNumeric) return String(value).trim();

  const unit = settingDisplayUnit(spec);
  const physical = toDisplayValue(spec, numeric);
  if (spec?.name === "start-mode") return numeric === 0 ? "Off" : `Gear ${numeric}`;
  if (spec?.name === "display-time") {
    const hours = Math.floor(numeric / 60);
    const mins = numeric % 60;
    return `${String(hours).padStart(2, "0")}:${String(mins).padStart(2, "0")}`;
  }
  if (unit === "level") return `Level ${physical}`;
  if (unit === "°") return `${physical}°`;
  if (unit === "teeth") return `${physical}T`;
  if (unit === "%") return `${physical}%`;
  return unit ? `${physical} ${unit}` : String(physical);
}

export function formatSetting(schema: EnrichedSetting[], name: string, value: Value): string {
  const spec = schema.find((setting) => setting.name === name);
  const annotation = spec ? undefined : settingAnnotation(name);
  // A stored backup may be inspected after disconnect, when the active schema is empty.
  return formatValue(spec ?? (annotation ? { name, ...annotation, displayUnit: annotation.displayUnit ?? "" } : undefined), value);
}

/**
 * Changes that alter legal or factory limits are marked in every review.
 * The core's oem flag decides, since annotations file oem settings such as
 * tire circumference under geometry or drivetrain.
 */
export function isRegulatedSetting(spec: EnrichedSetting | undefined, name: string): boolean {
  return name === "destination" || spec?.oem === true || spec?.section === "oem";
}

/** The bike's model and live settings, which a write back is checked against. */
export interface WriteBackRegion {
  model: string | undefined;
  live: Record<string, { value: Value } | undefined>;
}

/**
 * Whether the core's destination limits (validate_destination_limit in
 * src/settings.rs) admit `value`. Only a destination with a known speed range
 * is judged.
 */
function fitsDestination(model: string | undefined, name: string, value: number, destination: number): boolean {
  if (name === "speed-limit") {
    const range = destinationSpeedRange(model, destination);
    return !range || (value >= range.min && value <= range.max);
  }
  return !name.startsWith("max-power.") || destination !== 3 || value <= 400;
}

const LEGACY_CUSTOM_ASSIST_RATIO = /^custom \((\d+)%\)$/;

/** Custom assist ratio strings returned by legacy E8000/E7000 reads are restored from raw backup bytes. */
function isRestorableCustomAssist(name: string, value: Value): boolean {
  if ((name !== "boost-level" && name !== "trail-level") || typeof value !== "string") return false;
  const match = value.trim().match(LEGACY_CUSTOM_ASSIST_RATIO);
  if (!match) return false;
  const ratio = Number(match[1]);
  return Number.isInteger(ratio) && ratio >= 0 && ratio <= 300;
}

/**
 * "Label (value)" for each value cranklink could not write back, as a restore
 * would: outside the setting's range, step or choices, or unset where the
 * setting cannot be unset. With `region`, also outside the speed and power
 * limits of the bike's destination, and a destination that a setting left
 * unchanged would exceed: the core refuses those writes too.
 */
export function unwritableEntries(
  schema: EnrichedSetting[],
  values: ReadonlyArray<readonly [string, Value]>,
  region?: WriteBackRegion,
): Array<{ name: string; label: string }> {
  const number = (value: Value) => (value === null || value === undefined || value === "" ? NaN : Number(value));
  const fits = (name: string, value: number, destination: number) =>
    !Number.isFinite(value) || !Number.isFinite(destination) || fitsDestination(region?.model, name, value, destination);
  const live = Object.entries(region?.live ?? {});
  const changedDestination = values.find(([name]) => name === "destination")?.[1];
  const destination = number(changedDestination !== undefined ? changedDestination : region?.live.destination?.value);
  const changed = new Set(values.map(([name]) => name));
  return values.flatMap(([name, value]) => {
    const spec = schema.find((setting) => setting.name === name);
    // Without a schema entry or a value read from the bike there is nothing to judge.
    if (!spec || value === undefined) return [];
    const writable = value === null || value === ""
      ? spec.nullable
      : isRestorableCustomAssist(name, value)
        || (spec.value_type !== "number" && spec.value_type !== "enum")
        || settingAcceptsValue(spec, Number(value));
    const inRegion = !region || (name === "destination"
      ? live.every(([other, entry]) => changed.has(other) || fits(other, number(entry?.value), number(value)))
      : fits(name, number(value), destination));
    return writable && inRegion ? [] : [{ name, label: `${settingLabel(schema, name)} (${formatValue(spec, value)})` }];
  });
}

export function unwritableValues(schema: EnrichedSetting[], values: ReadonlyArray<readonly [string, Value]>, region?: WriteBackRegion): string[] {
  return unwritableEntries(schema, values, region).map((entry) => entry.label);
}

/** The review's warning for current values in `unwritableValues`. */
export function unwritableNotice(values: string[]): string {
  return `cranklink cannot write back the current ${listText(values)}, so Backup & Restore cannot undo ${values.length === 1 ? "that change" : "those changes"}.`;
}

/** "A", "A and B", "A, B and C". */
export function listText(items: string[]): string {
  return items.length < 2 ? items.join("") : `${items.slice(0, -1).join(", ")} and ${items.at(-1)}`;
}

/**
 * Choices a value can hold but the core refuses as a new value: radio off,
 * a mixed switch assignment, and radio modes that end a Bluetooth session.
 * The current value stays listed so the select can still show it.
 */
export function offeredChoices(name: string, choices: number[], current: number | null, bluetooth: boolean): number[] {
  const refused = new Set<number>(
    name === "wireless-mode" ? (bluetooth ? [0, 1] : [0]) : name === "switch-mode" ? [1] : [],
  );
  return choices.filter((choice) => !refused.has(choice) || choice === current);
}
