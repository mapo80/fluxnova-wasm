# Performance

All numbers are **medians of 3 runs** on an Apple M-series laptop (arm64, 10 cores), Node 22.23.5, Chromium 153 and
WebKit 26.6 headless (Playwright 1.63). Raw results: [`bench/results/`](../bench/results/); charts are drawn from them
by `node bench/charts.mjs`. Every benchmark starts a fresh process or a fresh browser context (cold start).

How to reproduce:

```sh
node bench/node.mjs --repetitions 5 --json build/bench-node.json            # WebAssembly in Node
BENCH_BACKEND=jvm node bench/node.mjs --json build/bench-jvm.json            # same workload on the JVM (Cli stdio)
BENCH_HISTORY=none node bench/node.mjs                                        # another history level
node bench/browser.mjs --browsers chromium,webkit --json build/bench-browser.json
node bench/check-budgets.mjs build/bench-node.json build/bench-browser.json   # what CI runs
```

Workload: deploy of a small order process, start, complete a user task with a variable that drives an exclusive
gateway; "5000 actions" = 1250 cases of a parallel-gateway process (start, two tasks, join, one more task);
"explore" = 200 automatically driven cases (`explore()`).

## Final numbers

| | WebAssembly, Node | WebAssembly, Chromium | WebAssembly, WebKit | JVM (cold process) |
|---|---:|---:|---:|---:|
| engine ready (load, compile, engine build) | **1.59 s** | **1.31 s** | **1.47 s** | 3.61 s (process start + engine build) |
| first deploy | 74 ms | 83 ms | 78 ms | 260 ms |
| deploy (warm) | 9.5 ms | 11.9 ms | 14 ms | 25 ms |
| start an instance | 3.6 ms | - | - | 13 ms |
| complete a user task (gateway included) | 4.9 ms | 4.1 ms | 10 ms | 15 ms |
| 5000 actions | 15.0 s | (1000: 2.8 s) | (1000: 4.6 s) | 11.2 s |
| explore, 200 cases | 2.45 s | - | - | 1.58 s |
| reset() | 17 ms | - | - | - |
| memory | engine heap 157 MiB, process RSS 523 MiB | browser RSS 720 MiB | browser RSS 1146 MiB | - |

![start-up](img/startup.svg)
![steady state](img/steady-state.svg)
![throughput](img/throughput.svg)

Reading the comparison with the JVM: the WebAssembly module is compiled ahead of time, so it starts and runs short
sessions faster than a cold JVM. Over thousands of operations HotSpot's JIT catches up and overtakes it (5000 actions:
11.2 s on the JVM, 15.0 s in WebAssembly).

## Size

| | before | after |
|---|---:|---:|
| `fluxnova-engine.wasm` raw | 37.8 MB | **35.3 MB** |
| gzip -9 | 13.0 MB | **11.6 MB** |
| brotli -11 | 9.3 MB | **8.4 MB** |
| loader `fluxnova-engine.js` (gzip) | 22.6 KB | 22.6 KB |

![size](img/size.svg)

## Memory

Engine heap (V8 `heapUsed` after a full GC; WasmGC objects live in the V8 heap) for 1 case, 100 actions, 5000 actions
and after `reset()`:

![memory](img/memory.svg)

| history level | after 1 case | after 100 actions | after 5000 actions | after reset() | 5000 actions |
|---|---:|---:|---:|---:|---:|
| full (default) | 156.5 MiB | 157.1 MiB | 182.6 MiB | 155.1 MiB | 15.0 s |
| audit | 156.5 MiB | 157.1 MiB | 182.7 MiB | 155.1 MiB | 14.9 s |
| activity | 156.5 MiB | 157.1 MiB | 182.7 MiB | 155.2 MiB | 14.6 s |
| none | 156.4 MiB | 156.5 MiB | 155.9 MiB | 155.1 MiB | **11.4 s** |

- Memory grows only with the data kept by the engine (finished instances stay in the history tables of the in-memory
  database: about 5 KB per action with history), and `reset()` returns to the initial value: no leak between engines.
- With `history: "none"` the heap stays flat under load and 5000 actions take 24% less time; `getHistory()` then has
  nothing to report. Use `createEngine({ history: "none" })` for simulation loads.

## Optimizations kept

Each was measured before and after; the parity tests stayed green.

![before and after](img/before-after.svg)

| Optimization | Before | After | Notes |
|---|---:|---:|---|
| MyBatis mappings parsed once per process and shared by every engine (`PrebuiltMappings`) | reset() 1399 ms | **17 ms** | Parsing the ~40 mapper files is 85% of the engine build. The parsed configuration is reused by `reset()`/`configure()`. RSS after reset: 785 → 594 MiB. |
| `wasm-opt -O1` (Binaryen) | 37.8 MB, ready 1.56 s, first deploy 92 ms | **35.3 MB, 1.50 s, 68 ms** | measured A/B on the same build, 3 runs each |
| History level option (`configure`, `createEngine({history})`) | 5000 actions 15.0 s, heap +26 MiB | **11.4 s, flat** with `none` | opt-in; default stays `full` |
| One JSON crossing per call, `batch()` for many operations | - | - | API design; measured costs are dominated by the engine, not the boundary |

## Optimizations tried and not kept

| Tried | Result | Why not kept |
|---|---|---|
| MyBatis configuration built **at image build time** (`--initialize-at-build-time` for MyBatis, configuration stored in the image heap) | engine build in Java 1490 → **178 ms**, but module 37.8 → **89.3 MB** (gzip 28 MB) and engine ready 1.66 → **1.58 s** only | Web Image materializes the image heap with initialization code that runs at start-up: the parsing cost moves to module instantiation and the download size more than doubles. |
| `wasm-opt -O2`, `-O3`, `-Oz` | 33.7, 33.9, 33.2 MB | the optimized module traps (`unreachable`) at start; not investigated further |
| `wasm-opt --vacuum --remove-unused-module-elements` | 37.5 MB, no speed change | negligible |
| Disabling DMN/CMMN (`bpmnOnly`) for start-up | DMN + FEEL initialization costs ~2 ms in WebAssembly | no measurable gain; kept as an option only |
| `-H:ImageHeapObjectsPerFunction` | - | no effect on the build problem it was tried for |

## Where the start-up time goes

`Cli profile` times the engine configuration steps. Inside WebAssembly (Node), before sharing the mappings:

| Step | ms |
|---|---:|
| MyBatis mappings | 863 |
| JUEL expression manager | 57 |
| H2 connection and pool | 19 |
| everything else (schema creation, services) | 89 |
| **engine build** | **1028** |

Compiling the module (V8, lazy tiers) takes about 0.2 s; the rest of "engine ready" is the engine build above. The
next start-up gain would come from parsing only the mapper files the engine uses on demand (future work, see the
README roadmap).

## Budgets in CI

`bench/budgets.json` holds upper limits for size, start-up, deploy, step, throughput and memory, with roughly a 2.5×
margin over the numbers above because shared CI runners are slower and noisier. `bench/check-budgets.mjs` fails the
build when one is exceeded.
