# fluxnova-wasm SDK API contract

Version **1.0** of the contract. Every SDK of the family (Python, .NET, Java, TypeScript, ...) implements the operations
below with the same names (in the naming convention of its language), the same parameters, the same results and the
same errors, on top of the same WebAssembly module. The shared conformance scenarios in [`conformance/`](conformance/)
check that they behave identically; the command line every SDK ships is specified in [CLI.md](CLI.md); which runtime
can run the module in which language is in [HOSTS.md](HOSTS.md).

- [Concepts](#concepts)
- [Naming conventions](#naming-conventions)
- [Creating and closing an engine](#creating-and-closing-an-engine)
- [Operations](#operations)
- [Results](#results)
- [Errors](#errors)
- [Variables](#variables)
- [Concurrency and asynchronous use](#concurrency-and-asynchronous-use)
- [The module: where it comes from, verification, versions](#the-module-where-it-comes-from-verification-versions)
- [The JavaScript package and this contract](#the-javascript-package-and-this-contract)
- [Proposed for the next version](#proposed-for-the-next-version)
- [Appendix A: the protocol under the API](#appendix-a-the-protocol-under-the-api)
- [Appendix B: what the host provides to the module](#appendix-b-what-the-host-provides-to-the-module)

## Concepts

```mermaid
flowchart LR
  APP["Your code"] --> SDK["SDK (Python, .NET, Java, TypeScript)<br/>typed API, errors, CLI"]
  SDK -- "JSON request (string)" --> HOST["Host<br/>a runtime with WasmGC + exceptions"]
  HOST --> MOD["fluxnova-engine.wasm<br/>bridge + Fluxnova engine + H2 in memory"]
  MOD -- "JSON envelope (string)" --> SDK
```

| Term | Meaning |
|---|---|
| **module** | `fluxnova-engine.wasm` and its loader `fluxnova-engine.js`, produced by the build (`dist/`) or a release. |
| **host** | What runs the module: a JavaScript engine (V8, SpiderMonkey, JavaScriptCore) or a WebAssembly runtime that supports WasmGC and exception handling (see HOSTS.md). |
| **bridge** | The Java class inside the module that receives one JSON request and returns one JSON envelope. |
| **engine** | One instance of the module with its own heap: its own deployments, instances, history, clock. |
| **operation** | One request of the protocol (`deploy`, `startProcess`, ...). Every API method is one operation, except the helpers marked *derived*. |

## Naming conventions

The canonical names are the protocol's (camelCase). Each SDK spells them in its language's convention; parameter and
result field names follow the same rule for typed results, while dictionary-shaped results (Python, TypeScript) keep the
protocol field names exactly.

| Canonical | Python | .NET | Java | TypeScript |
|---|---|---|---|---|
| `createEngine` | `create_engine()` / `create_async_engine()` | `FluxnovaEngine.CreateAsync()` / `Create()` | `FluxnovaEngine.create()` | `createEngine()` |
| `startProcess(key, variables, {businessKey, definitionId})` | `start_process(key, variables, business_key=, definition_id=)` | `StartProcessAsync(key, variables, businessKey:, definitionId:)` | `startProcess(key, variables, StartOptions)` | `startProcess(key, variables, {businessKey, definitionId})` |
| result field `activeActivityIds` | `state["activeActivityIds"]` | `state.ActiveActivityIds` | `state.activeActivityIds()` | `state.activeActivityIds` |
| error `FluxnovaError.type` | `FluxnovaError.type` | `FluxnovaException.Type` | `FluxnovaException.type()` | `FluxnovaError.type` |
| error `ParseError.problems` | `ParseError.problems` | `ParseException.Problems` | `ParseException.problems()` | `ParseError.problems` |

Errors are exceptions named after the language's habit (`...Error` in Python and TypeScript, `...Exception` in .NET and
Java). Asynchronous variants follow the language: coroutines in Python (`AsyncEngine`), `Task` with the `Async` suffix
in .NET, `CompletableFuture` in Java, promises in TypeScript.

## Creating and closing an engine

`createEngine(options) -> Engine` starts an **independent** engine: every call creates a new one with its own memory.
Start-up costs about two seconds (module compilation by the host and engine build); create one engine and reuse it, and
use `reset()` between independent runs.

| Option | Type | Default | Meaning |
|---|---|---|---|
| `history` | `"none" \| "activity" \| "audit" \| "full"` | `"full"` | History level. `getHistory` needs at least `activity` for activities and `audit` for variables; `none` is the fastest. |
| `enforceHistoryTimeToLive` | boolean | `true` | Refuse processes without `historyTimeToLive`, like the engine on a server. |
| `bpmnOnly` | boolean | `false` | Do not build the DMN and CMMN engines. |
| `moduleDir` | path | the module bundled with the SDK | Directory with `fluxnova-engine.wasm`, `fluxnova-engine.js` and `SHA256SUMS` (a `dist/` folder or an unpacked release). Environment variable: `FLUXNOVA_WASM_MODULE_DIR`. |

The three engine options are applied with `configure` right after the start. `close()` releases the engine and its
memory; any later call fails with `FluxnovaError` of type `EngineClosed`. Engines also close when used as a context /
`using` / try-with-resources block. `startupMs` reports how long the start took, `lastDurationMs` how long the last call
spent inside the engine (the `durationMs` of its envelope).

## Operations

All operations are synchronous inside the engine; every SDK offers them synchronously and asynchronously (see
[Concurrency](#concurrency-and-asynchronous-use)). Parameters in *italics* are optional; omitted optional parameters
are not sent (the bridge applies its defaults). `variables` always defaults to an empty map.

| Operation | Parameters | Result | Errors (besides `HostError`, `EngineClosed`) |
|---|---|---|---|
| `configure` | *`history`*, *`enforceHistoryTimeToLive`*, *`bpmnOnly`* | `EngineOptions` (all three, as applied) | `RequestError` (history out of range). Drops everything, like `reset`. |
| `reset` | - | `{}` | - |
| `deploy` | `xml`, *`name`* (`"process.bpmn"`) | `DeployResult` | `ParseError` (also for a document that is not well-formed XML: one problem with the XML parser's line and column); `ProcessEngineException` for engine refusals that are not parser problems |
| `validate` | `xml`, *`name`* | `ValidationResult` (deploys and removes) | never raises for parser problems, including a document that is not XML (`valid: false`) |
| `startProcess` | `key` (or *`definitionId`*), *`variables`*, *`businessKey`* | `InstanceState` | `NullValueException` (no such key), `NotFoundException` (no such definition id), engine errors raised while running to the first wait state |
| `getState` | `instanceId` | `InstanceState` (`ended: true` and empty lists for an unknown or finished id) | - |
| `getActivities` *(derived)* | `instanceId` | `string[]` = `getState(...).activeActivityIds` | - |
| `getTasks` | *`instanceId`* | `TaskInfo[]` ordered by creation time | - |
| `completeTask` | `taskId`, *`variables`* | `InstanceState` of the task's instance | `RequestError` (no active task with that id), engine errors (for example a condition on a missing variable: `ProcessEngineException` with the expression and the cause) |
| `getExternalTasks` | *`topic`*, *`instanceId`* | `ExternalTaskInfo[]` | - |
| `fetchExternalTasks` *(alias)* | as `getExternalTasks` | as `getExternalTasks` (does not lock) | - |
| `completeExternalTask` | `externalTaskId`, *`variables`*, *`workerId`* (`"fluxnova-wasm"`) | `InstanceState` | `RequestError` (no active external task) |
| `correlateMessage` | `name`, *`instanceId`*, *`businessKey`*, *`variables`* | `InstanceState` of the instance that received it, or `{}` when the correlation did not identify one | `MismatchingMessageCorrelationException` (nobody or more than one instance waits) |
| `getClock` | - | `ClockResult` (`executedJobs` and `failedJobs` 0) | - |
| `setClock` | `time` (ISO-8601 text, epoch milliseconds, or `null` = real time; SDKs also accept their date type), *`executeDueJobs`* (`true`), *`instanceId`* | `ClockResult` | `RequestError` (not a time), `DateTimeParseException` (text that is not ISO-8601) |
| `advanceClock` | `ms` (milliseconds; SDKs also accept their duration type), *`executeDueJobs`* (`true`), *`instanceId`* | `ClockResult` | `RequestError` (not a number), `RunawayJobException` |
| `executeDueJobs` | *`instanceId`* | `ClockResult` | `RunawayJobException` (a job ran 100 times in the call); a failing job never raises: see below |
| `getHistory` | `instanceId` | `History` | - |
| `getJobs` | *`instanceId`* | `JobInfo[]` (timers, asynchronous continuations, failed jobs) ordered by id | - |
| `getIncidents` | *`instanceId`* | `IncidentInfo[]` (open incidents) ordered by time | - |
| `deleteInstance` | `instanceId`, *`reason`* (`"deleted"`) | `InstanceState` (ended) | `NotFoundException` (no such instance) |
| `batch` | `commands` (array of requests `{op, ...}`), *`stopOnError`* (`true`) | `Envelope[]`, one per command run | `RequestError` (commands not an array). Failures of single commands are in their envelopes, never raised. |
| `makeExecutable` | `xml` | `MakeExecutableResult` (simulation helper) | `ParseError` |
| `explore` | `definitionId`, *`cases`* (10), *`variables`*, *`maxSteps`* (400) | `ExploreResult` (simulation helper) | engine error for an unknown definition id |
| `request` *(escape hatch)* | `op`, *`args`* | the raw `result` | as the operation |
| `callRaw` *(escape hatch)* | a request object | the `Envelope`, never raises for engine errors | `HostError` |

There is no background job executor: timers, asynchronous continuations and retries run only when the clock is moved
(`setClock`, `advanceClock`) or `executeDueJobs` is called. The engine clock is the real time until the first
`setClock`/`advanceClock`, and fully controlled afterwards (`setClock(null)` returns to real time).

**Jobs, failures and incidents.** The due jobs run one at a time, earliest due date first. A job that fails is handled as
the engine's job executor would: its retries go down by one (it starts with 3), the failure's message is kept on the job
(`getJobs`: `retries`, `exceptionMessage`, `failedActivityId`), and when no retries are left the engine opens an
incident (`getIncidents`; the instance state lists it in `incidentIds`). A job with retries left and no retry delay runs
again in the same call. The other due jobs still run, and the call does not raise: `ClockResult.failedJobs` counts the
failed executions (`executedJobs` counts the successful ones). One exception: a job that runs 100 times in one call (a
model that keeps creating jobs due now, such as a loop through an asynchronous step) stops the call with
`RunawayJobException`, which names the activity.

**Moving the clock.** `advanceClock` and `setClock` run each due job with the engine clock on that job's due date, in
due-date order, as if the time had passed with a job executor running, and end on the requested time. A jump therefore
fires a timer cycle once for every repetition it passes: jumping five hours fires `R3/PT1H` three times, the same as
five steps of one hour. Timer events accept ISO 8601 dates, durations and cycles (`R3/PT1H`, `R/P1D`); a bounded cycle
fires exactly its number of repetitions, also when the clock stands exactly on the last one.

The simulation helpers: `makeExecutable` turns a draft into a deployable model (adds `isExecutable`, a history
time-to-live, ...) and reports what it changed in `applied`; `explore` starts `cases` instances one after another and at
every step completes what is waiting (user task, external task, message, due job), choosing variables so that cases
spread over the branches of each gateway (conditions with `==`, `!=`, `<`, `<=`, `>`, `>=` and their keyword forms,
boolean conditions, default branches, also for a gateway right after the start event); it reports how the cases
stopped (`stops`), the engine errors met (`errors`, with the first message of each in `errorMessages`) and how many flow
nodes were reached.

## Results

Results are JSON objects; the field names below are the protocol's.

| Type | Fields |
|---|---|
| `ProcessDefinition` | `id`, `key`, `version` (integer), `name` (nullable) |
| `DeployResult` | `deploymentId`, `processDefinitions: ProcessDefinition[]` (ordered by key) |
| `ValidationResult` | `valid`, `problems: ParseProblem[]`, `processDefinitions` (when valid) |
| `ParseProblem` | `message`, `line`, `column`, `elementId` (nullable), `elementIds: string[]`, `resource` (nullable) |
| `InstanceState` | `instanceId`, `ended`, `activeActivityIds: string[]` (sorted), `tasks: TaskInfo[]`, `externalTasks: ExternalTaskInfo[]`, `messageSubscriptions: [{name, activityId}]`, `timers: [{id, dueDate}]`, `waitingAtJoin: string[]` (gateways where a token waits for the other branches, one entry per waiting token, sorted; these tokens are not active, so they are not in `activeActivityIds`), `incidentIds: string[]` (open incidents) |
| `TaskInfo` | `id`, `key` (task definition key = activity id), `name`, `description` (the task's `documentation` in the model, or null), `instanceId`, `assignee` |
| `ExternalTaskInfo` | `id`, `activityId`, `topic`, `instanceId` |
| `ClockResult` | `time` (ISO-8601 UTC), `executedJobs` (successful job executions of the call), `failedJobs` (failed ones) |
| `JobInfo` | `id`, `type` (for example `timer-intermediate-transition` or `async-continuation`; nullable), `activityId`, `retries` (left; 0 = no longer runs, has an incident), `exceptionMessage` (last failure), `failedActivityId`, `dueDate`, `suspended`, `instanceId` |
| `IncidentInfo` | `id`, `type` (for example `failedJob`), `activityId`, `failedActivityId`, `message`, `jobId` (the failed job of a `failedJob` incident), `instanceId`, `time` |
| `History` | `instanceId`, `state` (`ACTIVE`, `COMPLETED`, `EXTERNALLY_TERMINATED`, ... or null), `activities: [{activityId, type, name, startTime, endTime, canceled}]` in the order they started, `variables` |
| `EngineOptions` | `history`, `enforceHistoryTimeToLive`, `bpmnOnly` |
| `Envelope` | `ok`, `result` (when ok), `error` (when not), `durationMs` |
| `MakeExecutableResult` | `xml`, `variables` (proposed values read from the conditions), `applied` (change -> count) |
| `ExploreResult` | `cases`, `actions`, `elapsedMs`, `flowNodes`, `reachedFlowNodes`, `stops` (reason -> count), `errors` (exception type -> count), `errorMessages` (exception type -> its first message) |

Ids are opaque strings. Times are ISO-8601 strings in UTC.

## Errors

Two exception types reach the caller, plus the SDK's own failures expressed with the same type:

| Exception | When | Members |
|---|---|---|
| `FluxnovaError` | The engine or the bridge refused an operation, or the SDK/host failed. | `type`, `message`, `engineMessage`, `cause`, `causes` |
| `ParseError` (a `FluxnovaError`) | A document cannot be deployed (`deploy`, `makeExecutable`). | the above + `problems: ParseProblem[]`, `warnings` |

- `type` is the engine's exception class (simple name: `ProcessEngineException`, `NullValueException`,
  `MismatchingMessageCorrelationException`, `NotFoundException`, `DateTimeParseException`, `RunawayJobException` (a job
  ran 100 times in one clock or job call), ...), `ParseError`, `RequestError` (the bridge
  refused the request: unknown operation, missing or mistyped field, unknown task id), or one of the SDK types:
  `ModuleError` (module missing or checksum mismatch), `HostError` (the runtime that runs the module failed),
  `EngineClosed`.
- `cause` is the deepest cause `{type, message}` (fully qualified Java class); `causes` lists every cause, outermost
  first.
- `message` = the engine's message followed by ` (caused by <SimpleType>: <first line of the cause>)` when there is a
  cause. Engine messages such as "An exception occurred in the persistence layer. Please check the server logs" are never
  shown alone: the cause says what happened. `engineMessage` is the engine's message without the cause.
- Parser problems carry `line` and `column` (1-based) and `elementId` when the engine knows the element.
- `batch` never raises for a failing command: its envelope has `ok: false` and the `error` object (same fields).
- SDKs must not validate arguments beyond encoding them as JSON: the engine decides (so every SDK reports the same error
  for the same mistake). Values that JSON cannot carry (NaN, infinities, objects of unknown types) are refused by the SDK
  with `RequestError` before anything is sent.

## Variables

Process variables are flat: a map from name to a **string, number, boolean or null**. Objects and arrays are refused by
the bridge (`RequestError`: "only strings, numbers, booleans and null are supported").

| JSON | Engine (Java) | Python | .NET | Java | TypeScript |
|---|---|---|---|---|---|
| string | `String` | `str` | `string` | `String` | `string` |
| integer (no fraction, no exponent) | `Long` (64-bit) | `int` | `long` | `long` / `Long` | `number` (exact up to 2^53-1) |
| decimal | `Double` | `float` | `double` | `double` / `Double` | `number` |
| boolean | `Boolean` | `bool` | `bool` | `boolean` | `boolean` |
| null | `null` | `None` | `null` | `null` | `null` |

- Integers are exact over the whole 64-bit range in every language with 64-bit integers; JavaScript numbers are exact
  only up to 2^53-1 (`Number.MAX_SAFE_INTEGER`), so the shared scenarios stay within that range. Integers beyond 64 bits
  become doubles in the engine.
- A decimal whose value is integral is returned as an integer (`4.0` comes back as `4`); compare numbers by value.
- NaN and infinities cannot be sent.
- Text is Unicode (UTF-16 inside the engine): any character, including characters outside the BMP, round-trips.
- Dates are not a variable type: send ISO-8601 text.
- Changing the type of an existing variable (number to text, integer to decimal, boolean to null, ...) is allowed and the
  last written value wins (scenario `09-variables-update`).

## Concurrency and asynchronous use

- **One engine = one thread of execution.** An engine runs one call at a time; SDKs serialize calls made from several
  threads (a lock or a single worker), so results are never interleaved. Two threads racing on the same instance cannot
  be tested (there are no concurrent transactions).
- **Several engines are independent**: separate heaps, deployments, clocks. They may run in parallel (one host isolate
  or store per engine).
- **Asynchronous API**: the asynchronous variant must never block the caller's event loop or thread pool for the
  duration of an engine call; the reference implementation (Python) runs each engine in a dedicated worker thread, and
  calls issued concurrently on one engine are executed one after another in the order they were made.
- **No background work**: the engine does nothing between calls (no job executor threads, no timers).

## The module: where it comes from, verification, versions

1. **Lookup**: the `moduleDir` option, then the `FLUXNOVA_WASM_MODULE_DIR` environment variable, then the copy bundled
   with the SDK package (wheel, NuGet package, jar, npm package). The SDK never downloads the module at run time.
2. **Verification**: the directory's `SHA256SUMS` (written by the build and the release) must contain the SHA-256 of
   `fluxnova-engine.wasm` and `fluxnova-engine.js`; the SDK computes both and refuses a mismatch (`ModuleError`). A
   bundled copy without `SHA256SUMS` is a packaging error.
3. **Versions**: the module version is in `module.json` (written when the SDK package is built) or the `package.json`
   of a `dist/` folder. An SDK release bundles exactly one module version and is tested with it (conformance scenarios);
   SDK and module versions move together (`SDK x.y.*` bundles module `x.y.*`). A `moduleDir` with another version is
   allowed (for testing a new build); conformance scenarios declare `since` when they need a newer module.
4. Each SDK reports SDK version, contract version, module version and module SHA-256 (`fluxnova version`).

## The JavaScript package and this contract

The contract starts from the JavaScript package of the project (`js/index.d.ts`, 0.1.1), which already has every
operation, result field and error member above. Four points of the contract are not yet in the JavaScript package; the
TypeScript SDK will add them:

| Topic | JavaScript package 0.1.1 | Contract 1.0 | Why |
|---|---|---|---|
| Independent engines | `createEngine()` returns the same engine within a realm; independent engines need `createWorkerEngine()` | `createEngine()` always returns an independent engine | Every other host isolates engines cheaply (one isolate each); one rule for every language. |
| Host failure types | `StartupError`, `WorkerError` | `HostError`, plus `ModuleError` and `EngineClosed` | Names that do not depend on the host technology. |
| Module identity | not exposed | module version and SHA-256 reported (`engine.module`, `fluxnova version`) | Needed to know what was tested. |
| Raw envelope | only `request()` (raises) | `callRaw()` returns the envelope without raising | CLI `repl raw`, tools. |

Documented as they are (no change planned in 1.x): `correlateMessage` returns `{}` when the correlation did not
identify an instance; `fetchExternalTasks` is an alias of `getExternalTasks` and does not lock (locking happens in
`completeExternalTask`); clock values are `Date`/ISO text/epoch milliseconds/`null` in JavaScript, and the language's
timezone-aware date and duration types elsewhere.

## Proposed for the next version

Nothing in this section exists today, in the module or in any SDK; it is listed so that the next version of the module
and of the contract can decide.

| Proposal | What it would add | Needs |
|---|---|---|
| `explore` reports ids | `reachedFlowNodeIds` and `endEventsReached` in `ExploreResult`, so the CLI can name the flow nodes no case reached (not in the module 0.1.1, which reports `reachedFlowNodes` as a count) | a bridge change (the bridge already computes the set, it reports only its size) |
| `correlateMessage` without an identified instance | `null` instead of `{}` | a major version (2.0) |

## Appendix A: the protocol under the API

One request is a JSON object `{"op": "<operation>", ...fields}`; the answer is an **envelope**:

```json
{"ok": true,  "result": { ... }, "durationMs": 4.81}
{"ok": false, "error": {"type": "ParseError", "message": "The BPMN document cannot be deployed",
                        "problems": [{"message": "...", "line": 6, "column": 51, "elementId": "calculate",
                                      "elementIds": ["calculate"], "resource": "order.bpmn"}], "warnings": []},
 "durationMs": 12.0}
{"ok": false, "error": {"type": "ProcessEngineException", "message": "Unknown property used in expression: ${amount > 1000}. ...",
                        "cause": {"type": "org...PropertyNotFoundException", "message": "Cannot resolve identifier 'amount'"},
                        "causes": [ ... ]}, "durationMs": 3.2}
```

| `op` | Request fields (bridge defaults) | `result` |
|---|---|---|
| `configure` | `history`, `enforceHistoryTimeToLive`, `bpmnOnly` | `EngineOptions` |
| `reset` | - | `{}` |
| `deploy` | `xml`, `name` (`process.bpmn`; `.bpmn` is appended when missing) | `DeployResult` |
| `validate` | `xml`, `name` | `ValidationResult` |
| `startProcess` | `key` or `definitionId`, `variables`, `businessKey` | `InstanceState` |
| `getState` | `instanceId` | `InstanceState` |
| `getTasks` | `instanceId` | `{"tasks": TaskInfo[]}` |
| `completeTask` | `taskId`, `variables` | `InstanceState` |
| `getExternalTasks` | `topic`, `instanceId` | `{"externalTasks": ExternalTaskInfo[]}` |
| `completeExternalTask` | `externalTaskId`, `variables`, `workerId` (`fluxnova-wasm`; locks for 60 s, then completes) | `InstanceState` |
| `correlateMessage` | `name`, `instanceId`, `businessKey`, `variables` | `InstanceState` or `{}` |
| `getClock` | - | `ClockResult` |
| `setClock` | `time` (string, number or null), `executeDueJobs` (true), `instanceId` | `ClockResult` |
| `advanceClock` | `ms` (number), `executeDueJobs` (true), `instanceId` | `ClockResult` |
| `executeDueJobs` | `instanceId` | `ClockResult` |
| `getHistory` | `instanceId` | `History` |
| `getJobs` | `instanceId` | `{"jobs": JobInfo[]}` |
| `getIncidents` | `instanceId` | `{"incidents": IncidentInfo[]}` |
| `deleteInstance` | `instanceId`, `reason` (`deleted`) | `InstanceState` |
| `batch` | `commands` (array of request objects), `stopOnError` (true) | `{"results": Envelope[]}` |
| `makeExecutable` | `xml` | `MakeExecutableResult` |
| `explore` | `definitionId`, `cases` (10), `variables`, `maxSteps` (400) | `ExploreResult` |

Encoding rules: UTF-8 JSON text on the SDK side, a JavaScript/Java string (UTF-16) at the module boundary; integral
numbers are read as 64-bit integers (doubles when they do not fit), other numbers as doubles; doubles with an integral
value are written without a fraction; NaN and infinities are written as `null`; dates as ISO-8601 strings. Unknown
fields are ignored; a field with the wrong JSON type is a `RequestError` ("Field 'taskId' must be a string").

The SDK sends exactly one request per API call (one crossing of the host boundary); `batch` runs many operations in one
crossing.

## Appendix B: what the host provides to the module

The module is GraalVM Web Image output for the WasmGC backend. It needs **WasmGC** (structs, arrays, `ref.cast`,
`i31`), **typed function references** and **exception handling in its final form** (`try_table`, `throw`,
`exnref`; the legacy `try`/`catch` instructions are not used), and has **no linear memory**. It imports 51 functions and
exports about 31,000 (most are reflection metadata, `META.*` and `SAM.*`). There are two ways to host it.

### B.1 A host with a JavaScript engine (what the SDKs use today)

Evaluate `fluxnova-engine.js` unchanged. It defines `globalThis.__fluxnovaWasmRuntime` and builds the 51 imports itself.
The host provides only:

| Global | Used for | Minimal implementation |
|---|---|---|
| `console.log`, `console.error` | Java `System.out` / `System.err` (SLF4J start-up notices) | keep or discard the lines |
| `performance.now()` | Java `System.nanoTime()` | milliseconds since start |
| `fetch(url)` | reading the `.wasm` file | resolve to `{ok: true, arrayBuffer: () => bytes}` with the module bytes |

Then:

```js
const ready = new Promise((r) => (globalThis.__fluxnovaWasmReady = r));
const config = new __fluxnovaWasmRuntime.GraalVM.Config();
config.wasm_path = "fluxnova-engine.wasm";          // passed to fetch()
await __fluxnovaWasmRuntime.run([], config);         // instantiates and runs main([]): builds the engine
await ready;                                         // main installed the entry point
const envelope = globalThis.__fluxnovaWasmCall(requestJson);   // synchronous, string in, string out
```

`run` with arguments behaves like the JVM command line (`Cli`), which the SDKs do not use. In Node the loader also
works through `require` (fs) instead of `fetch`; in browsers it uses `fetch`.

### B.2 A pure WebAssembly host (no JavaScript engine)

The host instantiates the module with its own implementation of the 51 imports and replicates the part of the loader
that converts values. This path was implemented and verified with Wasmtime (see HOSTS.md for its current limits). The
rules:

- Values typed `externref` are **JavaScript values** for the loader. A host represents them as host objects (strings,
  numbers, booleans, `undefined`, arrays) *and* as Java objects converted with `extern.convert_any`. The host must keep
  the two apart: an `externref` that wraps a GC object is a Java object and must be passed back unchanged.
- A "Java proxy" (what the loader builds with `toProxy`) can be represented by the Java object itself.
- Strings: a Java `String` is made with the exports `array.char.create(n)`, `array.char.write(arr, i, c)` for each
  UTF-16 unit and `string.fromchars(arr)`; read back with `string.tochars(s)`, `array.length`, `array.char.read`. A
  helper module (generated from the module's own type section, so the GC types are identical) can copy whole char arrays
  to and from linear memory and convert `anyref` and `externref`; the SDK prototype does so.
- Start-up: instantiate (the start function builds the image heap), then call `main(array.string.create(0))`. `main`
  builds the engine and calls the import `_WasmEntry.install___Function_V(this, call)` with a Java `Function` (as a
  proxy). To call it, find the export `SAM.<class> apply <ret> <arg>` whose class (`conversion.classfromencoding`)
  equals `object.getclass(call)`, and call it with the function object and a Java `JSString` made with
  `convert.create.jsstring(extern.wrap(<host string>))`. The result is a Java `JSString`:
  `extern.unwrap(convert.javatojavascript(result))` gives back the host string the module created through
  `_JSString.of`.

The 51 imports (module `interop` 20, `compat` 9, `jsbody` 21, `convert` 1). In `jsbody` the first parameter is the
JavaScript `this` (unused by static methods):

| Import | Signature | What the host does |
|---|---|---|
| `interop.Date.now` | () -> f64 | wall-clock time in epoch milliseconds |
| `interop.performance.now` | () -> f64 | monotonic milliseconds (Java `nanoTime`) |
| `interop.Math.acos`, `asin`, `atan`, `cosh`, `sinh`, `tanh` | (f64) -> f64 | the math function (JavaScript semantics: NaN for out-of-domain arguments) |
| `interop.Math.atan2` | (f64, f64) -> f64 | `atan2(y, x)` |
| `interop.genBacktrace` | () -> externref | any value describing the current stack (passed back to `formatStackTrace`) |
| `interop.formatStackTrace` | (externref) -> externref | a Java `String` with the stack text |
| `interop.getCurrentWorkingDirectory` | () -> externref | a Java `String` (`/root` in the loader) |
| `interop.llog` | (externref) -> () | log a value |
| `interop.runtime.setExitCode` | (i32) -> () | record the exit code of `main` |
| `interop.stdoutWriter.printChars`, `stderrWriter.printChars` | (externref) -> () | append the characters (the value made by `convert.proxyCharArray`) to the output buffer; a newline ends a line |
| `interop.stdoutWriter.flush`, `.close`, `stderrWriter.flush`, `.close` | () -> () | flush the pending line |
| `compat.f64rem`, `f32rem` | (f, f) -> f | IEEE remainder with the sign of the dividend (`fmod`, JavaScript `%`) |
| `compat.f64log`, `f64log10`, `f64sin`, `f64cos`, `f64tan`, `f64exp` | (f64) -> f64 | the math function |
| `compat.f64pow` | (f64, f64) -> f64 | `Math.pow` (NaN exponent gives NaN; `(+-1) ** Infinity` gives NaN) |
| `convert.proxyCharArray` | ((ref null $char[])) -> externref | a read-only view of a Java `char[]` (the only import with a GC type in its signature) |
| `jsbody._JSString.asString___String` | (this) -> externref | Java `String` with the characters of the host string `this` |
| `jsbody._JSString.of___String_JSString` | (this, s) -> externref | host string with the characters of the Java `String` `s` |
| `jsbody._JSConversion.javaScriptToJava___Object_Object` | (this, x) -> externref | null -> null; `undefined` -> `convert.create.jsundefined()`; Java object -> itself; boolean/number/string/other -> `convert.create.js{boolean,number,string,object}(extern.wrap(x))` |
| `jsbody._JSConversion.extractJavaScriptProxy___Object_Object` | (this, o) -> externref | the proxy of a Java object (the object itself is fine) |
| `jsbody._JSConversion.unproxy___Object_Object` | (this, p) -> externref | the Java object behind a proxy |
| `jsbody._JSConversion.extractJavaScriptString___String_Object` | (this, s) -> externref | host string from a Java `String` |
| `jsbody._JSConversion.asJavaObjectOrString___Object_Object` | (this, o) -> externref | `o` if it is a Java object, else a Java `String` of `String(o)` |
| `jsbody._JSConversion.javaScriptUndefined___Object` | (this) -> externref | the host's `undefined` |
| `jsbody._JSFunctionIntrinsics.isUndefined___Object_Z` | (this, o) -> i32 | 1 if `o` is `undefined` |
| `jsbody._JSBoolean.javaBoolean___Boolean` | (this) -> externref | `box.boolean(this)` |
| `jsbody._JSNumber.javaDouble___Double` | (this) -> externref | `box.double(this)` |
| `jsbody._JSObject.get___Object_Object` | (this, key) -> externref | property `key` of `this` (`length` and indices of arrays) |
| `jsbody._JSObject.typeofString___JSString` | (this) -> externref | the JavaScript `typeof` of `this` as a host string |
| `jsbody._JSValue.stringValue___String` | (this) -> externref | `String(this)` (`"undefined"` for null/undefined) |
| `jsbody._JSSymbol.referenceEquals___JSSymbol_JSSymbol_JSBoolean` | (this, a, b) -> externref | host boolean `a === b` |
| `jsbody._WasmEntry.install___Function_V` | (this, call) -> externref | keep `call` (the engine's entry point); return `undefined` |
| `jsbody._WebImageUtil.random___D` | (this) -> f64 | a random number in [0, 1) |
| `jsbody._FileSystemInitializer.prefetchedLibraryNames___JSObject` | (this) -> externref | an empty array |
| `jsbody._FileSystemInitializer.prefetchedLibraryContent___String_String` | (this, name) -> externref | `undefined` |
| `jsbody._FileSystemInitializer.clearPrefetchedLibraryContent___String_V` | (this, name) -> externref | nothing (`undefined`) |
| `jsbody._WebImageNativeLibrarySupport.loadPrefetchedJSLibrary___JSString_JSObject` | (this, content) -> externref | not used by the engine; fail |

Exports used by a pure WebAssembly host: `main`, `array.string.create`, `array.char.create`, `array.char.read`,
`array.char.write`, `array.length`, `string.fromchars`, `string.tochars`, `extern.wrap`, `extern.unwrap`,
`convert.create.jsstring`, `convert.create.jsboolean`, `convert.create.jsnumber`, `convert.create.jsobject`,
`convert.create.jsundefined`, `convert.javatojavascript`, `box.boolean`, `box.double`, `object.getclass`,
`conversion.classfromencoding`, and the `SAM.*` export of the entry point. When a JavaScript body fails, the loader
turns the error into a Java exception with `convert.throwjserror`; a host may instead trap (the engine is then
unusable and must be recreated).
