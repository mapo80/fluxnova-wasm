// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// Writes the JVM traces of every scenario (reference for the browser parity check). Usage: node write-jvm-trace.mjs <out.json>
import { writeFileSync } from "node:fs";
import { api, jvmEngine, loadXml } from "./backends.mjs";
import { runScenarios } from "./scenarios.mjs";

const { ParseError } = await api();
const engine = await jvmEngine();
const results = await runScenarios(engine, loadXml, { ParseError });
engine.close();
writeFileSync(process.argv[2], JSON.stringify(results.map(({ name, trace, ok }) => ({ name, trace, ok })), null, 1));
process.exit(results.every((r) => r.ok) ? 0 : 1);
