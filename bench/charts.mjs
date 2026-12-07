// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Draws the performance charts of the README (docs/img/*.svg) from the measured results in bench/results/.
// No dependency: plain SVG.  Usage: node bench/charts.mjs
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const results = JSON.parse(readFileSync(join(ROOT, "bench", "results", "summary.json"), "utf8"));
const OUT = join(ROOT, "docs", "img");
const COLORS = ["#1565c0", "#2e7d32", "#ef6c00", "#6a1b9a", "#00838f", "#9e9e9e"];

const esc = (s) => String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;");
const fmt = (v, unit) => (v >= 100 ? Math.round(v) : Math.round(v * 10) / 10) + (unit ? ` ${unit}` : "");

/** Grouped horizontal bar chart. groups: [{label, values: [{series, value}]}] */
function barChart({ title, unit, groups, series, file, note }) {
  const rowH = 20, gap = 14, left = 210, width = 860, right = 90;
  // every group has its own scale (operations of very different duration share one chart)
  const plotW = width - left - right;
  let y = 48;
  const parts = [];
  for (const g of groups) {
    const max = Math.max(...g.values.map((v) => v.value));
    parts.push(`<text x="10" y="${y + (g.values.length * rowH) / 2 + 4}" font-weight="bold">${esc(g.label)}</text>`);
    for (const v of g.values) {
      const w = Math.max(1, (plotW * v.value) / max);
      const color = COLORS[series.indexOf(v.series) % COLORS.length];
      parts.push(`<rect x="${left}" y="${y}" width="${w.toFixed(1)}" height="${rowH - 4}" fill="${color}"><title>${esc(v.series)}: ${fmt(v.value, unit)}</title></rect>`);
      parts.push(`<text x="${left + w + 6}" y="${y + rowH - 8}">${fmt(v.value, unit)}</text>`);
      y += rowH;
    }
    y += gap;
  }
  let lx = left;
  const legendY = y + 6;
  for (const [i, s] of series.entries()) {
    parts.push(`<rect x="${lx}" y="${legendY}" width="12" height="12" fill="${COLORS[i % COLORS.length]}"/><text x="${lx + 16}" y="${legendY + 11}">${esc(s)}</text>`);
    lx += 18 + s.length * 7.2 + 18;
  }
  const height = legendY + (note ? 40 : 24);
  if (note) parts.push(`<text x="10" y="${height - 10}" fill="#555" font-size="11">${esc(note)}</text>`);
  const svg = [`<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" font-family="sans-serif" font-size="12">`,
    `<rect width="100%" height="100%" fill="white"/>`,
    `<text x="10" y="24" font-size="15" font-weight="bold">${esc(title)}</text>`, ...parts, "</svg>"].join("\n");
  writeFileSync(join(OUT, file), svg + "\n");
}

const env = results.environment;
const note = `Medians of ${env.repetitions} runs, ${env.machine}, ${env.node}, ${env.browsers}. Script: bench/ (node.mjs, browser.mjs, jvm).`;

// 1. start-up
barChart({
  title: "Start-up: from loading to engine ready (lower is better)", unit: "ms", file: "startup.svg", note,
  series: ["JVM (HotSpot): process start + engine build", "WebAssembly, Node", "WebAssembly, Chromium", "WebAssembly, WebKit"],
  groups: [{ label: "engine ready", values: [
    { series: "JVM (HotSpot): process start + engine build", value: results.jvm.readyMs },
    { series: "WebAssembly, Node", value: results.after.node.readyMs },
    { series: "WebAssembly, Chromium", value: results.after.chromium.readyColdMs },
    { series: "WebAssembly, WebKit", value: results.after.webkit.readyColdMs },
  ] }],
});

// 2. steady state
const steady = (key, label) => ({ label, values: [
  { series: "JVM (HotSpot)", value: results.jvm[key] },
  { series: "WebAssembly, Node", value: results.after.node[key] },
  { series: "WebAssembly, Chromium", value: results.after.chromium[key] },
  { series: "WebAssembly, WebKit", value: results.after.webkit[key] },
].filter((v) => v.value !== undefined) });
barChart({
  title: "Steady state: one operation (lower is better)", unit: "ms", file: "steady-state.svg", note,
  series: ["JVM (HotSpot)", "WebAssembly, Node", "WebAssembly, Chromium", "WebAssembly, WebKit"],
  groups: [steady("firstDeployMs", "first deploy"), steady("deployMs", "deploy (warm)"), steady("startMs", "start instance"), steady("stepMs", "complete a user task")],
});

// 3. size
barChart({
  title: "Download size of fluxnova-engine.wasm (lower is better)", unit: "MB", file: "size.svg", note: "Before: plain Web Image output of 0.1.0. After: 0.1.1, wasm-opt -O1, with the reflection families (docs/performance.md).",
  series: ["before", "after"],
  groups: ["raw", "gzip", "brotli"].map((k) => ({ label: k, values: [
    { series: "before", value: results.before.size[k] / 1e6 },
    { series: "after", value: results.after.size[k] / 1e6 },
  ] })),
});

// 4. before / after of the kept optimizations
barChart({
  title: "Optimizations kept: before and after (lower is better)", unit: "ms", file: "before-after.svg", note,
  series: ["before", "after"],
  groups: [
    { label: "engine ready (Node)", values: [{ series: "before", value: results.before.node.readyMs }, { series: "after", value: results.after.node.readyMs }] },
    { label: "first deploy (Node)", values: [{ series: "before", value: results.before.node.firstDeployMs }, { series: "after", value: results.after.node.firstDeployMs }] },
    { label: "reset()", values: [{ series: "before", value: results.before.resetMs }, { series: "after", value: results.after.resetMs }] },
    { label: "complete a task (Node)", values: [{ series: "before", value: results.before.node.stepMs }, { series: "after", value: results.after.node.stepMs }] },
  ],
});

// 5. memory by history level
const levels = ["full", "audit", "activity", "none"].filter((h) => results.history?.[h]);
barChart({
  title: "Engine heap after N actions, by history level (lower is better)", unit: "MiB", file: "memory.svg",
  note: "V8 heapUsed after a full GC (WasmGC objects live in the V8 heap). 1 action = start or complete. reset() returns to the start value.",
  series: levels.map((h) => `history ${h}`),
  groups: [["heapAfter1CaseMiB", "after 1 case"], ["heapAfter100ActionsMiB", "after 100 actions"], ["heapAfter5000ActionsMiB", "after 5000 actions"], ["heapAfterResetMiB", "after reset()"]]
    .map(([k, label]) => ({ label, values: levels.map((h) => ({ series: `history ${h}`, value: results.history[h][k] })) })),
});

// 6. many actions
barChart({
  title: "Many cases: time for 5000 actions (lower is better)", unit: "s", file: "throughput.svg", note,
  series: ["JVM (HotSpot)", "WebAssembly, Node"],
  groups: [{ label: "5000 actions", values: [
    { series: "JVM (HotSpot)", value: results.jvm.actions5000Ms / 1000 },
    { series: "WebAssembly, Node", value: results.after.node.actions5000Ms / 1000 },
  ] }],
});
console.log("charts written to docs/img/");
