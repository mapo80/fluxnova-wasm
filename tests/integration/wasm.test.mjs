// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// Integration scenarios on the WebAssembly engine in Node: in this thread and in a worker thread.
import { test } from "node:test";
import assert from "node:assert/strict";
import { api, loadXml, wasmEngine, workerEngine } from "./backends.mjs";
import { runScenarios } from "./scenarios.mjs";

for (const [label, factory] of [["same thread", wasmEngine], ["worker thread", workerEngine]]) {
  test(`scenarios on wasm (${label})`, async (t) => {
    const engine = await factory();
    const { ParseError } = await api();
    try {
      const results = await runScenarios(engine, loadXml, { ParseError });
      for (const r of results) {
        await t.test(r.name, () => assert.deepEqual(r.failures, [], r.failures.join("\n")));
      }
    } finally {
      engine.close();
    }
  });
}
