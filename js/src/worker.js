// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Worker side of createWorkerEngine(): starts the engine in this worker and answers {id, request} messages.
// Works as a browser module Web Worker and as a Node worker thread.

import { startRuntime } from "./runtime.js";

const isNodeThread = typeof process !== "undefined" && process.versions?.node && typeof self === "undefined";
let call = null;

async function setup() {
  let port;
  if (isNodeThread) {
    const { parentPort } = await import("node:worker_threads");
    port = { post: (m) => parentPort.postMessage(m), on: (fn) => parentPort.on("message", fn) };
  } else {
    port = { post: (m) => self.postMessage(m), on: (fn) => { self.onmessage = (e) => fn(e.data); } };
  }
  port.on(async (message) => {
    if (message.type === "init") {
      const t0 = performance.now();
      try {
        call = await startRuntime(message.options || {});
        port.post({ type: "ready", startupMs: performance.now() - t0 });
      } catch (e) {
        port.post({ type: "error", message: String(e && (e.stack || e.message || e)) });
      }
      return;
    }
    if (message.type === "request") {
      let envelope;
      try {
        envelope = JSON.parse(call(JSON.stringify(message.request)));
      } catch (e) {
        envelope = { ok: false, error: { type: "WorkerError", message: String(e && (e.message || e)) }, durationMs: 0 };
      }
      port.post({ id: message.id, envelope });
    }
  });
}

setup();
