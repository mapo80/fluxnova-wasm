// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// Fails when a benchmark result exceeds its budget (bench/budgets.json).
// Usage: node bench/check-budgets.mjs <bench-node.json> [<bench-browser.json>]
import { readFileSync, statSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const budgets = JSON.parse(readFileSync(join(ROOT, "bench", "budgets.json"), "utf8"));
const [nodeFile, browserFile] = process.argv.slice(2);
let failures = 0;
const check = (label, value, limit) => {
  if (value === undefined || value === null || limit === undefined) return;
  const ok = value <= limit;
  if (!ok) failures++;
  console.log(`${ok ? "ok  " : "OVER"} ${label}: ${Math.round(value * 10) / 10} (budget ${limit})`);
};
const dist = join(ROOT, "dist");
check("wasm raw bytes", statSync(join(dist, "fluxnova-engine.wasm")).size, budgets.size.wasmRawBytes);
check("wasm gzip bytes", statSync(join(dist, "fluxnova-engine.wasm.gz")).size, budgets.size.wasmGzipBytes);
check("wasm brotli bytes", statSync(join(dist, "fluxnova-engine.wasm.br")).size, budgets.size.wasmBrotliBytes);
if (nodeFile) {
  const n = JSON.parse(readFileSync(nodeFile, "utf8"));
  for (const [k, limit] of Object.entries(budgets.node)) check(`node ${k}`, n[k], limit);
}
if (browserFile) {
  const b = JSON.parse(readFileSync(browserFile, "utf8"));
  for (const [name, r] of Object.entries(b.browsers)) {
    for (const [k, limit] of Object.entries(budgets.browser)) check(`${name} ${k}`, r[k], limit);
  }
}
console.log(failures === 0 ? "budgets: OK" : `budgets: ${failures} over budget`);
process.exit(failures === 0 ? 0 : 1);
