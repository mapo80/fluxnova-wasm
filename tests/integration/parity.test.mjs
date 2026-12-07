// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// Parity: every scenario must produce exactly the same trace on the JVM and in WebAssembly.
import { test } from "node:test";
import assert from "node:assert/strict";
import { api, jvmEngine, loadXml, normalize, wasmEngine } from "./backends.mjs";
import { runScenarios } from "./scenarios.mjs";

test("JVM and WebAssembly produce identical traces", async (t) => {
  const { ParseError } = await api();
  const jvm = await jvmEngine();
  let onJvm;
  try {
    onJvm = await runScenarios(jvm, loadXml, { ParseError });
  } finally {
    jvm.close();
  }
  const wasm = await wasmEngine();
  const onWasm = await runScenarios(wasm, loadXml, { ParseError });
  for (let i = 0; i < onJvm.length; i++) {
    await t.test(onJvm[i].name, () => {
      assert.deepEqual(onJvm[i].failures, [], "JVM failures: " + onJvm[i].failures.join("; "));
      assert.deepEqual(normalize(onWasm[i].trace), normalize(onJvm[i].trace));
    });
  }
});
