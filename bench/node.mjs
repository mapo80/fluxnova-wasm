// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Node benchmark of the WebAssembly engine (from dist/). Every repetition runs in a fresh process, so "startup" is a
// real cold start of the module (file read, compile, instantiate, engine build).
//
//   node bench/node.mjs [--repetitions 5] [--json out.json]
//
// Measures (medians): engine ready, first deploy, warm deploy, start, user-task step, many cases (explore: 200 cases),
// memory (RSS and engine heap) after start, after 1, 100 and 5000 actions and after reset().
// BENCH_HISTORY=none|activity|audit|full selects the engine history level.
import { execFileSync } from "node:child_process";
import { writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, "..");
const args = process.argv.slice(2);
const opt = (n, d) => (args.includes(n) ? args[args.indexOf(n) + 1] : d);

if (args[0] === "--child") {
  const { createEngine } = await import(join(process.env.FLUXNOVA_WASM_DIST ?? join(ROOT, "dist"), "index.js"));
  const { readFileSync } = await import("node:fs");
  const order = readFileSync(join(ROOT, "tests", "integration", "bpmn", "order.bpmn"), "utf8");
  const parallel = readFileSync(join(ROOT, "tests", "integration", "bpmn", "parallel.bpmn"), "utf8");
  const rss = () => process.memoryUsage().rss / 1048576;
  // engine heap: WasmGC objects live in the V8 heap, so heapUsed after a full GC is the Java heap in use
  const heap = () => {
    global.gc?.();
    return process.memoryUsage().heapUsed / 1048576;
  };
  const out = {};
  let t = performance.now();
  // BENCH_BACKEND=jvm runs the same workload against the engine on a JVM (Cli stdio), for comparison
  const engine = process.env.BENCH_BACKEND === "jvm"
    ? await (await import(join(ROOT, "tests", "integration", "backends.mjs"))).jvmEngine()
    : await createEngine(process.env.BENCH_HISTORY ? { history: process.env.BENCH_HISTORY } : {});
  out.readyMs = performance.now() - t;
  out.rssReadyMiB = rss();
  t = performance.now();
  await engine.deploy(order);
  out.firstDeployMs = performance.now() - t;
  const deploys = [], starts = [], steps = [];
  for (let i = 0; i < 10; i++) {
    t = performance.now(); await engine.deploy(order); deploys.push(performance.now() - t);
    t = performance.now(); const s = await engine.startProcess("order"); starts.push(performance.now() - t);
    t = performance.now(); await engine.completeTask(s.tasks[0].id, { amount: 1500 }); steps.push(performance.now() - t);
  }
  const med = (a) => a.sort((x, y) => x - y)[a.length >> 1];
  out.deployMs = med(deploys);
  out.startMs = med(starts);
  out.stepMs = med(steps);
  // actions: one action = start or complete of the parallel process (4 actions per case)
  await engine.reset();
  const { processDefinitions } = await engine.deploy(parallel);
  const runCases = async (n) => {
    for (let i = 0; i < n; i++) {
      const s = await engine.startProcess("parallel");
      for (const task of s.tasks) await engine.completeTask(task.id);
      const tasks = await engine.getTasks({ instanceId: s.instanceId });
      for (const task of tasks) await engine.completeTask(task.id);
    }
  };
  await runCases(1);
  out.rssAfter1CaseMiB = rss();
  out.heapAfter1CaseMiB = heap();
  await runCases(25);
  out.rssAfter100ActionsMiB = rss();
  out.heapAfter100ActionsMiB = heap();
  t = performance.now();
  await runCases(1250);
  out.manyActions = { actions: 5000, ms: performance.now() - t };
  out.rssAfter5000ActionsMiB = rss();
  out.heapAfter5000ActionsMiB = heap();
  await engine.reset();
  out.heapAfterResetMiB = heap();
  out.rssAfterResetMiB = rss();
  const d = await engine.deploy(order);
  t = performance.now();
  const e = await engine.explore(d.processDefinitions[0].id, { cases: 200, variables: { amount: 1500, approved: true } });
  out.explore = { cases: 200, actions: e.actions, ms: performance.now() - t };
  console.log(JSON.stringify(out));
  engine.close();
  process.exit(0);
}

const repetitions = Number(opt("--repetitions", 5));
const runs = [];
for (let i = 0; i < repetitions; i++) {
  const line = execFileSync(process.execPath, ["--expose-gc", fileURLToPath(import.meta.url), "--child"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] })
    .trim().split("\n").pop();
  runs.push(JSON.parse(line));
}
const median = (f) => {
  const v = runs.map(f).sort((a, b) => a - b);
  return v[v.length >> 1];
};
const result = {
  environment: { backend: process.env.BENCH_BACKEND ?? "wasm", node: process.version, platform: `${process.platform}-${process.arch}`, repetitions, history: process.env.BENCH_HISTORY ?? "full" },
  readyMs: median((r) => r.readyMs),
  firstDeployMs: median((r) => r.firstDeployMs),
  deployMs: median((r) => r.deployMs),
  startMs: median((r) => r.startMs),
  stepMs: median((r) => r.stepMs),
  actions5000Ms: median((r) => r.manyActions.ms),
  explore200CasesMs: median((r) => r.explore.ms),
  rssReadyMiB: median((r) => r.rssReadyMiB),
  rssAfter1CaseMiB: median((r) => r.rssAfter1CaseMiB),
  rssAfter100ActionsMiB: median((r) => r.rssAfter100ActionsMiB),
  rssAfter5000ActionsMiB: median((r) => r.rssAfter5000ActionsMiB),
  rssAfterResetMiB: median((r) => r.rssAfterResetMiB),
  heapAfter1CaseMiB: median((r) => r.heapAfter1CaseMiB),
  heapAfter100ActionsMiB: median((r) => r.heapAfter100ActionsMiB),
  heapAfter5000ActionsMiB: median((r) => r.heapAfter5000ActionsMiB),
  heapAfterResetMiB: median((r) => r.heapAfterResetMiB),
};
console.log(JSON.stringify(result, null, 2));
if (opt("--json", null)) writeFileSync(opt("--json"), JSON.stringify(result, null, 2));
