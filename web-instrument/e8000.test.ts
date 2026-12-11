import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import { SessionController } from "./src/core/sessionController.ts";
import {
  detectMotorIdentity,
  e8000AllowsNormalBleRegulationWrites,
  e8000SettingsSupportDescription,
  normalBleRoutingLimitationDescription,
} from "./src/domain/motorIdentity.ts";
import { enrichSchema } from "./src/domain/schema.ts";
import { formatValue, unwritableValues } from "./src/domain/settingFormat.ts";
import { describeFailure, REPO_MORE_OPTIONS_URL, userFacingError } from "./src/domain/errors.ts";

const rawSchema = (model: "e8000" | "e8000-pre41") => JSON.parse(fs.readFileSync(new URL(`./schemas/${model}.json`, import.meta.url), "utf8"));

function connected(transport: "usb" | "ble", normal = false, dcasVersion = "4.6.0.0") {
  (globalThis as any).window = globalThis;
  const controller = new SessionController();
  const files = new Map<string, Uint8Array>();
  const commands: string[] = [];
  let region = 0;
  let circumference = 2100;
  let assistPattern = 2;
  let boostLevel: number | string = 2;
  let trailLevel: number | string = 0;
  const identity = { slot: 13, model_series: 0x12, model_unit: 0, model_name: "DU-E8000", settings_model: "e8000", dcas_version: dcasVersion, rx_version: "4.6.0.0", serial: "010203040506" };
  const snapshot = () => ({
    identity,
    values: {
      destination: { value: region, raw: `01${region === 0 ? "00" : "01"}ffff` },
      "tire-circumference": { value: circumference, raw: "0000" },
      "assist-pattern": { value: assistPattern, raw: `0${assistPattern}` },
      "boost-level": { value: boostLevel, raw: "032c0146f401" },
      "trail-level": { value: trailLevel, raw: "02460046f401" },
    },
    unavailable: {},
  });
  controller.attachTerminal({
    setPasskeyPrompt() {},
    status: () => ({ ready: true, busy: false, usbSelected: transport === "usb", transport }),
    files: { list: () => [...files.keys()].map((path) => ({ path })), bytes: (path) => files.get(path)!,
      import: async (path, bytes) => { files.set(path, bytes); }, initialize: async () => {} },
    run: async (line) => {
      commands.push(line);
      const print = (data: unknown) => (globalThis as any).estepsTerminalPrint(JSON.stringify(data), "stdout");
      if (line.endsWith("settings read")) print(snapshot());
      else {
        const planPath = line.match(/settings batch '([^']+)'/)?.[1];
        assert.ok(planPath, line);
        const plan = JSON.parse(new TextDecoder().decode(files.get(planPath)));
        const results = plan.map((operation: any) => {
          const name = operation.op === "restore" ? JSON.parse(new TextDecoder().decode(files.get(operation.file))).setting : operation.name;
          assert.ok(["destination", "tire-circumference", "assist-pattern", "boost-level", "trail-level"].includes(name));
          const before = name === "destination" ? region
            : name === "tire-circumference" ? circumference
            : name === "assist-pattern" ? assistPattern
            : name === "boost-level" ? boostLevel : trailLevel;
          const after = operation.op === "restore" ? JSON.parse(new TextDecoder().decode(files.get(operation.file))).before : Number(operation.value);
          if (name === "destination") region = after;
          else if (name === "tire-circumference") circumference = after;
          else if (name === "assist-pattern") assistPattern = after;
          else if (name === "boost-level") boostLevel = after;
          else trailLevel = after;
          return { setting: name, before, after };
        });
        print({ completed: results.length, results });
      }
      return { code: 0 };
    },
  });
  (controller as any).update({ phase: "ready", transport, bluetoothSystem: "steps", bluetoothMasterSeries: normal ? 0x12 : null,
    identity: { ...detectMotorIdentity(identity), slot: 13, serial: identity.serial, isMotor: true, modelSeries: 0x12, modelUnit: 0, dcasVersion, rxVersion: "4.6.0.0" },
    schema: enrichSchema(rawSchema("e8000"), "e8000"), liveValues: snapshot().values });
  return { controller, files, commands };
}

describe("E8000 region-based assist speed", () => {
  it("selects a firmware-bound schema for E8000 and E8080 without independent speed controls", () => {
    for (const name of ["DU-E8000", "DU-E8080"]) {
      for (const [version, slug] of [["4.0.99.0", "e8000-pre41"], ["4.1.0.0", "e8000"], ["4.6.0.0", "e8000"], ["4.10.0.0", "e8000"]] as const) {
        assert.equal(detectMotorIdentity({ model_series: 0x12, model_unit: 0, model_name: name, settings_model: slug, dcas_version: version }).modelSlug, slug);
        assert.equal(rawSchema(slug).some((spec: any) => spec.name === "destination"), slug === "e8000");
        assert.equal(rawSchema(slug).some((spec: any) => spec.name === "speed-limit"), false);
      }
    }
    assert.throws(() => detectMotorIdentity({ model_series: 0x12 }), /valid drive-unit firmware/);
    assert.throws(() => detectMotorIdentity({ model_series: 0x12, dcas_version: "4.0.0.0", settings_model: "e8000" }), /do not match/);
  });

  it("saves and restores the region alone over USB or a master session", async () => {
    for (const transport of ["usb", "ble"] as const) {
      const h = connected(transport);
      const region = h.controller.getState().schema.find((spec) => spec.name === "destination")!;
      assert.deepEqual(region.choiceLabels, { 0: "Europe · 25 km/h", 1: "United States · 32 km/h" });
      assert.equal(region.label, "Region & assist speed");
      h.controller.stageParameter("destination", 1);
      assert.deepEqual(h.controller.getState().stagedValues, { destination: 1 });
      await h.controller.commitStagedBatch();
      const plan = JSON.parse(new TextDecoder().decode([...h.files.values()][0]));
      assert.deepEqual(plan, [{ op: "set", name: "destination", value: "1" }]);
      assert.equal(h.controller.getState().liveValues.destination.value, 1);
      assert.ok(h.commands.every((command) => !command.includes("--ble-master=normal")));
      h.files.set("before.json", new TextEncoder().encode(JSON.stringify({ format: "cranklink-setting-backup-v1", settings_model: "e8000", serial: "010203040506", setting: "destination", before: 0 })));
      await h.controller.restoreBackupFiles(["before.json"]);
      assert.equal(h.controller.getState().liveValues.destination.value, 0);
    }
  });

  it("allows E8000 < 4.9.0 region and wheel saves/restores while retaining normal routing automatically", async () => {
    for (const name of ["destination", "tire-circumference"]) {
      const h = connected("ble", true, "4.8.0.0");
      const value = name === "destination" ? 1 : 2200;
      h.controller.stageParameter(name, value);
      await h.controller.commitStagedBatch();
      assert.equal(h.controller.getState().liveValues[name].value, value);
      h.files.set("before.json", new TextEncoder().encode(JSON.stringify({ format: "cranklink-setting-backup-v1", settings_model: "e8000", serial: "010203040506", setting: name, before: name === "destination" ? 0 : 2100 })));
      await h.controller.restoreBackupFiles(["before.json"]);
      assert.equal(h.controller.getState().liveValues[name].value, name === "destination" ? 0 : 2100);
      assert.ok(h.commands.every((command) => command.includes("--ble-master=normal")));
      assert.ok(h.commands.every((command) => !command.includes("--ble-master=master")));
      assert.ok(h.commands.filter((command) => command.includes("settings batch")).every((command) => command.includes("--backup-prefix")));
    }
  });

  it("refuses E8000 >= 4.9.0 region and wheel writes over normal BLE while permitting assist tuning and USB", async () => {
    assert.equal(e8000AllowsNormalBleRegulationWrites("4.8.0.0"), true);
    assert.equal(e8000AllowsNormalBleRegulationWrites("4.9.0.0"), false);
    assert.equal(e8000AllowsNormalBleRegulationWrites("4.10.0.0"), false);
    assert.equal(e8000AllowsNormalBleRegulationWrites(undefined), false);

    assert.match(e8000SettingsSupportDescription("e8000", "ble", "4.8.0.0")!, /saved wirelessly/);
    assert.match(e8000SettingsSupportDescription("e8000", "ble", "4.10.0.0")!, /firmware 4\.9\.0 or newer.*SM-PCE02.*assist tuning can still be saved wirelessly/i);
    assert.match(e8000SettingsSupportDescription("e8000", "usb", "4.10.0.0")!, /saved over this USB connection/);

    for (const version of ["4.9.0.0", "4.10.0.0"]) {
      const h = connected("ble", true, version);
      for (const name of ["destination", "tire-circumference"] as const) {
        h.controller.stageParameter(name, name === "destination" ? 1 : 2200);
        await assert.rejects(() => h.controller.commitStagedBatch(), /firmware 4\.9\.0 or newer.*SM-PCE02/i);
        h.controller.discardAllStaged();
      }
      assert.equal(h.commands.length, 0, "must refuse before sending any CLI write command");

      // Assist tuning still works over normal BLE on 4.10.0.0.
      h.controller.stageParameter("assist-pattern", 3);
      await h.controller.commitStagedBatch();
      assert.equal(h.controller.getState().liveValues["assist-pattern"].value, 3);
      assert.equal(h.controller.getState().liveValues["boost-level"].value, 1);
      assert.equal(h.controller.getState().liveValues["trail-level"].value, 1);
    }

    // Over USB, DU-E8000 4.10.0.0 saves destination and tire-circumference cleanly.
    const wired = connected("usb", false, "4.10.0.0");
    wired.controller.stageParameter("destination", 1);
    wired.controller.stageParameter("tire-circumference", 2248);
    await wired.controller.commitStagedBatch();
    assert.equal(wired.controller.getState().liveValues.destination.value, 1);
    assert.equal(wired.controller.getState().liveValues["tire-circumference"].value, 2248);
  });

  it("refuses master-required settings on normal routing with friendly USB PCE message", () => {
    const h = connected("ble", true, "4.6.0.0");
    assert.throws(() => (h.controller as any).requireWriteRouting("save", ["destination", "lamp"]),
      /requires a USB connection on this bike/);
    assert.throws(() => (h.controller as any).requireWriteRouting("restore", ["lighting-time"]),
      /requires a USB connection on this bike/);
    (h.controller as any).update({ identity: { ...h.controller.getState().identity!, modelSlug: "ep800-crg" } });
    assert.throws(() => (h.controller as any).requireWriteRouting("save", ["destination"]),
      /requires a USB connection on this bike/);
    assert.throws(() => (h.controller as any).requireWriteRouting("save", ["tire-circumference"]),
      /requires a USB connection on this bike/);

    // e8000-pre41 permits tire-circumference on normal routing, but blocks lamp
    (h.controller as any).update({ identity: { ...h.controller.getState().identity!, modelSlug: "e8000-pre41" } });
    assert.doesNotThrow(() => (h.controller as any).requireWriteRouting("save", ["tire-circumference"]));
    assert.throws(() => (h.controller as any).requireWriteRouting("save", ["lamp"]),
      /requires a USB connection on this bike/);
  });

  it("selects normal discovery and reads automatically when an E8000 gateway is detected", async () => {
    (globalThis as any).window = globalThis;
    const controller = new SessionController();
    const commands: string[] = [];
    const identity = { slot: 0, model_series: 0x12, model_unit: 0, model_name: "DU-E8000", settings_model: "e8000", dcas_version: "4.6.0.0", rx_version: "4.6.0.0", serial: "010203040506" };
    controller.attachTerminal({
      setPasskeyPrompt() {},
      status: () => ({ ready: true, busy: false, usbSelected: false, transport: "ble" }),
      files: { list: () => [], bytes: () => new Uint8Array(), import: async () => {}, initialize: async () => {} },
      run: async (line) => {
        commands.push(line);
        const print = (data: unknown) => (globalThis as any).estepsTerminalPrint(JSON.stringify(data), "stdout");
        if (line === "connect ble") return { code: 0 };
        if (line === "ble detect-system") print({ system: "steps", master_series: 0x12, service_started: false });
        else if (line === "--ble-master=normal units") print({ units: [{ slot: 0, model_series: 0x12, model_unit: 0, model: "DU-E8000", model_candidates: ["DU-E8000"] }] });
        else if (line.startsWith("settings schema")) print(rawSchema("e8000"));
        else {
          assert.match(line, /^--ble-master=normal --slot 0 --component 'DU-E8000' settings read$/);
          print({ identity, values: { destination: { value: 0, raw: "0100ffff" } }, unavailable: {} });
        }
        return { code: 0 };
      },
    });
    const selected = await controller.connectAndSync("ble");
    assert.ok(selected, JSON.stringify(controller.getState().failure));
    assert.equal(selected.modelSlug, "e8000");
    assert.equal(controller.getState().phase, "ready");
    assert.ok(commands.includes("--ble-master=normal units"));
    assert.ok(commands.some((line) => line.endsWith("settings read")));
    assert.ok(commands.every((line) => !line.includes("--ble-master=master")));
  });

  it("exposes legacy assist tuning controls for DU-E8000 and DU-E6100", () => {
    const e8000Schema = enrichSchema(rawSchema("e8000"), "e8000");
    const pattern8000 = e8000Schema.find((s) => s.name === "assist-pattern")!;
    assert.ok(pattern8000);
    assert.equal(pattern8000.label, "Assist Mode Preset");
    assert.deepEqual(pattern8000.choiceLabels, { 2: "Dynamic", 3: "Explorer", 4: "Custom" });

    const boost = e8000Schema.find((s) => s.name === "boost-level")!;
    assert.ok(boost);
    assert.equal(boost.label, "Boost Assist Level");
    assert.deepEqual(boost.choiceLabels, { 0: "Low", 1: "Medium", 2: "High" });

    const trail = e8000Schema.find((s) => s.name === "trail-level")!;
    assert.ok(trail);
    assert.equal(trail.label, "Trail Assist Level");
    assert.deepEqual(trail.choiceLabels, { 0: "Low", 1: "Medium", 2: "High" });

    const e6100Raw = JSON.parse(fs.readFileSync(new URL("./schemas/e6100.json", import.meta.url), "utf8"));
    const e6100Schema = enrichSchema(e6100Raw, "e6100");
    const pattern6100 = e6100Schema.find((s) => s.name === "assist-pattern")!;
    assert.ok(pattern6100);
    assert.equal(pattern6100.label, "Assist Pattern");
    assert.deepEqual(pattern6100.choiceLabels, { 0: "Comfort", 1: "Sportive" });
    assert.equal(e6100Schema.some((s) => s.name === "boost-level"), false);
  });

  it("coordinates legacy assist presets, guards unavailable levels, and displays custom ratios as restorable", () => {
    const h = connected("usb", false, "4.10.0.0");
    const state = h.controller.getState();
    (h.controller as any).update({
      liveValues: {
        ...state.liveValues,
        "assist-pattern": { value: 2, raw: "02" },
        "boost-level": { value: 2, raw: "02" },
        "trail-level": { value: 0, raw: "00" },
      },
    });

    // Staging Explorer (3) stages pattern=3, boost=1 (Med), trail=1 (Med)
    h.controller.stageParameter("assist-pattern", 3);
    assert.deepEqual(h.controller.getState().stagedValues, {
      "assist-pattern": 3,
      "boost-level": 1,
      "trail-level": 1,
    });

    // Changing Boost level to 0 auto-stages Custom (4) alongside Boost=0
    h.controller.stageParameter("boost-level", 0);
    assert.equal(h.controller.getState().stagedValues["boost-level"], 0);
    assert.equal(h.controller.getState().stagedValues["trail-level"], 1);
    assert.equal(h.controller.getState().stagedValues["assist-pattern"], 4);

    // Staging Dynamic (2) re-sets Boost=2 and Trail=0; pattern=2 matches live so pattern un-stages
    h.controller.stageParameter("assist-pattern", 2);
    assert.equal(h.controller.getState().stagedValues["boost-level"], undefined);
    assert.equal(h.controller.getState().stagedValues["trail-level"], undefined);
    assert.equal(h.controller.getState().stagedValues["assist-pattern"], undefined);

    // When boost-level and trail-level are unavailable, staging assist-pattern must not auto-stage them.
    const { "boost-level": _b, "trail-level": _t, ...withoutLevels } = h.controller.getState().liveValues;
    (h.controller as any).update({
      liveValues: withoutLevels,
      unavailableValues: {
        "boost-level": "unavailable",
        "trail-level": "unavailable",
      },
    });
    h.controller.stageParameter("assist-pattern", 3);
    assert.deepEqual(h.controller.getState().stagedValues, { "assist-pattern": 3 });
    h.controller.discardAllStaged();

    // Custom assist ratio strings ("custom (230%)", "custom (100%)") format cleanly and remain restorable.
    const schema = h.controller.getState().schema;
    const boostSpec = schema.find((s) => s.name === "boost-level")!;
    assert.equal(formatValue(boostSpec, "custom (230%)"), "custom (230%)");
    const customLive = {
      ...withoutLevels,
      "boost-level": { value: "custom (230%)", raw: "03e60046f401" },
      "trail-level": { value: "custom (100%)", raw: "02640046f401" },
    };
    assert.deepEqual(
      unwritableValues(schema, [["boost-level", "custom (230%)"], ["trail-level", "custom (100%)"]], { model: "e8000", live: customLive }),
      [],
    );
    assert.equal(
      unwritableValues(schema, [["boost-level", "custom (350%)"]], { model: "e8000", live: customLive }).length,
      1,
    );
    (h.controller as any).update({ liveValues: customLive, unavailableValues: {} });
    h.controller.stageParameter("boost-level", 2);
    assert.deepEqual(h.controller.getState().stagedValues, { "boost-level": 2, "assist-pattern": 4 });
  });

  it("explains BLE 0x003A write rejections as requiring wired SM-PCE02 without misclassifying wired USB errors", () => {
    const rawBle = "unit/gateway rejected BLE group 35 command 00: reply 0035033a00ffffc74dff";
    assert.match(userFacingError(rawBle, "ble"), /SM-PCE02/);
    const describedBle = describeFailure({ kind: "save", error: rawBle }, "ble", enrichSchema(rawSchema("e8000"), "e8000"));
    assert.match(describedBle.message, /SM-PCE02/);
    assert.equal(describedBle.outcome, "No change was written. Your staged values are kept.");

    const rawUsb = "unit rejected group 35 command 00: 0035033a000000 (status 0x003A: write permission or routing requirement not met)";
    assert.doesNotMatch(userFacingError(rawUsb, "usb"), /Bluetooth/i);
    assert.doesNotMatch(userFacingError(rawUsb, "serial"), /Bluetooth/i);
    assert.match(userFacingError(rawUsb, "usb"), /status 0x003A/i);
    const describedUsb = describeFailure({ kind: "save", error: rawUsb }, "usb", enrichSchema(rawSchema("e8000"), "e8000"));
    assert.doesNotMatch(describedUsb.message, /Bluetooth/i);
    assert.equal(describedUsb.outcome, "No change was written. Your staged values are kept.");
  });

  it("does not auto-stage assist-pattern=4 on unchanged boost/trail and cleans up preset levels on revert", () => {
    const h = connected("usb");
    // Live state is assist-pattern=2 (Dynamic), boost-level=2, trail-level=0.
    // Re-staging the unchanged live boost-level or trail-level must NOT stage assist-pattern=4.
    h.controller.stageParameter("boost-level", 2);
    assert.deepEqual(h.controller.getState().stagedValues, {});
    h.controller.stageParameter("trail-level", 0);
    assert.deepEqual(h.controller.getState().stagedValues, {});

    // Staging Explorer (3) auto-stages boost=1 and trail=1; reverting assist-pattern must clean both up.
    h.controller.stageParameter("assist-pattern", 3);
    assert.deepEqual(h.controller.getState().stagedValues, {
      "assist-pattern": 3,
      "boost-level": 1,
      "trail-level": 1,
    });
    h.controller.revertParameter("assist-pattern");
    assert.deepEqual(h.controller.getState().stagedValues, {});

    // When live is Custom (4, boost=0, trail=2), staging Dynamic (2) auto-stages boost=2 and trail=0;
    // reverting assist-pattern cleans up those auto-staged levels and restores prior explicit edits.
    (h.controller as any).update({
      liveValues: {
        ...h.controller.getState().liveValues,
        "assist-pattern": { value: 4, raw: "04" },
        "boost-level": { value: 0, raw: "03000046f401" },
        "trail-level": { value: 2, raw: "02000046f401" },
      },
    });
    h.controller.stageParameter("boost-level", 1);
    h.controller.stageParameter("assist-pattern", 2);
    assert.deepEqual(h.controller.getState().stagedValues, {
      "assist-pattern": 2,
      "boost-level": 2,
      "trail-level": 0,
    });
    h.controller.revertParameter("assist-pattern");
    assert.deepEqual(h.controller.getState().stagedValues, { "boost-level": 1 });
    h.controller.discardAllStaged();

    // Live assist-pattern=2 with non-preset custom ratios:
    // 1. Re-staging assist-pattern=2 directly must NOT auto-stage boost=2/trail=0.
    // 2. Staging assist-pattern=3 then reverting via stageParameter("assist-pattern", 2) restores empty stagedValues.
    (h.controller as any).update({
      liveValues: {
        ...h.controller.getState().liveValues,
        "assist-pattern": { value: 2, raw: "02" },
        "boost-level": { value: "custom (230%)", raw: "03e60046f401" },
        "trail-level": { value: "custom (100%)", raw: "02640046f401" },
      },
    });
    h.controller.stageParameter("assist-pattern", 2);
    assert.deepEqual(h.controller.getState().stagedValues, {});
    h.controller.stageParameter("assist-pattern", 3);
    assert.deepEqual(h.controller.getState().stagedValues, {
      "assist-pattern": 3,
      "boost-level": 1,
      "trail-level": 1,
    });
    h.controller.stageParameter("assist-pattern", 2);
    assert.deepEqual(h.controller.getState().stagedValues, {});
  });

  it("distinguishes legacy assist-pattern schemas from dual-profile torque schemas for OverviewView", () => {
    for (const model of ["e8000", "e7000", "e6100"] as const) {
      const schema = enrichSchema(JSON.parse(fs.readFileSync(new URL(`./schemas/${model}.json`, import.meta.url), "utf8")), model);
      assert.equal(schema.some((s) => s.section === "profiles"), true, `${model} has assist-pattern in profiles section`);
      assert.equal(schema.some((s) => s.name.startsWith("profile1.")), false, `${model} has no profile1.* torque settings`);
    }
    const overviewSrc = fs.readFileSync(new URL("./src/components/views/OverviewView.tsx", import.meta.url), "utf8");
    assert.match(overviewSrc, /setting\.name\.startsWith\("profile1\."\)/);
  });

  it("points limitation and error links to the coding-agent section and describes normal BLE routing limits", () => {
    assert.equal(REPO_MORE_OPTIONS_URL, "https://github.com/plainoss/cranklink#coding-agent");
    assert.match(
      normalBleRoutingLimitationDescription("ep800-crg", "ble", "steps", 0x21, "SC-E7000")!,
      /SM-PCE02/,
    );
    assert.equal(normalBleRoutingLimitationDescription("e8000", "ble", "steps", 0x12, "SC-E8000"), null);
    assert.equal(normalBleRoutingLimitationDescription("ep800-crg", "usb", "steps", 0x21, "SC-E7000"), null);
    assert.equal(normalBleRoutingLimitationDescription("ep800-crg", "ble", "steps", 0x23, "SC-EM800"), null);
  });
});

