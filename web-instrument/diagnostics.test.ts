import { strict as assert } from "node:assert";
import { test } from "node:test";
import { SessionController } from "./src/core/sessionController.ts";
import { formatDiagnosticReport, redactDiagnosticText, redactLogEntries } from "./src/domain/diagnostics.ts";

test("failed connection report keeps full cause, cleanup, routing and command history", () => {
  const state = new SessionController().getState();
  state.transport = "ble";
  state.phase = "error";
  state.bluetoothBike = "steps";
  state.bluetoothSystem = "steps";
  state.bluetoothMasterSeries = 0x12;
  state.failure = { kind: "connect", error: "GATT write failed (gateway PCE 03 mode 20)\nCleanup also failed: release unconfirmed" };
  state.logs = [{ id: 1, timestamp: "14:00:00", stream: "cmd", text: "cranklink> --ble-master units" }];
  const report = formatDiagnosticReport(state, { url: "https://example.test/diagnostics?token=private#secret", userAgent: "Test browser", generatedAt: "2026-10-31T14:00:00Z" });
  assert.ok(report.includes(state.failure.error));
  assert.ok(report.includes("Bluetooth override: steps"));
  assert.ok(report.includes("Master series: 0x12"));
  assert.ok(report.includes("[14:00:00] cmd: cranklink> --ble-master units"));
  assert.ok(report.includes("Page: https://example.test/diagnostics"));
  assert.ok(!report.includes("private"));
  assert.ok(!report.includes("secret"));
});

test("explicit PIN arguments are redacted from reports without removing other flags", () => {
  for (const argument of ['--passkey 123456', '--passkey=123456', '--passkey "123456"', "--passkey='123456'"]) {
    const result = redactDiagnosticText(`cranklink ${argument} --ble-master units`);
    assert.ok(!result.includes("123456"));
    assert.ok(result.includes("[redacted]"));
    assert.ok(result.includes("--ble-master units"));
  }
});

test("bike passkey values read or written as settings are redacted per log entry", () => {
  const state = new SessionController().getState();
  state.logs = [
    { id: 1, timestamp: "14:00:00", stream: "cmd", text: "cranklink> settings set bluetooth-passkey 482913" },
    { id: 2, timestamp: "14:00:01", stream: "stdout", text: '{"setting":"bluetooth-passkey","before":"135790","after":"482913","raw":"343832393133"}' },
    { id: 3, timestamp: "14:00:02", stream: "cmd", text: "cranklink> settings read bluetooth-passkey" },
    { id: 4, timestamp: "14:00:03", stream: "stdout", text: '{"value":"246810","raw":"323436383130"}' },
    { id: 5, timestamp: "14:00:04", stream: "cmd", text: "cranklink> settings read display-time" },
    { id: 6, timestamp: "14:00:05", stream: "stdout", text: '{"setting":"display-time","before":600,"serial":"123456"}' },
  ];
  const report = formatDiagnosticReport(state, { url: "https://example.test/", userAgent: "Test", generatedAt: "2026-11-02T00:00:00Z" });
  for (const secret of ["482913", "135790", "343832393133", "246810", "323436383130"]) assert.ok(!report.includes(secret), secret);
  assert.ok(report.includes("bluetooth-passkey"));
  assert.ok(report.includes('"serial":"123456"'), "entries without a passkey stay intact");

  // Rendered session log lines and per-line copy actions use redactLogEntries with the same context tracking.
  const entries = redactLogEntries(state.logs);
  assert.equal(entries.length, state.logs.length);
  for (const secret of ["482913", "135790", "343832393133", "246810", "323436383130"]) {
    assert.ok(entries.every((e) => !e.redactedText.includes(secret)), `rendered log leaked ${secret}`);
  }
  assert.ok(entries[5].redactedText.includes('"serial":"123456"'));
});
