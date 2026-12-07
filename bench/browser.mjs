// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Browser benchmark (headless Playwright). For each browser and repetition: a fresh browser context (cold HTTP cache)
// loads bench/page.html, which starts the engine in a Web Worker and measures; then the page is reloaded in the same
// context (warm cache). Memory is the resident set of all browser processes (ps), the closest equivalent of what the
// operating system reports for a tab.
//
//   node bench/browser.mjs [--browsers chromium,webkit] [--repetitions 3] [--json out.json]
import { execSync } from "node:child_process";
import { writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { serve } from "../tests/browser/server.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const args = process.argv.slice(2);
const opt = (n, d) => (args.includes(n) ? args[args.indexOf(n) + 1] : d);
const browsers = opt("--browsers", "chromium,webkit").split(",");
const repetitions = Number(opt("--repetitions", 3));
const { chromium, webkit, firefox } = await import(join(ROOT, "tests", "node_modules", "playwright", "index.mjs")).catch(() => import("playwright"));
const types = { chromium, webkit, firefox };

/** Resident memory (MiB) of the browser processes started after `before` (each process counted once). */
function browserRss(before) {
  try {
    const rows = execSync("ps -eo pid=,rss=,args=").toString().trim().split("\n").map((l) => {
      const m = l.trim().match(/^(\d+)\s+(\d+)\s+(.*)$/);
      return m ? { pid: Number(m[1]), rss: Number(m[2]), command: m[3] } : null;
    }).filter(Boolean);
    return rows.filter((r) => !before.has(r.pid) && /ms-playwright|playwright|chrom|webkit|firefox|WebContent|Networking|GPU/i.test(r.command))
      .reduce((s, r) => s + r.rss, 0) / 1024;
  } catch {
    return null;
  }
}

const { server, url } = await serve(ROOT);
const results = {};
for (const name of browsers) {
  const runs = [];
  for (let i = 0; i < repetitions; i++) {
    const before = new Set(execSync("ps -eo pid=").toString().trim().split("\n").map(Number));
    const browser = await types[name].launch({ headless: true });
    const context = await browser.newContext();
    const page = await context.newPage();
    await page.goto(`${url}/bench/page.html`);
    await page.waitForFunction(() => window.__bench, null, { timeout: 600000 });
    const cold = await page.evaluate(() => window.__bench);
    const rss = browserRss(before);
    await page.reload();
    await page.waitForFunction(() => window.__bench, null, { timeout: 600000 });
    const warm = await page.evaluate(() => window.__bench);
    runs.push({ cold, warm, rssMiB: rss });
    await browser.close();
  }
  const med = (f) => runs.map(f).sort((a, b) => a - b)[runs.length >> 1];
  results[name] = {
    readyColdMs: med((r) => r.cold.readyMs),
    readyWarmMs: med((r) => r.warm.readyMs),
    firstDeployMs: med((r) => r.cold.firstDeployMs),
    deployMs: med((r) => r.cold.deployMs),
    stepMs: med((r) => r.cold.stepMs),
    actions1000Ms: med((r) => r.cold.actions1000Ms),
    rssMiB: med((r) => r.rssMiB),
  };
  console.log(name, JSON.stringify(results[name]));
}
server.close();
const out = { environment: { platform: `${process.platform}-${process.arch}`, repetitions }, browsers: results };
if (opt("--json", null)) writeFileSync(opt("--json"), JSON.stringify(out, null, 2));
