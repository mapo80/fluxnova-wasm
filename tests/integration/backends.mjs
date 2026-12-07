// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Engine backends for the integration tests: WebAssembly (from dist/) in this thread or in a worker thread, and the
// same host code on a JVM, driven through `Cli stdio` with exactly the same JSON requests.
import { spawn, spawnSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { createInterface } from "node:readline";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

export const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
export const DIST = process.env.FLUXNOVA_WASM_DIST ?? join(ROOT, "dist");
const BUILD = process.env.FLUXNOVA_WASM_BUILD ?? join(ROOT, "build");

export const loadXml = async (name) => readFileSync(join(ROOT, "tests", "integration", "bpmn", name), "utf8");

export async function api() {
  return import(join(DIST, "index.js"));
}

export async function wasmEngine() {
  const { createEngine } = await api();
  return createEngine();
}

export async function workerEngine() {
  const { createWorkerEngine } = await api();
  return createWorkerEngine();
}

function javaBinary() {
  if (process.env.JAVA) return process.env.JAVA;
  if (process.env.JAVA_HOME) return join(process.env.JAVA_HOME, "bin", "java");
  return "java";
}

/** The class path of the host on a JVM: the build output of scripts/build.sh, or FLUXNOVA_WASM_JVM_CLASSPATH. */
export function jvmClasspath() {
  let classpath = process.env.FLUXNOVA_WASM_JVM_CLASSPATH;
  if (!classpath) {
    const lib = join(BUILD, "lib");
    const host = join(BUILD, "fluxnova-wasm-host.jar");
    if (!existsSync(host)) throw new Error(`missing ${host}: run scripts/build.sh first`);
    classpath = [host, ...readdirSync(lib).filter((f) => f.endsWith(".jar")).map((f) => join(lib, f))].join(process.platform === "win32" ? ";" : ":");
  }
  return classpath;
}

/** Runs `Cli <args>` on a JVM and returns its standard output. */
export function jvmCli(...args) {
  const result = spawnSync(javaBinary(), ["-cp", jvmClasspath(), "io.github.mapo80.fluxnovawasm.Cli", ...args], { encoding: "utf8", maxBuffer: 256 * 1024 * 1024 });
  if (result.status !== 0) throw new Error(`Cli ${args.join(" ")} failed: ${result.stderr}`);
  return result.stdout;
}

/** The engine on a JVM, through the same Engine API (requires a JDK 21+ and a previous scripts/build.sh). */
export async function jvmEngine() {
  const { Engine } = await api();
  const classpath = jvmClasspath();
  // FLUXNOVA_WASM_JVM_ARGS lets scripts/collect-metadata.sh attach the Native Image tracing agent.
  const extra = (process.env.FLUXNOVA_WASM_JVM_ARGS ?? "").split(" ").filter(Boolean);
  const child = spawn(javaBinary(), [...extra, "-cp", classpath, "io.github.mapo80.fluxnovawasm.Cli", "stdio"], { stdio: ["pipe", "pipe", "ignore"] });
  const lines = createInterface({ input: child.stdout });
  const queue = [];
  let ready;
  const started = new Promise((resolve) => (ready = resolve));
  lines.on("line", (line) => {
    if (line.startsWith("{\"ready\"")) return ready();
    const next = queue.shift();
    if (next) next(JSON.parse(line));
  });
  await started;
  return new Engine(
    (request) => new Promise((resolve) => {
      queue.push(resolve);
      child.stdin.write(JSON.stringify(request) + "\n");
    }),
    () => child.kill(),
  );
}

/** Removes values that legitimately differ between runs or backends (none expected so far). */
export function normalize(trace) {
  return JSON.parse(JSON.stringify(trace));
}
