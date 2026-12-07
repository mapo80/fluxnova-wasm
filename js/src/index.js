// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// fluxnova-wasm: the Fluxnova BPMN engine compiled to WebAssembly.
//
//   import { createEngine } from "fluxnova-wasm";
//   const engine = await createEngine();
//   await engine.deploy(xml);
//   const state = await engine.startProcess("order", { amount: 1500 });

import { Engine, FluxnovaError, ParseError } from "./engine.js";
import { startRuntime } from "./runtime.js";

export { Engine, FluxnovaError, ParseError };

/**
 * Starts the engine in the current thread (Node main thread, browser page or inside your own worker).
 * One engine per JavaScript realm; calls are synchronous inside, the API is asynchronous for uniformity.
 */
export async function createEngine(options = {}) {
  const call = await startRuntime(options);
  const engine = new Engine(async (request) => JSON.parse(call(JSON.stringify(request))));
  await applyEngineOptions(engine, options);
  return engine;
}

async function applyEngineOptions(engine, { history, enforceHistoryTimeToLive, bpmnOnly } = {}) {
  if (history !== undefined || enforceHistoryTimeToLive !== undefined || bpmnOnly !== undefined) {
    await engine.configure({ history, enforceHistoryTimeToLive, bpmnOnly });
  }
}

/**
 * Starts the engine in a dedicated worker (a Web Worker in browsers, a worker thread in Node), so engine work never
 * blocks the page. Each call creates an independent engine.
 */
export async function createWorkerEngine(options = {}) {
  const workerUrl = options.workerUrl ? new URL(options.workerUrl, import.meta.url) : new URL("./worker.js", import.meta.url);
  const pending = new Map();
  let next = 0;
  let post;
  let terminate;
  const started = new Promise((resolve, reject) => {
    const onMessage = (data) => {
      if (data.type === "ready") {
        resolve(data);
      } else if (data.type === "error") {
        reject(new FluxnovaError({ type: "StartupError", message: data.message }));
      } else if (pending.has(data.id)) {
        pending.get(data.id)(data.envelope);
        pending.delete(data.id);
      }
    };
    const init = { type: "init", options: { baseUrl: options.baseUrl ? String(new URL(options.baseUrl, import.meta.url)) : undefined } };
    if (typeof process !== "undefined" && process.versions?.node && typeof Worker === "undefined") {
      import("node:worker_threads").then(({ Worker: NodeWorker }) => {
        const w = new NodeWorker(workerUrl);
        w.on("message", onMessage);
        w.on("error", (e) => reject(e));
        post = (m) => w.postMessage(m);
        terminate = () => w.terminate();
        post(init);
      }, reject);
    } else {
      const w = new Worker(workerUrl, { type: "module" });
      w.onmessage = (e) => onMessage(e.data);
      w.onerror = (e) => reject(new FluxnovaError({ type: "StartupError", message: e.message || "worker failed" }));
      post = (m) => w.postMessage(m);
      terminate = () => w.terminate();
      post(init);
    }
  });
  const info = await started;
  const engine = new Engine(
    (request) => new Promise((resolve) => {
      const id = ++next;
      pending.set(id, resolve);
      post({ type: "request", id, request });
    }),
    () => terminate(),
  );
  engine.startupMs = info.startupMs;
  await applyEngineOptions(engine, options);
  return engine;
}
