// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Runs the integration scenarios in headless browsers (in the page and in a Web Worker) and checks parity with the
// JVM when a JVM trace file is given.  Usage:
//   node tests/browser/run.mjs [--browsers chromium,webkit,firefox] [--jvm-trace build/jvm-trace.json]
// Exits with 1 if any scenario fails or differs from the JVM. Browsers that are not installed are reported and skipped
// unless --require is given.
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { ROOT } from "../integration/backends.mjs";
import { serve } from "./server.mjs";

const args = process.argv.slice(2);
const opt = (name, fallback) => {
  const i = args.indexOf(name);
  return i >= 0 ? args[i + 1] : fallback;
};
const browsers = opt("--browsers", "chromium,webkit,firefox").split(",");
const jvmTracePath = opt("--jvm-trace", null);
const required = args.includes("--require");
const outFile = opt("--out", null);

const playwright = await import("playwright");
const { server, url } = await serve(ROOT);
const jvm = jvmTracePath ? JSON.parse(readFileSync(jvmTracePath, "utf8")) : null;
let failed = 0;
const report = [];
for (const name of browsers) {
  let browser;
  try {
    browser = await playwright[name].launch({ headless: true });
  } catch (e) {
    const msg = `${name}: not available (${String(e.message).split("\n")[0]})`;
    console.log((required ? "FAIL " : "SKIP ") + msg);
    if (required) failed++;
    report.push({ browser: name, skipped: true });
    continue;
  }
  for (const mode of ["thread", "worker"]) {
    const page = await browser.newPage();
    const errors = [];
    page.on("pageerror", (e) => errors.push(e.message));
    await page.goto(`${url}/tests/browser/index.html?mode=${mode}`);
    await page.waitForFunction(() => window.__results, null, { timeout: 300000 });
    const r = await page.evaluate(() => window.__results);
    if (r.error) {
      console.log(`FAIL ${name}/${mode}: ${r.error}`);
      failed++;
    } else {
      for (const s of r.results) {
        let ok = s.ok;
        let detail = s.failures.join("; ");
        if (ok && jvm) {
          const ref = jvm.find((j) => j.name === s.name);
          if (!ref || JSON.stringify(ref.trace) !== JSON.stringify(s.trace)) {
            ok = false;
            detail = "trace differs from the JVM";
          }
        }
        if (!ok) failed++;
        console.log(`${ok ? "PASS" : "FAIL"} ${name}/${mode} ${s.name}${detail ? " -- " + detail : ""}`);
      }
      console.log(`     ${name}/${mode}: engine ready in ${Math.round(r.startupMs)} ms, all scenarios in ${Math.round(r.totalMs)} ms`);
    }
    report.push({ browser: name, version: browser.version(), mode, startupMs: r.startupMs, totalMs: r.totalMs, passed: r.results?.filter((x) => x.ok).length, total: r.results?.length, pageErrors: errors });
    await page.close();
  }
  await browser.close();
}
server.close();
if (outFile) writeFileSync(outFile, JSON.stringify(report, null, 2));
process.exit(failed === 0 ? 0 : 1);
