import { configure } from "./host.js";
import init, * as wasm from "./pkg/cranklink.js";
let initialized = false;
self.onmessage = async (event) => {
  const message = event.data;
  if (message.type === "init") {
    try {
      configure(message.shared);
      await init();
      initialized = true;
      postMessage({ type: "ready" });
    } catch (error) {
      postMessage({ type: "fatal", error: String(error) });
    }
    return;
  }
  if (message.type === "run" && initialized) {
    try {
      if (typeof wasm.run_structured === "function") {
        const raw = wasm.run_structured(JSON.stringify(message.args));
        let parsed = null;
        try {
          parsed = JSON.parse(raw);
        } catch {}
        const code = typeof parsed?.code === "number" ? parsed.code : parsed?.ok ? 0 : 1;
        postMessage({
          type: "done",
          code,
          error: typeof parsed?.error === "string" ? parsed.error : null,
          uncertainOutcome: Boolean(parsed?.uncertain_outcome),
        });
      } else {
        const code = wasm.run(JSON.stringify(message.args));
        postMessage({ type: "done", code });
      }
    } catch (error) {
      postMessage({
        type: "fatal",
        error: `WASM trapped: ${error}. An active device operation may be uncertain; preserve the journal.`,
      });
    }
  }
  if (message.type === "query-torque-bounds" && initialized) {
    try {
      if (typeof wasm.query_torque_bounds === "function") {
        const raw = wasm.query_torque_bounds(message.modelSlug, message.slot ?? undefined);
        postMessage({ type: "query-result", id: message.id, raw });
      } else {
        postMessage({
          type: "query-result",
          id: message.id,
          raw: JSON.stringify({ ok: false, error: "query_torque_bounds unavailable" }),
        });
      }
    } catch (error) {
      postMessage({
        type: "query-result",
        id: message.id,
        raw: JSON.stringify({ ok: false, error: String(error) }),
      });
    }
  }
  if (message.type === "query-domain" && initialized) {
    try {
      if (typeof wasm.query_domain_json === "function") {
        const raw = wasm.query_domain_json(JSON.stringify(message.request));
        postMessage({ type: "query-result", id: message.id, raw });
      } else {
        postMessage({
          type: "query-result",
          id: message.id,
          raw: JSON.stringify({ ok: false, error: "query_domain_json unavailable" }),
        });
      }
    } catch (error) {
      postMessage({
        type: "query-result",
        id: message.id,
        raw: JSON.stringify({ ok: false, error: String(error) }),
      });
    }
  }
  if (message.type === "ble-disconnect" && initialized) {
    try {
      postMessage({ type: "ble-disconnected", code: wasm.disconnect_ble() });
    } catch (error) {
      // A trap does not unwind; the instance's state is undefined from here on.
      postMessage({
        type: "ble-disconnected",
        code: 1,
        trapped: true,
        error: `WASM trapped during Bluetooth cleanup: ${error}. Reload before another command and check the bike.`,
      });
    }
  }
};
