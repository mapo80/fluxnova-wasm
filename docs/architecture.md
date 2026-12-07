# Architecture

## Layers

```mermaid
flowchart TB
  subgraph js["JavaScript (your page, worker or Node process)"]
    API["fluxnova-wasm API<br/>createEngine / createWorkerEngine<br/>deploy, startProcess, completeTask, ..."]
    RT["runtime.js<br/>loads fluxnova-engine.js + .wasm"]
  end
  subgraph wasm["fluxnova-engine.wasm (WasmGC, one thread)"]
    ENTRY["WasmEntry<br/>installs __fluxnovaWasmCall(json)"]
    BRIDGE["Bridge<br/>JSON in, JSON envelope out"]
    ENGINE["Fluxnova engine 3.1.1<br/>BPMN parser, JUEL, history, timers"]
    MB["MyBatis<br/>(mappings parsed once per process)"]
    H2["H2, in-memory database"]
    SVM["Substrate VM runtime<br/>(GC by the browser / V8)"]
  end
  API -- "JSON request (string)" --> RT
  RT --> ENTRY --> BRIDGE --> ENGINE --> MB --> H2
  BRIDGE -- "JSON envelope (string)" --> API
```

- The **host** (`host/src/main/java`) is plain Java: `Bridge` decodes a JSON request, calls the engine services
  (`RepositoryService`, `RuntimeService`, `TaskService`, `ExternalTaskService`, `ManagementService`, `HistoryService`)
  and encodes the answer. The same classes run on a JVM (`Cli stdio`), which is how the parity tests compare the two.
- `WasmEntry` (`host/src/web/java`) is the only WebAssembly-specific class: it uses Web Image's `@JS` interop to expose
  one function, `globalThis.__fluxnovaWasmCall(json) -> json`. After `main` returns the Java heap stays alive, and
  so does the engine.
- The **JavaScript API** (`js/src`) wraps that function: `createEngine()` runs it in the current realm,
  `createWorkerEngine()` in a Web Worker (browser) or worker thread (Node) and forwards calls by message.
- Strings cross the boundary once per call (one JSON request, one JSON envelope). `batch()` sends many operations in a
  single crossing.

## A process instance, step by step

```mermaid
sequenceDiagram
  participant App as Your code
  participant API as fluxnova-wasm API
  participant W as Web Worker
  participant E as Engine (wasm)
  App->>API: createWorkerEngine()
  API->>W: init
  W->>E: load .wasm, run main (engine build, H2 schema)
  W-->>API: ready
  App->>API: deploy(xml)
  API->>W: {op: "deploy", xml}
  W->>E: __fluxnovaWasmCall(json)
  E-->>W: {ok, result: {processDefinitions}}
  W-->>API: envelope
  App->>API: startProcess("order", {customer})
  API->>W: {op: "startProcess", ...}
  W->>E: call
  E-->>App: state: waiting in "enterOrder", task id
  App->>API: completeTask(id, {amount: 1500})
  E-->>App: gateway evaluated (JUEL), waiting in "approve"
  App->>API: advanceClock(2 days)
  E-->>App: due timers executed, instance ended
  App->>API: getHistory(instanceId)
  E-->>App: activities in order, variables
```

## Single thread, explicit time

A browser tab, a Web Worker and the WebAssembly module have one thread. The engine is configured accordingly:

| Engine feature | On a JVM server | In fluxnova-wasm |
|---|---|---|
| Job executor (timers, async continuations, retries) | background threads | **off**; jobs run when you call `executeDueJobs()`, `advanceClock()` or `setClock()` |
| Engine clock | system time | system time until you call `setClock`/`advanceClock` (then fully controlled) |
| Database | any supported database | H2 in memory, one per engine, dropped by `reset()` |
| Concurrency | optimistic locking between threads | calls are serialized |

## The build chain

```mermaid
flowchart LR
  S["oracle/graal sources<br/>tag vm-25.6.5.1"] --> MX["mx build<br/>(labsjdk CE 25)"]
  MX --> GV["GraalVM + Web Image<br/>(native-image --tool:svm-wasm)"]
  J["Fluxnova, MyBatis, H2 ...<br/>Maven Central, SHA-256 pinned"] --> P["prepare_h2.py<br/>(repackage H2)"]
  H["host/ Java sources"] --> C["javac"]
  M["native/ reachability metadata<br/>+ substitution"] --> NI
  P --> NI["native-image --tool:svm-wasm<br/>closed-world AOT compilation"]
  C --> NI
  GV --> NI
  NI --> WA["fluxnova-engine.js.wasm<br/>+ loader"]
  WA --> O["wasm-opt -O1<br/>(Binaryen)"]
  O --> D["dist/<br/>wasm, loader, API, types,<br/>licenses, .gz/.br, SHA256SUMS"]
```

See [build.md](build.md) for the details and the problems solved along the way.
