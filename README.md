# fluxnova-wasm

**The [Fluxnova](https://github.com/finos/fluxnova-bpm-platform) BPMN process engine, compiled to WebAssembly.**
Deploy, run and test BPMN 2.0 processes in the browser and in Node.js, with the real engine and no JVM.

> **Independent project.** fluxnova-wasm is not affiliated with, endorsed by or sponsored by FINOS, the Fluxnova
> project, Camunda, Oracle or the GraalVM project. Fluxnova, Camunda, GraalVM and Oracle are names or trademarks of
> their respective owners.

[![CI](https://github.com/mapo80/fluxnova-wasm/actions/workflows/ci.yml/badge.svg)](https://github.com/mapo80/fluxnova-wasm/actions/workflows/ci.yml)
License: Apache-2.0 · Version 0.1.0

```js
import { createWorkerEngine } from "fluxnova-wasm";

const engine = await createWorkerEngine();          // the engine runs in a Web Worker
await engine.deploy(bpmnXml);                       // parser errors arrive with line, column and element id
let state = await engine.startProcess("order", { customer: "ACME" });
state = await engine.completeTask(state.tasks[0].id, { amount: 1500 });   // JUEL conditions decide the gateway
await engine.advanceClock(2 * 24 * 3600 * 1000);    // timers fire on the engine clock you control
console.log((await engine.getHistory(state.instanceId)).activities);
```

## Contents

- [What it is and why](#what-it-is-and-why)
- [Status and limits](#status-and-limits)
- [Quick start](#quick-start)
- [How it works](#how-it-works)
- [API reference](#api-reference)
- [What is supported](#what-is-supported)
- [Differences from the engine on a JVM](#differences-from-the-engine-on-a-jvm)
- [Performance](#performance)
- [Tests](#tests)
- [Building from source](#building-from-source)
- [CI and releases](#ci-and-releases)
- [How the hard parts were solved](#how-the-hard-parts-were-solved)
- [Troubleshooting](#troubleshooting)
- [Roadmap](#roadmap)
- [Contributing](#contributing)
- [License and third-party licenses](#license-and-third-party-licenses)

## What it is and why

Fluxnova is the open-source BPMN engine of FINOS, derived from Camunda 7, written in Java. fluxnova-wasm runs **the
same engine** — its BPMN parser, its execution semantics, its JUEL expressions, its history — inside a WebAssembly
module, with an in-memory H2 database, behind a small JSON API for JavaScript and TypeScript.

Use cases:

- **Try a process while you draw it**: deploy the model in the browser, start cases, complete tasks, move the clock,
  see which path the engine takes — with the engine that will run it in production.
- **"Does it deploy?"**: get the engine's own parser errors (line, column, element id) without a server.
- **Tests and simulations**: run thousands of cases in Node or a worker with a controlled clock, in CI, without a JVM.
- **Offline and privacy**: nothing leaves the page; there is no server component.

It is built only with open-source tools: GraalVM Native Image and its WebAssembly backend (Web Image), compiled from
the open-source GraalVM sources at a release tag.

## Status and limits

Version 0.1.0. The engine passes **1567 of the 1737 tests** of the Fluxnova engine test suite's BPMN packages inside
WebAssembly, with the **same outcome as on the JVM for 1735 of them** (details in [Tests](#tests)). It is fast enough
for interactive use (start in about 1.5 s, a step in about 5 ms) — see [Performance](#performance).

What you should know before using it:

- **One thread.** There is no background job executor: timers and asynchronous continuations run when you call
  `executeDueJobs()`, `advanceClock()` or `setClock()`. Two threads racing on the same instance cannot be tested.
- **In memory.** The database lives in memory and is lost when the page or process ends; there is no persistence
  between reloads (export your models and replay cases instead).
- **No script engines** (Groovy, JavaScript, Python in script tasks), no Spring, no JavaMail, no connectors, no
  shell tasks. JUEL expressions and external tasks are supported.
- **Variables** are strings, numbers, booleans or null (no objects or files).
- **Size**: 8.4 MB brotli / 11.6 MB gzip to download, about 500–700 MB of process memory in Node and Chromium.
- WebAssembly with garbage collection (WasmGC) and exception handling is required. Tested with Node 22, Chromium 153,
  WebKit 26.6 and Firefox (Playwright builds); WasmGC shipped in Chrome/Edge 119, Firefox 120 and Safari 18.2.

## Quick start

### Node.js

```sh
npm install ./fluxnova-wasm-0.1.0.tgz     # or unpack the release archive and import from it
```

```js
import { createEngine, ParseError } from "fluxnova-wasm";

const engine = await createEngine();                      // about 1.5 s the first time in a process
const { processDefinitions } = await engine.deploy(xml, { name: "leave.bpmn" });
let state = await engine.startProcess("leaveRequest", { employee: "Ada" });
state = await engine.completeTask(state.tasks[0].id, { days: 5 });
console.log(state.ended, (await engine.getHistory(state.instanceId)).activities.map((a) => a.activityId));
```

A complete example: [`examples/node/example.mjs`](examples/node/example.mjs).

### Browser

Serve the package files (`index.js`, `engine.js`, `runtime.js`, `worker.js`, `fluxnova-engine.js`,
`fluxnova-engine.wasm`) from your site and import the module:

```html
<script type="module">
  import { createWorkerEngine } from "/fluxnova-wasm/index.js";
  const engine = await createWorkerEngine();   // the page stays responsive
  await engine.deploy(xml);
</script>
```

Serve `.wasm` with `Content-Type: application/wasm`; the package contains `.gz` and `.br` files for servers that serve
pre-compressed files. A complete page without framework: [`examples/browser/index.html`](examples/browser/index.html).

## How it works

```mermaid
flowchart LR
  B["BPMN XML"] --> API["JavaScript API<br/>createEngine / createWorkerEngine"]
  API -- "JSON request" --> W
  subgraph W["fluxnova-engine.wasm (WasmGC)"]
    BR["Bridge"] --> E["Fluxnova engine"] --> M["MyBatis"] --> H["H2 in memory"]
  end
  W -- "JSON result<br/>(state, tasks, history, errors)" --> API
```

The engine is compiled ahead of time to WebAssembly by GraalVM Native Image with the WebAssembly backend:

```mermaid
flowchart LR
  G["GraalVM sources<br/>oracle/graal vm-25.6.5.1"] -->|mx build| NI["native-image<br/>--tool:svm-wasm"]
  J["Fluxnova 3.1.1, MyBatis, H2<br/>(Maven Central, SHA-256 pinned)"] --> NI
  H["host/ (Java bridge)<br/>+ reachability metadata"] --> NI
  NI --> O["wasm-opt -O1"] --> D["dist/: .wasm + loader +<br/>API + types + licenses"]
```

And a case, from the page's point of view:

```mermaid
sequenceDiagram
  participant P as Page
  participant W as Web Worker (engine)
  P->>W: createWorkerEngine()
  W-->>P: ready (engine built, schema created)
  P->>W: deploy(xml)
  W-->>P: processDefinitions or ParseError(problems)
  P->>W: startProcess("order", {customer})
  W-->>P: waiting in enterOrder (task id)
  P->>W: completeTask(id, {amount: 1500})
  W-->>P: gateway: ${amount > 1000} -> waiting in approve
  P->>W: advanceClock(48h)
  W-->>P: due timers executed, instance ended
```

More: [docs/architecture.md](docs/architecture.md).

## API reference

All methods return promises. Errors reject with `FluxnovaError` (`.type` = the engine's exception type, `.message`);
models the engine refuses to deploy reject with `ParseError` (`.problems` = `[{message, line, column, elementId,
elementIds, resource}]`). TypeScript types: [`js/index.d.ts`](js/index.d.ts).

### Creating an engine

| Function | Description |
|---|---|
| `createEngine(options?)` | Starts the engine in the current thread (Node, page, or your own worker). One engine per JavaScript realm. |
| `createWorkerEngine(options?)` | Starts an independent engine in a Web Worker (browser) or worker thread (Node). Each call is a new engine. |

Options: `history` (`"none" \| "activity" \| "audit" \| "full"`, default `"full"`), `enforceHistoryTimeToLive`
(default `true`, like the engine), `bpmnOnly` (disable DMN/CMMN), `baseUrl` / `wasmUrl` / `scriptUrl` (where the files
are), `workerUrl`.

### Engine methods

| Method | Returns | Notes |
|---|---|---|
| `deploy(xml, {name})` | `{deploymentId, processDefinitions: [{id, key, version, name}]}` | rejects with `ParseError` |
| `validate(xml)` | `{valid, problems, processDefinitions}` | deploys and removes; never rejects for parser errors |
| `startProcess(key, variables?, {businessKey, definitionId})` | instance state | |
| `getState(instanceId)` | `{instanceId, ended, activeActivityIds, tasks, externalTasks, messageSubscriptions, timers}` | |
| `getActivities(instanceId)` | `string[]` | sorted ids of the activities the instance waits in |
| `getTasks({instanceId})` | `[{id, key, name, instanceId, assignee}]` | |
| `completeTask(taskId, variables?)` | instance state | |
| `getExternalTasks({topic, instanceId})` / `fetchExternalTasks(...)` | `[{id, activityId, topic, instanceId}]` | |
| `completeExternalTask(id, variables?, {workerId})` | instance state | locks and completes |
| `correlateMessage(name, {instanceId, businessKey, variables})` | instance state | |
| `getClock()` | `{time, executedJobs}` | |
| `setClock(time, {executeDueJobs, instanceId})` | `{time, executedJobs}` | ISO string, `Date`, epoch ms, or `null` for real time |
| `advanceClock(ms, {executeDueJobs, instanceId})` | `{time, executedJobs}` | runs the jobs that became due |
| `executeDueJobs({instanceId})` | `{time, executedJobs}` | |
| `getHistory(instanceId)` | `{instanceId, state, activities: [{activityId, type, name, startTime, endTime, canceled}], variables}` | |
| `deleteInstance(instanceId, reason?)` | instance state | |
| `reset()` | `{}` | fresh engine and database (about 17 ms) |
| `configure(options)` | the options | rebuilds the engine with another history level etc. |
| `batch(commands, {stopOnError})` | `[envelope]` | many operations in one call: `{op: "completeTask", taskId, variables}` ... |
| `makeExecutable(xml)` | `{xml, variables, applied}` | simulation helper: turns a draft into an executable model |
| `explore(definitionId, {cases, variables, maxSteps})` | `{cases, actions, reachedFlowNodes, flowNodes, stops, errors}` | simulation helper: drives many cases over the branches |
| `request(op, args)` | raw result | low-level access to every bridge operation |
| `close()` | | terminates the worker |
| `lastDurationMs`, `startupMs` | number | time spent in the engine by the last call / starting a worker engine |

### Example: parser errors

```js
try {
  await engine.deploy(xml);
} catch (e) {
  if (e instanceof ParseError) {
    for (const p of e.problems) console.log(`${p.line}:${p.column} [${p.elementId}] ${p.message}`);
  }
}
// 6:47 [calculate] One of the attributes 'class', 'delegateExpression', 'type', or 'expression' is mandatory on serviceTask.
// 3:43 [broken] ENGINE-12018 History Time To Live (TTL) cannot be null. ...
```

## What is supported

| BPMN element / engine feature | Status | Notes |
|---|---|---|
| Start, end, none events | ✅ | |
| User task | ✅ | complete with variables; forms are not rendered |
| Service task: external task | ✅ | fetch and complete from JavaScript |
| Service task: JUEL expression, `resultVariable` | ✅ | |
| Service task: Java class / delegate expression | ⚠️ | only classes compiled into the module (none of yours) |
| Script task | ❌ | no script engine in the module |
| Send, receive, manual task | ✅ | |
| Business rule task (DMN) | ⚠️ | the DMN engine is included; one test of the Fluxnova suite covers it |
| Exclusive, parallel, inclusive, event-based gateways | ✅ | conditions in JUEL |
| Embedded subprocess, call activity (with `in`/`out` mappings) | ✅ | |
| Multi-instance | ✅ | covered by the Fluxnova suite |
| Timer events (start, intermediate, boundary, cycles) | ✅ | fire when you move the clock or call `executeDueJobs()` |
| Message events, correlation by instance or business key | ✅ | |
| Error, escalation, signal, compensation, conditional, link events | ✅ | covered by the Fluxnova suite |
| Boundary events (interrupting and non-interrupting) | ✅ | |
| Execution and task listeners as JUEL expressions | ✅ | |
| Asynchronous continuations, job retries | ✅ | run with `executeDueJobs()` |
| History (activity instances, variables) | ✅ | levels none / activity / audit / full |
| Parser and deployment errors with positions | ✅ | |
| DMN decisions, CMMN cases | ⚠️ | engines included and initialized; outside the BPMN packages of the suite run here |
| Job executor threads, clustering, REST API, web apps | ❌ | out of scope |
| Spring, CDI, connectors, JavaMail, shell tasks | ❌ | not in the module |
| Persistence across reloads | ❌ | in-memory database |

## Differences from the engine on a JVM

| | JVM server | fluxnova-wasm |
|---|---|---|
| Threads | job executor threads, concurrent requests | one thread; calls are serialized |
| Jobs and timers | executed in the background | executed on `executeDueJobs()` / clock changes |
| Clock | system time | system time, or the time you set |
| Database | any supported | H2 in memory, one per engine |
| Script engines, Spring, connectors, mail | available with the right dependencies | not available |
| Java delegates | your classes on the class path | only what is compiled into the module |
| Variables | any serializable value | strings, numbers, booleans, null |
| Engine behaviour (parser, execution, expressions, history) | — | **the same code**, verified by the parity tests and the Fluxnova suite |

## Performance

Medians of 3 cold runs on an Apple M-series laptop; full details, method and raw data in
[docs/performance.md](docs/performance.md).

| | WebAssembly, Node | Chromium | WebKit | JVM, cold process |
|---|---:|---:|---:|---:|
| engine ready | 1.59 s | 1.31 s | 1.47 s | 3.61 s |
| first deploy | 74 ms | 83 ms | 78 ms | 260 ms |
| deploy (warm) | 9.5 ms | 11.9 ms | 14 ms | 25 ms |
| complete a user task | 4.9 ms | 4.1 ms | 10 ms | 15 ms |
| 5000 actions | 15.0 s | — | — | 11.2 s |
| download (brotli / gzip) | 8.4 / 11.6 MB | | | |

![start-up](docs/img/startup.svg)

![steady state](docs/img/steady-state.svg)

Optimizations kept, each measured before and after (sharing the parsed MyBatis mappings across engines, `wasm-opt
-O1`, the history-level option):

![before and after](docs/img/before-after.svg)

![size](docs/img/size.svg)

Memory stays flat under load except for the data the engine keeps (history), and `reset()` returns to the initial
value:

![memory](docs/img/memory.svg)

Tried and **not** kept (with numbers in [docs/performance.md](docs/performance.md#optimizations-tried-and-not-kept)):
building the MyBatis configuration at image build time (start-up barely changes, the module more than doubles),
`wasm-opt -O2/-O3/-Oz` (the module traps), disabling DMN/CMMN (no measurable gain).

CI fails when a measurement exceeds its budget in [`bench/budgets.json`](bench/budgets.json).

## Tests

| Suite | Count | Result |
|---|---:|---|
| Java unit tests (JUnit 5) | 15 | pass |
| JavaScript unit tests | 7 | pass |
| Integration scenarios in Node (same thread and worker thread) | 9 × 2 | pass |
| Parity JVM ↔ WebAssembly (identical traces) | 9 | pass |
| Browser: Chromium, WebKit, Firefox × page and Web Worker | 9 × 6 | pass, identical to the JVM |
| Fluxnova engine test suite (BPMN packages) inside WebAssembly | 1737 | 1567 pass; same outcome as the JVM for 1735 |

![Fluxnova test suite](docs/img/suite-results.svg)

The two tests whose outcome differs need threads or operating-system processes. The failures common to both sides come
from integrations that are deliberately not on the class path (script engines, Spring, JavaMail). Full breakdown, and
how the suite is run inside WebAssembly: [docs/testing.md](docs/testing.md) and
[docs/suite-results.md](docs/suite-results.md).

## Building from source

```sh
scripts/build.sh          # GraalVM with Web Image from source (first time: minutes), then the module: dist/
scripts/test-unit.sh      # unit tests
npm ci --prefix tests && (cd tests && npx playwright install chromium webkit firefox)
node --test tests/integration/wasm.test.mjs tests/integration/parity.test.mjs
node tests/integration/write-jvm-trace.mjs build/jvm-trace.json && node tests/browser/run.mjs --jvm-trace build/jvm-trace.json
scripts/build-suite.sh    # the Fluxnova suite on the JVM and in WebAssembly
```

Linux x86_64 and macOS arm64. Every input is pinned with its SHA-256 in [`versions.env`](versions.env) and
[`deps.lock`](deps.lock); downloads are cached in `.cache/` (or `$FLUXNOVA_WASM_CACHE`). Details:
[docs/build.md](docs/build.md).

## CI and releases

- [`ci.yml`](.github/workflows/ci.yml), on every push and pull request: repository hygiene; build from scratch (with a
  cache of the toolchain); unit, integration, parity and browser tests (Chromium, WebKit, Firefox); performance
  budgets; the Fluxnova suite against [`suite/baseline.json`](suite/baseline.json); the package as a build artifact.
- [`release.yml`](.github/workflows/release.yml), on a `v*` tag matching `PROJECT_VERSION`: build, test, and publish a
  GitHub Release with `fluxnova-wasm-<version>.tar.gz` and `.zip` (wasm, loader, API, types, licenses, checksums) and
  `SHA256SUMS`. It uses only the workflow's own `GITHUB_TOKEN`; no secret is needed.
- Actions are pinned to commit SHAs; permissions are read-only except `contents: write` for the release job.

## How the hard parts were solved

Running a Java engine with a database, MyBatis and reflection in a browser needed five adjustments. None modifies
Fluxnova or GraalVM; all are explained in [docs/build.md](docs/build.md#problems-solved):

1. **A file-system provider of H2 that the compiler cannot handle** is left out of the jar (H2 loads providers by name
   and skips missing ones; the in-memory database never uses it).
2. **zlib does not exist in WebAssembly**, so H2's compressed resources are stored uncompressed in the jar.
3. **An array of method pointers that the WebAssembly heap writer does not support** is avoided by selecting the other
   localization implementation (`-H:-LocalizationSubstituteLoadLookup`).
4. **No stack walking in the browser**: one access check that still expected a caller class is turned into a no-op by
   a one-method substitution, like the other checks the WebAssembly backend already removes.
5. **Reflection in a closed world**: the metadata is recorded by the tracing agent while every scenario runs on a JVM.

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `CompileError` / `WebAssembly.instantiate` fails | the runtime lacks WasmGC or exception handling: use Node 22+ or a current browser |
| `fluxnova-wasm: cannot load .../fluxnova-engine.js` | the files are not served next to `index.js`; pass `baseUrl` |
| The `.wasm` loads slowly or fails in the browser | serve it with `Content-Type: application/wasm`; enable brotli/gzip |
| `ENGINE-12018 History Time To Live (TTL) cannot be null` | add `historyTimeToLive` to your process, or `createEngine({ enforceHistoryTimeToLive: false })` |
| `Unknown property used in expression` | a variable read by a condition is missing: pass it with `completeTask`/`startProcess` |
| A timer never fires | there is no background executor: call `advanceClock()`, `setClock()` or `executeDueJobs()` |
| A second `createEngine()` in the same page returns the same engine | one engine per realm; use `createWorkerEngine()` for independent engines |
| Build: `wasm-as` not found / quarantined on macOS | the build downloads Binaryen itself; delete `.cache/binaryen-*` and rebuild |

## Roadmap

- Start-up: parse only the MyBatis mapper files the engine actually uses, on demand (85% of the engine build).
- Persistence of the in-memory database (export/import of the engine state).
- More of the Fluxnova suite (API and history packages) inside WebAssembly.
- npm publication.
- Object and JSON variables.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Security reports: [SECURITY.md](SECURITY.md). Changes: [CHANGELOG.md](CHANGELOG.md).

## License and third-party licenses

The project is licensed under the [Apache License 2.0](LICENSE).

The released module also contains third-party code under Apache-2.0, MIT, MPL-2.0 (H2) and GPLv2 with the Classpath
Exception (the GraalVM runtime and the OpenJDK class library compiled into the module). The toolchain is built from
open-source sources only; no Oracle GraalVM binary is used. Every component, version, license and obligation is listed
in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md), explained in [docs/licensing.md](docs/licensing.md) (including
what a company should have its counsel confirm), and shipped in `licenses/` with every package.
