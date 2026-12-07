// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Reflection families: every class, constructor, method, field, serializable class, resource and bundle that the engine
// reaches by reflection (computed from the engine's code on the JVM by `Cli reflection-inventory`) must behave the same
// in WebAssembly as on the JVM. The `probeReflection` operation performs the engine's reflective operation on each one
// and reports what it saw; a registration missing from the image's metadata shows up as a difference.
import { test } from "node:test";
import assert from "node:assert/strict";
import { jvmCli, jvmEngine, wasmEngine } from "./backends.mjs";

/** Object variable values the engine writes with Java serialization (expression results, lists, maps). */
const SAMPLES = ["text", "integer", "long", "double", "boolean", "date", "list", "map", "variables"];

test("the reflection families behave the same in WebAssembly as on the JVM", async (t) => {
  const inventory = JSON.parse(jvmCli("reflection-inventory"));
  const jvm = await jvmEngine();
  let onJvm;
  try {
    onJvm = await jvm.request("probeReflection", { inventory, roundTrip: SAMPLES });
  } finally {
    jvm.close();
  }
  const wasm = await wasmEngine();
  const onWasm = await wasm.request("probeReflection", { inventory, roundTrip: SAMPLES });
  for (const family of Object.keys(inventory)) {
    await t.test(`${family} (${inventory[family].length})`, async () => {
      const differing = inventory[family].filter((type) => onJvm[family][type] !== onWasm[family][type]);
      if (differing.length > 0) {
        // the signatures of the first differences, to say what is missing
        const subset = { [family]: differing.slice(0, 5) };
        const jvmDetails = (await (async () => {
          const j = await jvmEngine();
          try { return await j.request("probeReflection", { inventory: subset, details: true }); } finally { j.close(); }
        })())[family];
        const wasmDetails = (await wasm.request("probeReflection", { inventory: subset, details: true }))[family];
        const report = subset[family].map((type) => {
          const missing = jvmDetails[type].filter((line) => !wasmDetails[type].includes(line));
          const extra = wasmDetails[type].filter((line) => !jvmDetails[type].includes(line));
          return `${type}\n  missing in WebAssembly: ${missing.slice(0, 5).join("\n    ")}\n  only in WebAssembly: ${extra.slice(0, 5).join("\n    ")}`;
        });
        assert.fail(`${differing.length} of ${inventory[family].length} ${family} differ:\n${report.join("\n")}`);
      }
    });
  }
  await t.test("serialization round trip", () => assert.deepEqual(onWasm.roundTrip, onJvm.roundTrip));
  wasm.close();
});
