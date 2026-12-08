/**
 * AllSettingsList.tsx - Every setting the active component reports, with a generic editor.
 */

import { useEffect, useId, useState } from "react";
import { Button, Card, Chip, Input, NumberField, TextField } from "@heroui/react";
import { RotateCcw } from "lucide-react";
import { OptionSelect } from "../ui/OptionSelect.tsx";
import type { EnrichedSetting, InstrumentState } from "../../types.ts";
import { matchesQuery, useSearchQuery, useSetting } from "./SettingRow.tsx";
import { offeredChoices, settingDisplayRange, settingDisplayUnit } from "../../domain/settingFormat.ts";
import { resolveModernTorqueMode } from "../../domain/schema.ts";

interface AllSettingsListProps {
  state: InstrumentState;
  /** Restrict to these names; defaults to every setting with a live value or schema entry. */
  names?: string[];
  title: string;
  description?: string;
  "data-testid"?: string;
}

export function AllSettingsList({ state, names, title, description, "data-testid": testId }: AllSettingsListProps) {
  const query = useSearchQuery();
  const all = names ?? allSettingNames(state);
  const visible = all.filter((name) => {
    const spec = state.schema.find((setting) => setting.name === name);
    return matchesQuery(query, name, spec?.label, spec?.description);
  });
  if (visible.length === 0) return null;

  return (
    <Card className="p-0 gap-0 overflow-hidden" data-testid={testId}>
      <Card.Header className="flex flex-row flex-wrap items-baseline justify-between gap-2 px-4 pt-4 pb-3 sm:px-5 border-b border-separator">
        <div>
          <Card.Title className="text-base font-bold">{title}</Card.Title>
          {description && <Card.Description className="text-xs mt-0.5">{description}</Card.Description>}
        </div>
        <span className="text-xs text-muted">{visible.length} setting{visible.length === 1 ? "" : "s"}</span>
      </Card.Header>
      <Card.Content>
        <ul className="flex flex-col divide-y divide-separator">
          {visible.map((name) => (
            <SettingListItem key={name} name={name} state={state} />
          ))}
        </ul>
      </Card.Content>
    </Card>
  );
}

export function allSettingNames(state: InstrumentState): string[] {
  const names = new Set(state.schema.map((setting) => setting.name));
  for (const name of Object.keys(state.liveValues)) names.add(name);
  for (const name of Object.keys(state.unavailableValues)) names.add(name);
  return [...names];
}

function SettingListItem({ name, state }: { name: string; state: InstrumentState }) {
  const setting = useSetting(name);
  const descriptionId = useId();
  const torqueMatch = name.match(/^profile[12]\.(eco|trail|boost)\.torque(?:-oem)?$/);
  const torque = torqueMatch
    ? resolveModernTorqueMode(state.identity?.modelSlug, torqueMatch[1] as "eco" | "trail" | "boost", state.torqueBounds, state.liveValues)
    : null;
  return (
    <li
      className="grid grid-cols-1 sm:grid-cols-[minmax(0,1fr)_14rem] items-center gap-x-4 gap-y-2 px-4 py-3 sm:px-5"
      data-setting-row={name}
      data-testid={`setting-item-${name}`}
    >
      <div className="min-w-0">
        <p className="text-sm font-medium text-stone-900">{setting.label}</p>
        {setting.spec?.description && <p id={descriptionId} className="text-xs text-muted mt-0.5">{setting.spec.description}</p>}
        <p className="text-[11px] font-mono text-stone-500 [overflow-wrap:anywhere]">
          {name}
          {setting.unavailable ? (
            <span className="ml-2 text-amber-800">Unavailable: {setting.unavailable}</span>
          ) : (
            <>
              <span className="ml-2">Live: {setting.format(setting.live)}</span>
              {setting.isStaged && (
                <>
                  <span className="ml-2 font-semibold text-amber-800">Staged: {setting.format(setting.value)}</span>
                  <Button variant="ghost" size="sm" onPress={setting.revert} aria-label={`Undo change to ${setting.label}`} className="ml-1 font-sans">
                    <RotateCcw size={12} aria-hidden="true" />
                    Undo
                  </Button>
                </>
              )}
            </>
          )}
        </p>
        {torque?.kind === "disabled" && (
          <p className="text-xs text-amber-800 mt-1" data-testid={`torque-disabled-${name}`}>{torque.reason}</p>
        )}
      </div>
      {setting.isReadOnly ? (
        <Chip variant="soft" size="sm" data-testid={`readonly-${name}`} className="justify-self-start sm:justify-self-end">Read only</Chip>
      ) : torque?.kind === "disabled" ? (
        <Chip variant="soft" size="sm" color="warning" className="justify-self-start sm:justify-self-end">Unverified bounds</Chip>
      ) : !setting.unavailable && setting.spec ? (
        <GenericEditor
          spec={setting.spec}
          bluetooth={state.transport === "ble"}
          discreteChoices={torque?.kind === "levels" ? torque.levels : undefined}
          descriptionId={setting.spec.description ? descriptionId : undefined}
        />
      ) : null}
    </li>
  );
}

function GenericEditor({ spec, bluetooth, discreteChoices, descriptionId }: { spec: EnrichedSetting; bluetooth: boolean; discreteChoices?: number[]; descriptionId?: string }) {
  const setting = useSetting(spec.name);
  const current = setting.value === null || setting.value === undefined ? "" : String(setting.value);
  const [draft, setDraft] = useState(current);
  useEffect(() => setDraft(current), [current]);

  const allChoices = discreteChoices ?? (spec.choices.length ? spec.choices : Object.keys(spec.choiceLabels ?? {}).map(Number));
  const choices = offeredChoices(spec.name, allChoices, current === "" ? null : Number(current), bluetooth);
  if (choices.length) {
    const selectedChoice = choices.some((choice) => String(choice) === current) ? current : null;
    return (
      <OptionSelect
        aria-label={setting.label}
        aria-describedby={descriptionId}
        value={selectedChoice}
        options={choices.map((choice) => ({ id: String(choice), label: setting.format(choice) }))}
        onChange={(id) => setting.stage(Number(id))}
        isDisabled={setting.isDisabled}
        data-testid={`setting-select-${spec.name}`}
      />
    );
  }

  if (spec.value_type === "number") {
    const range = settingDisplayRange(spec);
    const unit = settingDisplayUnit(spec);
    const isDisplayTime = spec.name === "display-time";
    const syncCurrentTime = () => {
      const now = new Date();
      const currentMinutes = now.getHours() * 60 + now.getMinutes();
      setting.stage(currentMinutes);
    };
    return (
      <div className="flex flex-col gap-1.5 w-full">
        <NumberField
          aria-label={unit ? `${setting.label} (${unit})` : setting.label}
          aria-describedby={descriptionId}
          value={Number.isFinite(setting.displayNumeric) ? setting.displayNumeric : NaN}
          minValue={range.min}
          maxValue={range.max}
          step={range.step}
          formatOptions={{ useGrouping: false, maximumFractionDigits: 10 }}
          onChange={(next) => Number.isFinite(next) && setting.stageDisplay(next)}
          isDisabled={setting.isDisabled}
          data-testid={`setting-input-${spec.name}`}
          fullWidth
        >
          <NumberField.Group>
            <NumberField.Input className="font-mono" />
            {unit && <span className="pr-3 text-xs text-muted" aria-hidden="true">{unit}</span>}
          </NumberField.Group>
        </NumberField>
        {isDisplayTime && (
          <div className="flex items-center justify-between gap-2">
            <span className="font-mono text-xs text-muted" data-testid="display-time-clock">
              {Number.isFinite(setting.displayNumeric) ? setting.format(setting.displayNumeric) : ""}
            </span>
            {/* The time is staged now and written on save, so save promptly. */}
            <Button
              size="sm"
              variant="tertiary"
              onPress={syncCurrentTime}
              isDisabled={setting.isDisabled}
              data-testid="sync-display-time-btn"
              className="text-xs"
            >
              Use current time
            </Button>
          </div>
        )}
      </div>
    );
  }

  // Text and date settings commit on blur or Enter, not on every keystroke.
  const commit = () => {
    const trimmed = draft.trim();
    if (trimmed !== current) setting.stage(trimmed);
  };
  return (
    <TextField aria-label={setting.label} aria-describedby={descriptionId} value={draft} onChange={setDraft} onBlur={commit} isDisabled={setting.isDisabled} fullWidth>
      <Input
        className="font-mono"
        maxLength={spec.name === "bluetooth-passkey" ? 6 : undefined}
        placeholder={spec.name === "bluetooth-passkey" ? "6-digit PIN" : undefined}
        data-testid={`setting-input-${spec.name}`}
        onKeyDown={(event) => event.key === "Enter" && !event.nativeEvent.isComposing && commit()}
      />
    </TextField>
  );
}
