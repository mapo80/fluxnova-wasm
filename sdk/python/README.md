# fluxnova-wasm for Python

**The Fluxnova BPMN engine, compiled to WebAssembly, in Python: no Java, no Node.js.**

Deploy BPMN 2.0 models, start instances, complete tasks, move the clock and read the history with the real engine
(parser, JUEL expressions, gateways, timers, messages, history), from a plain Python process. The engine is the
WebAssembly module of the [fluxnova-wasm](../../README.md) project; it runs in V8 embedded in the process (the
`mini-racer` package), so the only thing to install is a wheel.

This package is the first SDK of a family that shares one API contract ([../spec/API.md](../spec/API.md)), one command
line ([../spec/CLI.md](../spec/CLI.md)) and one set of conformance scenarios ([../spec/conformance](../spec/conformance)).

```python
from fluxnova_wasm import create_engine

with create_engine() as engine:                          # about 2 s: module compilation and engine build
    engine.deploy(open("order.bpmn").read(), name="order.bpmn")
    state = engine.start_process("order", {"customer": "ACME"})
    state = engine.complete_task(state["tasks"][0]["id"], {"amount": 1500})   # JUEL conditions pick the branch
    print(state["activeActivityIds"])                    # ['approve']
    engine.advance_clock(2 * 24 * 3600 * 1000)           # timers fire on the engine clock you control
    print([a["activityId"] for a in engine.get_history(state["instanceId"])["activities"]])
```

## Contents

- [Installation](#installation)
- [Usage](#usage)
- [API reference](#api-reference)
- [Command line](#command-line)
- [How it works](#how-it-works)
- [Performance, size and memory](#performance-size-and-memory)
- [Limits](#limits)
- [Troubleshooting](#troubleshooting)
- [Building and testing](#building-and-testing)
- [License](#license)

## Installation

Requirements: Python 3.11 to 3.14 on macOS (arm64, x86_64), Linux (x86_64, arm64; glibc or musl) or Windows (x64,
arm64) - the platforms for which `mini-racer` publishes wheels. Nothing else: no JDK, no Node.js, no compiler.

```sh
pip install fluxnova_wasm-0.1.0-py3-none-any.whl      # the wheel of a release, or one you built (see below)
fluxnova version                                      # SDK, module version and checksum, V8 version
```

The wheel contains the engine module (gzip-compressed, 14 MB) and its loader; its single dependency is `mini-racer`
(V8 for Python). The module is never downloaded at run time: the wheel is complete and works offline. To run another
build of the module (for example a `dist/` folder you just built), pass `module_dir=...` to `create_engine` or set
`FLUXNOVA_WASM_MODULE_DIR`; the SHA-256 checksums in that directory's `SHA256SUMS` are verified before loading.

## Usage

### Errors

```python
from fluxnova_wasm import FluxnovaError, ParseError

try:
    engine.deploy(xml, name="broken.bpmn")
except ParseError as e:
    for p in e.problems:
        print(f"{p['line']}:{p['column']} [{p['elementId']}] {p['message']}")
    # 6:51 [calculate] One of the attributes 'class', 'delegateExpression', 'type', or 'expression' is mandatory on serviceTask. ...

try:
    engine.complete_task(task_id, {"amount": "abc"})
except FluxnovaError as e:
    print(e.type)        # ProcessEngineException
    print(e)             # Error while evaluating expression: ${amount > 1000}. ... (caused by ELException: Cannot coerce 'abc' to class java.lang.Long)
    print(e.cause)       # {'type': 'org.finos.fluxnova.bpm.impl.juel.jakarta.el.ELException', 'message': "Cannot coerce 'abc' ..."}
```

`validate(xml)` returns `{"valid": False, "problems": [...]}` instead of raising.

### asyncio

```python
import asyncio
from fluxnova_wasm import create_async_engine

async def main():
    async with await create_async_engine() as engine:     # the start runs in a worker thread
        await engine.deploy(xml)
        states = await asyncio.gather(*(engine.start_process("order", {"n": i}) for i in range(10)))

asyncio.run(main())
```

Every method of `AsyncEngine` is a coroutine with the same parameters as `Engine`. Each engine runs its calls in its own
worker thread, so the event loop is never blocked; calls to one engine run one after another in the order they were
made.

### Threads and several engines

An `Engine` can be shared by threads: calls are serialized. Each `create_engine()` call starts an independent engine
(its own deployments, instances, history and clock), and engines can run in parallel in different threads. The diagram
shows two threads sharing one engine and an `asyncio` program with its own engine:

```mermaid
flowchart LR
  thread_a["Thread A"] -- "call" --> lock_one["Engine 1<br/>lock: one call at a time"]
  thread_b["Thread B"] -- "waits, then calls" --> lock_one
  lock_one --> isolate_one["V8 isolate 1<br/>deployments, clock, database"]
  loop_node["asyncio event loop<br/>keeps running"] -- "await engine.deploy(...)" --> worker_two["AsyncEngine 2<br/>its own worker thread"]
  worker_two --> isolate_two["V8 isolate 2<br/>deployments, clock, database"]
```

### Time, jobs and incidents

There is no background job executor. Timers, asynchronous continuations and retries run when you move the clock
(`set_clock`, `advance_clock`) or call `execute_due_jobs()`. `set_clock` accepts an ISO-8601 string, a timezone-aware
`datetime`, epoch milliseconds, or `None` (back to real time); `advance_clock` accepts milliseconds or a `timedelta`.
Timers accept ISO 8601 dates, durations and cycles (`R3/PT1H`, `R/P1D`).

A job that fails does not make these calls raise: as with the engine's job executor, its retries go down, its last
error is kept, and an incident is opened when no retries are left. The clock result counts the failures:

```python
c = engine.execute_due_jobs()                 # {"time": ..., "executedJobs": 0, "failedJobs": 3}
job = engine.get_jobs(instance_id)[0]         # {"type": "async-continuation", "retries": 0, "exceptionMessage": ...}
incidents = engine.get_incidents(instance_id) # [{"type": "failedJob", "activityId": ..., "jobId": job["id"], ...}]
engine.get_state(instance_id)["incidentIds"]  # the same incidents, from the instance state
```

`get_state` also reports `waitingAtJoin`: the gateways where a token waits for the other branches of a parallel join
(those tokens are not in `activeActivityIds`).

### Many operations at once

```python
results = engine.batch([{"op": "startProcess", "key": "order"}] * 20)      # one envelope per command
results = engine.batch(commands, stop_on_error=False)
```

## API reference

`create_engine(*, history=None, enforce_history_time_to_live=None, bpmn_only=None, module_dir=None) -> Engine`
starts an engine (`history`: `"none" | "activity" | "audit" | "full"`, default `"full"`; `enforce_history_time_to_live`
default `True`). `create_async_engine(**same)` is the asynchronous version. Engines are context managers; `close()`
releases them.

| Method | Returns | Notes |
|---|---|---|
| `deploy(xml, *, name="process.bpmn")` | `{"deploymentId", "processDefinitions": [{"id", "key", "version", "name"}]}` | raises `ParseError` |
| `validate(xml, *, name=...)` | `{"valid", "problems", "processDefinitions"}` | deploys and removes; never raises for parser problems |
| `start_process(key, variables=None, *, business_key=None, definition_id=None)` | instance state | |
| `get_state(instance_id)` | `{"instanceId", "ended", "activeActivityIds", "tasks", "externalTasks", "messageSubscriptions", "timers", "waitingAtJoin", "incidentIds"}` | |
| `get_activities(instance_id)` | `list[str]` | sorted ids of the activities the instance waits in |
| `get_tasks(instance_id=None)` | `[{"id", "key", "name", "description", "instanceId", "assignee"}]` | `description` is the task's documentation |
| `complete_task(task_id, variables=None)` | instance state | |
| `get_external_tasks(*, topic=None, instance_id=None)` / `fetch_external_tasks(...)` | `[{"id", "activityId", "topic", "instanceId"}]` | |
| `complete_external_task(external_task_id, variables=None, *, worker_id=None)` | instance state | locks and completes |
| `correlate_message(name, *, instance_id=None, business_key=None, variables=None)` | instance state, or `{}` | |
| `get_clock()` | `{"time", "executedJobs", "failedJobs"}` | |
| `set_clock(time, *, execute_due_jobs=True, instance_id=None)` | `{"time", "executedJobs", "failedJobs"}` | |
| `advance_clock(ms, *, execute_due_jobs=True, instance_id=None)` | `{"time", "executedJobs", "failedJobs"}` | runs the jobs that became due |
| `execute_due_jobs(instance_id=None)` | `{"time", "executedJobs", "failedJobs"}` | a failing job does not raise |
| `get_jobs(instance_id=None)` | `[{"id", "type", "activityId", "retries", "exceptionMessage", "failedActivityId", "dueDate", "suspended", "instanceId"}]` | |
| `get_incidents(instance_id=None)` | `[{"id", "type", "activityId", "failedActivityId", "message", "jobId", "instanceId", "time"}]` | open incidents |
| `get_history(instance_id)` | `{"instanceId", "state", "activities": [{"activityId", "type", "name", "startTime", "endTime", "canceled"}], "variables"}` | |
| `delete_instance(instance_id, reason=None)` | instance state | |
| `reset()` | `{}` | fresh engine and database (about 15 ms) |
| `configure(*, history=None, enforce_history_time_to_live=None, bpmn_only=None)` | the options | rebuilds the engine |
| `batch(commands, *, stop_on_error=True)` | `[{"ok", "result" or "error", "durationMs"}]` | many operations in one call |
| `make_executable(xml)` | `{"xml", "variables", "applied"}` | simulation helper: turns a draft into an executable model |
| `explore(definition_id, *, cases=10, variables=None, max_steps=400)` | `{"cases", "actions", "flowNodes", "reachedFlowNodes", "stops", "errors", "elapsedMs"}` | simulation helper: drives cases over the branches |
| `request(op, args=None)` | the raw result | every operation of the protocol |
| `call_raw(request)` | the envelope | never raises for engine errors |
| `logs()` | `list[str]` | what the engine printed (Java standard output) |
| `close()`, `closed` | | |
| `last_duration_ms`, `startup_ms`, `module` | | time spent in the engine by the last call; start time; module files, version and checksum |

Results are dictionaries with the protocol's field names, typed with `TypedDict`s exported by the package
(`InstanceState`, `TaskInfo`, `JobInfo`, `IncidentInfo`, `History`, `DeployResult`, `ParseProblem`, ...; the package is
`py.typed`).

**Errors.** `FluxnovaError` has `type` (the engine's exception type such as `ProcessEngineException` or
`NullValueException`, `RequestError` for a request the bridge refused, `ModuleError`, `HostError`, `EngineClosed`),
`engine_message`, `cause` (the deepest cause `{"type", "message"}`) and `causes`; its message always ends with the
deepest cause, so an engine message such as "Please check the server logs" never comes alone. `ParseError` (a
`FluxnovaError`) adds `problems` and `warnings`; a document that is not well-formed XML is a `ParseError` too, with
the XML parser's line and column.

```mermaid
flowchart LR
  envelope_ok["Envelope ok true"] --> result_node["The result<br/>(a dictionary)"]
  envelope_err["Envelope ok false"] --> parse_check{"error.type"}
  parse_check -- "ParseError" --> parse_exc["ParseError<br/>problems, warnings"]
  parse_check -- "an engine exception" --> engine_exc["FluxnovaError<br/>type such as NullValueException,<br/>cause, causes"]
  parse_check -- "RequestError" --> request_exc["FluxnovaError type RequestError<br/>(unknown operation, wrong field)"]
  local_check["Before sending:<br/>NaN, infinity, unknown type"] --> local_exc["FluxnovaError type RequestError<br/>nothing is sent"]
  host_fail["Module missing or damaged,<br/>V8 failure, closed engine"] --> host_exc["FluxnovaError type ModuleError,<br/>HostError or EngineClosed"]
```

**Variables** are strings, integers, floats, booleans and `None`. Integers are exact over the 64-bit range (the engine
stores them as `long`); floats with an integral value come back as integers; NaN and infinities cannot be sent; objects
and lists are refused by the engine (`RequestError`).

## Command line

```sh
fluxnova version
fluxnova validate order.bpmn                       # FILE:LINE:COLUMN: [element] message; exit 1 if invalid
fluxnova run order.bpmn --var customer=ACME --step "complete enterOrder amount=1500" \
    --step "complete approve approved=true" --step "external register" --step "message confirmation" --step "advance P2D"
fluxnova explore order.bpmn --cases 50             # how many flow nodes the cases reach, how they stop
fluxnova conformance                               # the shared conformance scenarios (bundled)
fluxnova bench --actions 5000 --explore 200        # the project's benchmark workload
fluxnova repl                                      # deploy, start, complete, advance, history... interactively
```

`python -m fluxnova_wasm` is the same command. Every command accepts `--json`. Full specification:
[../spec/CLI.md](../spec/CLI.md).

## How it works

Everything happens inside the Python process: the SDK, V8 (as the `mini-racer` library), the loader and the module.

```mermaid
flowchart LR
  subgraph python_process["Python process"]
    sdk_api["fluxnova_wasm<br/>Engine / AsyncEngine"]
    module_files["Bundled files<br/>fluxnova-engine.wasm.gz, loader, SHA256SUMS"]
    subgraph v8_isolate["V8 isolate from mini-racer, one per engine"]
      js_globals["console, performance, fetch<br/>provided by the SDK"]
      js_loader["fluxnova-engine.js<br/>loader, unchanged"]
      wasm_module["fluxnova-engine.wasm<br/>bridge, Fluxnova engine, H2 in memory"]
      js_globals --> js_loader
      js_loader --> wasm_module
    end
    module_files -- "verified bytes, 1 MB pieces" --> js_globals
    sdk_api -- "JSON request" --> wasm_module
    wasm_module -- "JSON envelope" --> sdk_api
  end
```

1. `create_engine()` finds the module (bundled, `module_dir` or `FLUXNOVA_WASM_MODULE_DIR`), decompresses it and checks
   its SHA-256 and the loader's against `SHA256SUMS`.
2. It creates a V8 isolate and gives it what the generated loader expects from a JavaScript environment: `console`
   (kept in memory, see `logs()`), `performance.now()` and a `fetch()` that returns the module bytes (handed over in
   1 MB pieces).
3. The loader instantiates the module and runs its `main`, which builds the engine (MyBatis mappings, H2 schema) and
   installs `__fluxnovaWasmCall(json) -> json`.
4. Every API call is one JSON request and one JSON envelope through that function ([protocol](../spec/API.md#appendix-a-the-protocol-under-the-api)).
   The async API runs the same calls in one worker thread per engine.

The SDK does not use Node.js, a JVM or a subprocess. Why V8 and not a pure WebAssembly runtime such as Wasmtime: see
[../spec/HOSTS.md](../spec/HOSTS.md) (it runs the engine, but its garbage collector settings are not yet exposed to
Python and it is about 100 times slower with the defaults).

## Performance, size and memory

Medians of 3 cold processes, module 0.1.1 (45 MB), Apple silicon laptop, Python 3.11; the same workload as the
project's benchmark (`fluxnova bench --actions 5000 --explore 200`), with the JavaScript package on Node and the engine
on a JVM measured on the same machine:

| | Python (this SDK) | Node 22 (JavaScript package) | JVM (separate process) |
|---|---:|---:|---:|
| engine ready | 1.97 s | 1.90 s | 1.91 s |
| first deploy | 131 ms | 121 ms | 286 ms |
| deploy (warm) | 9.6 ms | 12.5 ms | 16.1 ms |
| start an instance | 3.8 ms | 5.1 ms | 14.5 ms |
| complete a user task (with an exclusive gateway) | 4.8 ms | 6.8 ms | 16.7 ms |
| 5000 actions | 15.2 s | 18.0 s | 9.5 s |
| explore, 200 cases | 2.11 s | 2.74 s | 1.88 s |
| reset() | 14 ms | | |
| process memory (RSS), ready / after 5000 actions | 699 / 707 MiB | 580 / 650 MiB | not measured |

The engine runs in V8 in both the Python and the Node column, so their speeds are close; the JVM's JIT overtakes both
on long runs. A second engine in the same process adds about 380 MiB. Of the 1.97 s of start-up, about 0.5 s goes to
decompressing, verifying and handing the module to V8, about 0.1 s to compiling it and about 1.4 s to building the
engine inside the module.

| Size | |
|---|---:|
| wheel (download) | 14.1 MB |
| `mini-racer` wheel (download, per platform) | 15-22 MB |
| installed: `fluxnova_wasm` (module compressed) | 14 MB |
| installed: `mini-racer` (V8 and its ICU data) | 61 MB |
| total installed | about 75 MB |

## Limits

- The limits of the engine in WebAssembly apply (see the [project README](../../README.md#status-and-limits)): no
  script engines, no Java delegates of your own, no background job executor, in-memory database, flat variables.
- Start-up is about two seconds per engine and is not cached across processes (V8 compiles the module in each
  process). Keep an engine and `reset()` it instead of creating new ones.
- Memory: about 700 MiB for the first engine and 380 MiB for each additional one.
- `mini-racer` must be importable: it publishes wheels for macOS, Linux (glibc 2.27+, musl) and Windows on x86_64 and
  arm64; on other platforms there is no V8 for Python. On Python 3.14 it prints a `DeprecationWarning` about ctypes
  structure packing (harmless; it becomes an error in Python 3.19 unless mini-racer is updated).
- An application that initializes `mini-racer` itself before the first engine keeps its own V8 flags; with
  `--single-threaded` (mini-racer's default) the engine is about 3.5 times slower to start and 5 times slower per step.
  `FLUXNOVA_WASM_V8_FLAGS` sets the flags explicitly.
- `explore` reports counts of reached flow nodes, not their ids (proposed for the next version, see
  [API.md](../spec/API.md#proposed-for-the-next-version)).

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `ModuleError: fluxnova-engine.wasm not found ... no bundled module` | the package was installed (or is run) from the sources, which have no module: install the wheel built by `scripts/build.sh`, or set `FLUXNOVA_WASM_MODULE_DIR` to a `dist/` folder |
| `ModuleError: checksum mismatch` | the module or loader differs from `SHA256SUMS`: reinstall the wheel or rebuild the directory |
| `HostError: the 'mini-racer' package is required` | `pip install "mini-racer>=0.14.1,<0.15"` (installed automatically with the wheel) |
| `HostError: the engine did not start ... CompileError` | a V8 without WasmGC or final exception handling: use mini-racer 0.14 or later |
| Start-up takes 6-7 s and steps 15-20 ms | V8 runs single-threaded because something initialized mini-racer before the SDK; create the engine first or set `FLUXNOVA_WASM_V8_FLAGS=""` |
| `ENGINE-12018 History Time To Live (TTL) cannot be null` | add `historyTimeToLive` to the process, or `create_engine(enforce_history_time_to_live=False)` |
| `Unknown property used in expression` | a variable read by a condition is missing: pass it with `start_process` / `complete_task` |
| A timer never fires | there is no background executor: call `advance_clock()`, `set_clock()` or `execute_due_jobs()` |
| `failedJobs` is not 0, the instance does not move | a job failed: `get_jobs()` shows its retries and last error, `get_incidents()` the incident opened when no retries are left |
| `RequestError: the request cannot be encoded as JSON` | a variable is NaN, infinite or of another Python type |

## Building and testing

```sh
scripts/build.sh                          # the module: dist/ (see the project README)
sdk/python/scripts/build.sh [dist]        # the wheel: build/sdk-python/dist/fluxnova_wasm-0.1.0-py3-none-any.whl
sdk/python/scripts/test.sh python3.11     # clean virtual environment, no java/node on the PATH, pytest + conformance
sdk/python/scripts/test.sh python3.14
```

`build.sh` verifies the module against `dist/SHA256SUMS`, assembles the package in `build/sdk-python/` (the project's
build directory, or `$FLUXNOVA_WASM_BUILD/sdk-python`) with the module compressed, the loader, the checksums, the module
version, the conformance scenarios and the license files, and builds the wheel there with `pip wheel`. Nothing is
written under `sdk/`. The module is never committed: it comes from the build or from a release archive.

`test.sh` creates a virtual environment, checks that neither `java` nor `node` can be found on its `PATH`, installs the
wheel and `pytest`, runs the unit tests, the API tests against a real engine, the concurrency and `asyncio` tests, the
CLI tests and the 27 conformance scenarios (traces identical to the engine on a JVM), then `fluxnova conformance`.
It sets `PYTHONDONTWRITEBYTECODE` and disables the pytest cache, so the source tree stays clean.

The expected traces of the conformance scenarios are recorded on the JVM with `tools/record_expected.py` (needs Java
21 and the host classes of a build; see [../spec/conformance/README.md](../spec/conformance/README.md)).

## License

Apache License 2.0. The wheel contains the WebAssembly module, which includes third-party code (Apache-2.0, MIT,
MPL-2.0, GPLv2 with the Classpath Exception): see `THIRD-PARTY-NOTICES.md` and `licenses/` in the wheel and the
[project's licensing notes](../../docs/licensing.md). `mini-racer` (ISC) and the V8 it contains (BSD-3-Clause) are
installed as a separate package under their own licenses.
