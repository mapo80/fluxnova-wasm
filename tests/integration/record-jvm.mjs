// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// Runs every integration scenario on the JVM backend. Used by scripts/collect-metadata.sh, which attaches the
// tracing agent so that every code path the scenarios use is recorded in the reachability metadata.
import { api, jvmEngine, loadXml } from "./backends.mjs";
import { runScenarios } from "./scenarios.mjs";

const { ParseError } = await api();
const engine = await jvmEngine();
const results = await runScenarios(engine, loadXml, { ParseError });
engine.close();
const failed = results.filter((r) => !r.ok);
for (const r of failed) console.error("JVM scenario failed:", r.name, r.failures.join("; "));
process.exit(failed.length === 0 ? 0 : 1);
