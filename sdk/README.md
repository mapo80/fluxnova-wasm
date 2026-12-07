# fluxnova-wasm SDKs

**One engine module, several languages, the same behaviour everywhere.**

The project compiles the [Fluxnova](https://github.com/finos/fluxnova-bpm-platform) BPMN process engine (a fork of
Camunda 7) to a single WebAssembly module, `fluxnova-engine.wasm`. The SDKs in this folder make that one module usable
from other programming languages with **the same API, the same errors, the same command line and the same conformance
scenarios**. An application gets the real engine (BPMN parser, JUEL expressions, gateways, timers, messages, jobs and
incidents, history) as a library dependency: **no JVM, no Node.js, no server to install or run**.

> **Status: there is one SDK today, Python.** The .NET, Java and TypeScript SDKs described below as *planned* do not
> exist yet: this folder holds the contract they will follow (API, command line, conformance scenarios) and the notes
> on how each language can host the module. TypeScript and JavaScript applications can already use the project's
> JavaScript package.

```python
from fluxnova_wasm import create_engine

with create_engine() as engine:
    engine.deploy(open("order.bpmn").read(), name="order.bpmn")
    state = engine.start_process("order", {"customer": "ACME"})
    state = engine.complete_task(state["tasks"][0]["id"], {"amount": 1500})
    print(state["activeActivityIds"])        # ['approve']
```

## Contents

- [Why one module and several SDKs](#why-one-module-and-several-sdks)
- [How it fits together](#how-it-fits-together)
- [Quick start](#quick-start)
- [The API at a glance](#the-api-at-a-glance)
- [The command line](#the-command-line)
- [Conformance: the same result in every language](#conformance-the-same-result-in-every-language)
- [Languages and hosts](#languages-and-hosts)
- [Measured numbers](#measured-numbers)
- [Limits](#limits)
- [Adding an SDK for another language](#adding-an-sdk-for-another-language)
- [Layout of this folder](#layout-of-this-folder)
- [License](#license)

## Why one module and several SDKs

- **The real engine, not a re-implementation.** The module is the Fluxnova engine compiled ahead of time; a process
  behaves as it would on a Fluxnova server (the conformance scenarios compare every SDK with the engine on a JVM).
- **One build, every language.** The module is built and tested once. An SDK adds only a thin layer: it loads the
  module, sends JSON requests and turns the answers into typed results and errors.
- **Nothing to install besides a package.** The module is bundled in the SDK package (a wheel for Python) and verified
  with SHA-256 when it is loaded; it is never downloaded at run time.
- **One contract.** [`spec/API.md`](spec/API.md) defines the operations, results, errors and variable types;
  [`spec/CLI.md`](spec/CLI.md) the `fluxnova` command; [`spec/conformance/`](spec/conformance/) the scenarios every SDK
  must pass.

## How it fits together

**The layers.** Your application calls the SDK of its language; the SDK hands one JSON request to a host (today a
JavaScript engine embedded in the process as a library); the host runs the engine module, which contains the engine and
its in-memory database.

```mermaid
flowchart TB
  app["Application code"] --> sdk["Language SDK<br/>typed API, errors, CLI"]
  sdk -- "JSON request" --> host["Host: JavaScript engine embedded in the process<br/>(V8 through a library)"]
  host --> loader["Module loader<br/>fluxnova-engine.js"]
  loader --> wasm["Engine module<br/>fluxnova-engine.wasm"]
  subgraph module_box["Inside the module"]
    bridge["Bridge<br/>JSON in, JSON envelope out"] --> engine_core["Fluxnova engine<br/>parser, JUEL, jobs, history"]
    engine_core --> database["H2 database in memory"]
  end
  wasm --> bridge
  bridge -- "JSON envelope" --> sdk
```

**One call, end to end.** `complete_task` becomes one request; the bridge runs the engine command and returns an
envelope, which the SDK turns into a typed result or a typed error.

```mermaid
sequenceDiagram
  participant App as Application
  participant SDK as Python SDK
  participant Host as V8 isolate
  participant Bridge as Bridge in the module
  participant Engine as Fluxnova engine
  App->>SDK: complete_task(task_id, {"amount": 1500})
  SDK->>SDK: build request {"op": "completeTask", "taskId", "variables"}
  SDK->>Host: __fluxnovaWasmCall(request JSON)
  Host->>Bridge: call the module entry point
  Bridge->>Engine: TaskService.complete(task, variables)
  Engine-->>Bridge: gateway evaluated, instance waits in "approve"
  Bridge-->>Host: envelope {"ok": true, "result": state, "durationMs"}
  Host-->>SDK: envelope JSON
  alt ok is true
    SDK-->>App: InstanceState (dictionary)
  else ok is false
    SDK-->>App: raises FluxnovaError or ParseError (type, message, cause)
  end
```

**Errors.** Every failure reaches the application as one of two exception types, with the engine's own exception type
and its deepest cause.

```mermaid
flowchart LR
  env_error["Envelope with ok false"] --> is_parse{"error.type is ParseError?"}
  is_parse -- "yes" --> parse_error["ParseError<br/>problems: line, column, elementId"]
  is_parse -- "no" --> engine_error["FluxnovaError<br/>type, engineMessage, cause, causes"]
  sdk_fail["SDK or host failure"] --> sdk_error["FluxnovaError<br/>type ModuleError, HostError, EngineClosed"]
  bad_json["Value JSON cannot carry"] --> request_error["FluxnovaError<br/>type RequestError, nothing sent"]
```

**Loading.** Creating an engine verifies the bundled module, hands it to V8, compiles it and builds the engine. Times
measured with the Python SDK on an Apple silicon laptop (medians of three cold processes).

```mermaid
flowchart LR
  pkg["Installed package<br/>(wheel, 14 MB)"] --> bundled["Bundled module<br/>fluxnova-engine.wasm.gz + loader"]
  bundled --> verify["Decompress and verify SHA-256<br/>while handing the bytes to V8<br/>about 0.5 s"]
  verify --> compile["V8 compiles the module<br/>about 0.1 s"]
  compile --> build["Instantiate and build the engine<br/>(MyBatis mappings, H2 schema)<br/>about 1.4 s"]
  build --> ready["Engine ready<br/>1.97 s in total"]
```

**Threads and several engines.** Each engine has its own isolate and its own memory; one engine runs one call at a time,
and the asynchronous API runs each engine in its own worker thread.

```mermaid
flowchart LR
  thread_a["Thread A"] --> lock_one["Engine 1 lock"]
  thread_b["Thread B"] --> lock_one
  lock_one --> isolate_one["Engine 1: own V8 isolate,<br/>deployments, clock, database"]
  event_loop["asyncio event loop"] --> worker_two["Engine 2 worker thread"]
  worker_two --> isolate_two["Engine 2: own V8 isolate,<br/>deployments, clock, database"]
```

## Quick start

### Python (available)

```sh
pip install fluxnova_wasm-0.1.0-py3-none-any.whl     # a wheel from a release, or built with sdk/python/scripts/build.sh
fluxnova version
fluxnova validate order.bpmn
```

```python
from fluxnova_wasm import create_engine, ParseError

with create_engine() as engine:
    engine.deploy(open("order.bpmn").read(), name="order.bpmn")
    state = engine.start_process("order", {"customer": "ACME"}, business_key="order-1")
    state = engine.complete_task(state["tasks"][0]["id"], {"amount": 1500})
    engine.advance_clock(2 * 24 * 3600 * 1000)                 # timers fire on the engine clock
    print(engine.get_history(state["instanceId"])["activities"])
```

The full guide (asyncio, threads, errors, every method, troubleshooting): [`python/README.md`](python/README.md).

### .NET, Java, TypeScript (planned)

Not available yet. They will implement the same contract ([`spec/API.md`](spec/API.md)) with the naming conventions
of each language, pass the same conformance scenarios and ship the same `fluxnova` command. Until then, JavaScript and
TypeScript applications can use the project's JavaScript package directly (see the [project README](../README.md)).

## The API at a glance

Canonical names (each SDK spells them in its language's convention: `complete_task` in Python, `CompleteTaskAsync` in
.NET, `completeTask` in Java and TypeScript). Details, parameters and errors: [`spec/API.md`](spec/API.md).

| Operation | What it does |
|---|---|
| `createEngine(options)` / `close()` | start an independent engine (history level, TTL enforcement, DMN/CMMN on or off) / release it |
| `deploy(xml, name)` | deploy a BPMN document; parser problems come back as `ParseError` with line, column and element |
| `validate(xml)` | check a document without keeping it: `{valid, problems}` |
| `startProcess(key, variables, businessKey)` | start an instance; returns its state |
| `getState(instanceId)` | active activities, tasks, external tasks, message subscriptions, timers, tokens waiting at joins, incidents |
| `getTasks(instanceId)` / `completeTask(taskId, variables)` | user tasks (with their documentation) / complete one |
| `getExternalTasks(topic)` / `completeExternalTask(id, variables)` | external tasks / lock and complete one |
| `correlateMessage(name, businessKey or instanceId, variables)` | deliver a message |
| `getClock()` / `setClock(time)` / `advanceClock(ms)` / `executeDueJobs()` | the engine clock and the due jobs (a failing job lowers its retries and opens an incident; the call reports `failedJobs`) |
| `getJobs(instanceId)` / `getIncidents(instanceId)` | jobs with retries left and last error / open incidents |
| `getHistory(instanceId)` | activities in order and variables |
| `deleteInstance(instanceId)` / `reset()` / `configure(options)` | delete one instance / drop everything / rebuild the engine |
| `batch(commands)` | many operations in one call |
| `makeExecutable(xml)` / `explore(definitionId, cases)` | simulation helpers: make a draft deployable / drive many cases over the branches |

Variables are strings, numbers (64-bit integers, doubles), booleans and null.

## The command line

Every SDK ships the same `fluxnova` command with the same output and exit codes ([`spec/CLI.md`](spec/CLI.md)):

```mermaid
flowchart LR
  cli["fluxnova"] --> cmd_version["version<br/>SDK, module, checksum, host"]
  cli --> cmd_validate["validate FILE<br/>parser problems, exit 1"]
  cli --> cmd_run["run FILE<br/>start and drive one instance"]
  cli --> cmd_explore["explore FILE<br/>drive many cases"]
  cli --> cmd_conformance["conformance<br/>shared scenarios"]
  cli --> cmd_bench["bench<br/>start-up and throughput"]
  cli --> cmd_repl["repl<br/>interactive session"]
```

```sh
fluxnova run order.bpmn --var customer=ACME --step "complete enterOrder amount=1500" \
  --step "complete approve approved=true" --step "external register" --step "message confirmation" --step "advance P2D"
```

## Conformance: the same result in every language

Scenarios are data, not code: BPMN files, a list of steps and the expected trace. The expected traces are recorded on
the engine running on a JVM; every SDK replays the same files through its own API and must produce identical traces.

```mermaid
flowchart LR
  scenarios["Scenarios as JSON data<br/>BPMN + steps"] --> jvm["Recorded on the engine on a JVM<br/>tools/record_expected.py"]
  jvm --> expected["Expected traces<br/>stored in each scenario"]
  expected --> py_runner["Python runner"]
  expected --> net_runner["Future .NET runner"]
  expected --> java_runner["Future Java runner"]
  expected --> ts_runner["Future TypeScript runner"]
  py_runner --> compare{"Trace identical to the JVM?"}
  net_runner --> compare
  java_runner --> compare
  ts_runner --> compare
  compare -- "yes" --> pass_node["pass"]
  compare -- "no" --> fail_node["fail, with the first differences"]
```

Today: **27 scenarios** (gateways, boundary and cycle timers, call activities, messages, parser errors, variables
rewritten with other values and types, failed jobs and incidents, tokens waiting at a join, task documentation,
listeners, batch, clock, history levels, simulation helpers, and the engine's error types). The Python SDK passes all
27 with traces identical to the JVM. Format and rules: [`spec/conformance/README.md`](spec/conformance/README.md).

## Languages and hosts

The host is what runs the module inside the application's process. Every language below has a JavaScript engine
available as a library, and that is what the SDKs use; the alternatives were measured and are described in
[`spec/HOSTS.md`](spec/HOSTS.md).

```mermaid
flowchart LR
  module_file["fluxnova-engine.wasm<br/>+ loader"]
  py_sdk["Python SDK<br/>available"] --> v8_py["V8 via mini-racer"]
  net_sdk[".NET SDK<br/>planned"] --> v8_net["V8 via ClearScript"]
  java_sdk["Java SDK<br/>planned"] --> v8_java["V8 via Javet"]
  ts_sdk["TypeScript SDK<br/>planned"] --> native_js["Node, Deno, Bun, browsers"]
  v8_py --> module_file
  v8_net --> module_file
  v8_java --> module_file
  native_js --> module_file
```

| Language | Status | Host | Verified |
|---|---|---|---|
| Python 3.11-3.14 | available | V8 14.4 embedded with `mini-racer` | full test suite and 27/27 conformance scenarios |
| .NET | planned | V8 embedded with `Microsoft.ClearScript.V8` | the unchanged module and loader run (deploy, start, complete) |
| Java | planned | V8 embedded with Javet (older V8 builds need the flag `--experimental-wasm-exnref`) | the unchanged module and loader run (deploy, start, complete) |
| TypeScript | planned (the project's JavaScript package exists today) | the runtime's own engine: Node, Deno, Bun, browsers | the JavaScript package runs unchanged in Node, Deno and Bun |

```mermaid
stateDiagram-v2
  direction LR
  state "Python SDK: available" as python_done
  state ".NET SDK: planned" as dotnet_next
  state "Java SDK: planned" as java_next
  state "TypeScript SDK: planned" as ts_next
  [*] --> python_done
  python_done --> dotnet_next
  python_done --> java_next
  python_done --> ts_next
```

## Measured numbers

Python SDK, module 0.1.1 (45 MB), Apple silicon laptop, medians of three cold processes, the workload of the project's
benchmark (`fluxnova bench --actions 5000 --explore 200`); the JavaScript package on Node and the engine on a JVM ran
the same workload on the same machine.

| | Python SDK | Node 22 | JVM (separate process) |
|---|---:|---:|---:|
| engine ready | 1.97 s | 1.90 s | 1.91 s |
| first deploy | 131 ms | 121 ms | 286 ms |
| deploy (warm) | 9.6 ms | 12.5 ms | 16.1 ms |
| start an instance | 3.8 ms | 5.1 ms | 14.5 ms |
| complete a user task (through a gateway) | 4.8 ms | 6.8 ms | 16.7 ms |
| 5000 actions | 15.2 s | 18.0 s | 9.5 s |
| process memory, engine ready / after 5000 actions | 699 / 707 MiB | 580 / 650 MiB | not measured |

| Size (Python) | |
|---|---:|
| wheel to download | 14.1 MB |
| `mini-racer` wheel to download (per platform) | 15-22 MB |
| installed: SDK with the compressed module | 14 MB |
| installed: `mini-racer` (V8) | 61 MB |

## Limits

- **Memory**: about 700 MiB of process memory for the first engine and about 380 MiB for each additional one.
- **Start-up is paid per process**: about two seconds to compile the module and build the engine; it is not cached
  across processes. Keep one engine and call `reset()` between runs.
- **Platforms**: measured on macOS (Apple silicon). Linux and Windows wheels of `mini-racer` exist (x86_64 and arm64)
  but the SDK has not been run there yet; the CI job prepared in `python/ci-job.yml` runs it on Linux.
- **The host is an embedded JavaScript engine.** The module needs WebAssembly garbage collection and exception handling,
  and was built with a JavaScript loader. A pure WebAssembly runtime (Wasmtime) runs the engine too, but today its
  language bindings cannot configure the garbage collector, so it starts in about 100 seconds and runs about 100 times
  slower; V8 runs it at the same speed as Node. The SDKs keep the host an internal detail, so a pure runtime can replace
  V8 later without changing the API: see [`spec/HOSTS.md`](spec/HOSTS.md).
- The limits of the engine in WebAssembly apply (one thread per engine, no background job executor, in-memory database,
  flat variables, no script engines other than JUEL): see the [project README](../README.md#status-and-limits).

## Adding an SDK for another language

```mermaid
flowchart TB
  step_host["1. Pick a host and load the module<br/>spec/HOSTS.md, spec/API.md appendix B"] --> step_protocol["2. Implement the envelope protocol<br/>one JSON request, one JSON envelope"]
  step_protocol --> step_api["3. Implement the operations and the two error types<br/>spec/API.md, the language's naming"]
  step_api --> step_module["4. Bundle the module with SHA256SUMS<br/>verify it when loading"]
  step_module --> step_conf["5. Write the conformance runner<br/>pass every scenario"]
  step_conf --> step_cli["6. Ship the fluxnova command<br/>spec/CLI.md"]
```

1. **Host**: load `fluxnova-engine.js` and `fluxnova-engine.wasm` in a JavaScript engine embedded in the language and
   give the loader `console`, `performance.now()` and a `fetch()` that returns the module bytes (API.md, appendix B.1);
   or, with a WebAssembly runtime, implement the 51 imported functions (appendix B.2).
2. **Protocol**: send `{"op": ..., ...}` and read `{"ok", "result" | "error", "durationMs"}` (appendix A).
3. **API**: one method per operation, results with the protocol's fields, `FluxnovaError` and `ParseError` in the
   language's style, synchronous and asynchronous.
4. **Module**: bundle it with its `SHA256SUMS` and the module version; verify the checksums before running it.
5. **Conformance**: implement the steps and expressions of [`spec/conformance/README.md`](spec/conformance/README.md)
   and pass all scenarios.
6. **CLI**: the `fluxnova` command with the commands, output and exit codes of [`spec/CLI.md`](spec/CLI.md).

## Layout of this folder

```text
sdk/
  README.md               this page
  README-SNIPPET.md       paragraph for the project README
  spec/
    API.md                the API contract, the protocol, the host functions
    CLI.md                the fluxnova command
    HOSTS.md              runtimes per language: verified status, measurements
    conformance/          scenarios (JSON), BPMN files, format description
  python/                 the Python SDK: package sources, tests, scripts, guide
    src/fluxnova_wasm/
    tests/
    scripts/build.sh      builds the wheel under build/sdk-python/ (nothing is written under sdk/)
    scripts/test.sh       clean environment without java and node, tests and conformance
    tools/                records the expected conformance traces on a JVM
    ci-job.yml            the CI job for the Python SDK
```

The engine module is never committed: the SDK packages take it from the build (`dist/`) or a release.

## License

Apache License 2.0, like the rest of the project. The SDK packages bundle the engine module, which contains third-party
code under Apache-2.0, MIT, MPL-2.0 and GPLv2 with the Classpath Exception: see
[THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) and [docs/licensing.md](../docs/licensing.md). The JavaScript
engines the SDKs use are separate dependencies under their own licenses (V8: BSD-3-Clause; `mini-racer`: ISC).
