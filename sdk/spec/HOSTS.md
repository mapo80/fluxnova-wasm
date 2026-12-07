# Hosts: what can run the module, in which language

The SDKs need a **host**: a runtime that executes `fluxnova-engine.wasm`. The module requires WebAssembly with
**garbage collection (WasmGC)**, **typed function references** and **exception handling in its final form**
(`try_table`/`exnref`: 13,886 `try_table` blocks, no legacy `try`/`catch`), has **no linear memory**, imports 51
functions written for a JavaScript environment and is started by a generated JavaScript loader (see
[API.md, appendix B](API.md#appendix-b-what-the-host-provides-to-the-module)).

There are three ways to host it outside Node.js and the browser:

| Route | What it is | What the SDK ships |
|---|---|---|
| **A. WebAssembly runtime** | A runtime with WasmGC (for example Wasmtime) embedded in the SDK's language; the SDK implements the 51 imports and the value conversions of the loader itself. | module + glue code |
| **B. Embedded JavaScript engine** | V8 (or another engine) embedded in the process as a library; the loader runs unchanged; the SDK provides three globals (`console`, `performance`, `fetch`). | module + loader + a few lines of glue |
| **C. Native library** | The same Java code compiled by GraalVM Native Image as a shared library (`--shared`) per operating system and CPU, called through the C ABI. No WebAssembly at all. | one native library per platform |

## Status by language (verified on macOS arm64 on 2026-12-07 unless marked)

| Language | A. WebAssembly runtime | B. Embedded JavaScript engine | Native runtime | C. Native library |
|---|---|---|---|---|
| **Python** | ⚠️ **Wasmtime 51** (`wasmtime` on PyPI): runs the whole engine (deploy, start, complete verified), but 100x slower than V8 and with a 1-minute first compilation; see [A in detail](#a-in-detail-wasmtime) | ✅ **V8 14.4 via `mini-racer` 0.14.1** (PyPI, ISC): the Python SDK. All 27 conformance scenarios identical to the JVM; Python 3.11 and 3.14 | - | not built (evaluation below) |
| **.NET** | ⚠️ `Wasmtime` 50.0.1 on NuGet uses the same C API as Python, with the same missing settings (GC heap size, collector); expect the same limits (not run) | ✅ **V8 via `Microsoft.ClearScript.V8` 7.5.1.1** (native packages for win/linux/osx, x64 and arm64): loader + module run unchanged, engine ready 1.88 s, deploy 129 ms, a step 10 ms (smoke test) | - | not built |
| **Java** | ❓ **Endive / Chicory** (pure Java, no native code; the project lists GC and exception handling as done): not run here. ❓ **GraalWasm**: exception handling experimental since 25.1 (`wasm.Exceptions=true`), WasmGC not confirmed | ✅ **V8 13.5 via Javet 4.1.2** (Maven Central): runs with the V8 flag `--experimental-wasm-exnref` (V8 13.5 still gates the final exception handling); engine ready 2.5 s, deploy 117 ms, a step 13 ms (smoke test). Javet 4.1.2 has no linux-arm64 or windows-arm64 natives | the engine itself runs on the JVM (it *is* Java): an in-process bridge needs no WebAssembly | - |
| **TypeScript / JavaScript** | - | - | ✅ **Node 22** (the project's tests), ✅ **Deno 2.7.7** (V8 14.6) and ✅ **Bun 1.3.12** (JavaScriptCore): the unchanged `dist/` package (`createEngine`, deploy, start, complete, `ParseError`) works in all three (smoke test: ready 1.8 s / 1.8 s / 2.2 s); browsers: Chromium, WebKit, Firefox (project tests) | - |

✅ verified here · ⚠️ runs, with limits that matter · ❓ not verified · - not applicable

**Conclusion.** Route **B** works in every language today, with the same module and the same loader, and gives the
same speed as Node (the engine runs in V8 in both cases). Route **A** is the lighter design and runs the engine, but
the WebAssembly runtimes with bindings are not ready for a WasmGC program with a Java-sized heap: the garbage collector
and its settings decide the result, and they are not exposed. The SDK family therefore uses B (Python with
`mini-racer`, .NET with ClearScript, Java with Javet or an in-process bridge, TypeScript natively) and keeps the A glue
documented (API.md, appendix B) to switch when the runtimes catch up. The host is an internal detail of each SDK: the
contract, the protocol and the conformance scenarios do not change.

## Numbers (Python SDK, route B, same machine and module)

Workload of the project's benchmark (`bench/node.mjs`; `fluxnova bench` runs the same), module 0.1.1 (45 MB),
medians of 3 cold processes, Apple silicon laptop.

| | Python (V8 via mini-racer) | Node 22 | JVM (bridge on Java 21, separate process) |
|---|---:|---:|---:|
| engine ready | 1.97 s | 1.90 s | 1.91 s |
| first deploy | 131 ms | 121 ms | 286 ms |
| deploy (warm) | 9.6 ms | 12.5 ms | 16.1 ms |
| start an instance | 3.8 ms | 5.1 ms | 14.5 ms |
| complete a user task (gateway) | 4.8 ms | 6.8 ms | 16.7 ms |
| 5000 actions | 15.2 s | 18.0 s | 9.5 s |
| explore, 200 cases | 2.11 s | 2.74 s | 1.88 s |
| process memory (RSS), engine ready | 699 MiB | 580 MiB | - |
| process memory after 5000 actions | 707 MiB | 650 MiB | - |

The JVM figures include the JSON round trip through a pipe to a separate `java` process (the project's JVM backend);
its memory is not measured by that benchmark. A second engine in the same Python process adds about 380 MiB (V8 shares
nothing between isolates); closing the engines returns to about 550 MiB (V8 keeps compiled code caches).

## B in detail

What the host must provide is three globals and the module bytes (API.md, B.1). Lessons from the three
implementations:

- **Passing the bytes**: the 45 MB module must reach the JavaScript heap. Passing it as one string argument cost more
  than 1 GB of process memory with mini-racer (the argument is serialized as script text); passing 1 MB base64 pieces
  into a preallocated `Uint8Array` costs nothing measurable (0.4 s). `Uint8Array.fromBase64` exists from V8 13.x; Javet
  4.1.2 (V8 13.5) needs a small decoder in JavaScript (or Javet's `ArrayBuffer` interop).
- **V8 flags**: mini-racer starts V8 with `--single-threaded` by default; with it start-up took 6.8 s and a step 17 ms,
  without it 1.9 s and 3.5 ms. The Python SDK starts V8 with its default threads. V8 builds older than 13.7 need
  `--experimental-wasm-exnref`.
- **Isolation**: one isolate (one `MiniRacer`, one `V8ScriptEngine`, one `V8Runtime`) per engine gives independent
  engines in one process.
- **Size**: `mini-racer` is a 15-22 MB wheel per platform (61 MB installed); ClearScript native packages and Javet
  native jars are of the same order (10-30 MB per platform).

## A in detail: Wasmtime

Diary of the attempt with `wasmtime` 51.0.0 from PyPI (C API of Wasmtime 51) on macOS arm64, with module 0.1.0 (35 MB):

1. **Features**: GC, function references and exception handling are supported (Tier 1 in Wasmtime's documentation);
   the module validates. Winch (the baseline compiler) crashes on it (no GC support).
2. **Compilation**: Cranelift did not finish in 20 minutes (one thread at 100%, up to 9 GB of memory). Two causes,
   found with per-function timing logs of the `wasmtime` CLI:
   - three image-heap initialization functions of 5.2, 3.9 and 1.9 MB of code (100,000 calls each); with the
     single-pass register allocator Cranelift even panics (`pc_rel <= max_pos_range` on aarch64);
   - an element segment of 270,876 constant expressions (`struct.new`, `array.new_default`) that fills the image-heap
     table at instantiation and is compiled as one function.

   A preparation step written for the experiment (Python, 3 s) splits the large functions into pieces of 16 KB (stack
   empty at the cut, locals passed as parameters) and moves the element segment into functions called before the
   original start function. With it, the module compiles in **42 s** (CLI) to **72 s** (Python, including
   preparation), producing a **284 MB** compiled artifact that can be cached on disk (`Module.serialize`; it must be
   recompiled for every Wasmtime version, setting and CPU). A module variant built with
   `-H:ImageHeapObjectsPerFunction=1000` reduces the largest function to 256 KB but keeps the element segment: it still
   does not compile in 10 minutes; with the element segment moved it compiles in 141 s (42 s with 16 KB pieces).
3. **Glue**: the 51 imports, implemented in Python (API.md, B.2). Only `convert.proxyCharArray` has a GC type in its
   signature; host functions can be created with the import's own function type. Java objects cross as `externref`
   wrapping GC references; strings are copied in bulk by a helper module generated at run time from the module's type
   section (identical GC types), with a linear memory for UTF-16 text. Result: the engine starts, deploys, starts and
   completes instances, with the same JSON results as V8.
4. **Speed**: with the default settings the engine is ready after **~100 s** (instantiation 1.4-3.2 s, engine build
   85-98 s), a deploy takes 1.4-2.4 s and a step 0.65 s, about 100 times slower than V8. Profiling shows the time in
   garbage collections: the GC heap starts at 0 bytes and grows step by step, and each collection traces about 315,000
   roots (43,955 globals holding Java statics and the 270,876-entry image-heap table).
5. **With a larger initial GC heap** (2 GB, set through a rebuilt C API with `Config::gc_heap_initial_size`, which the
   C API does not expose): engine ready **2.8-3.6 s**, first deploy **37-59 ms**, start **16-23 ms** (null, copying and
   deferred reference counting collectors). Loading the cached artifact takes 1.15 s, so a warm start is about 4.4 s,
   and the process peaks at 1.6 GB (the 284 MB artifact is mapped, the 2 GB heap is reserved and partly touched): more
   than V8 today. With 256 MB the deferred reference counting collector is still slow (66 s). Allocating and dropping a
   large array to grow the heap from the guest side does not help.
6. **Collectors**: Wasmtime's deferred reference counting collector does not collect cycles (Java object graphs are
   full of them: memory grows until the engine is closed); the copying collector is documented as "not yet functional"
   in 51.0 and is not compiled into the published C API; the null collector never frees memory.

What would make A the better route (lighter: no JavaScript engine, about 25 MB of runtime, one compiled artifact shared
by every engine in a process):

- Wasmtime: C API (and so Python, .NET, Go bindings) settings for `collector` and `gc_heap_initial_size`; a finished
  copying (tracing) collector; cheaper root tracing for large global sets.
- The module: an option of Web Image that writes the image heap as data instead of constant expressions, or smaller
  initialization functions (`-H:ImageHeapObjectsPerFunction` reduces the functions, not the element segment).
- The SDK: the preparation step and the cache of the compiled artifact (keyed by module SHA-256, runtime version,
  settings and CPU; stored under the user's cache directory; invalidated by any of these changing).

Other WebAssembly runtimes with bindings: Wasmer (no WasmGC), WAMR (WasmGC in the interpreter, no maintained PyPI
package), WasmEdge (no maintained Python SDK). For Java, Endive/Chicory list GC and exception handling as complete and
need no native code: worth a test for a Java SDK on route A (it would use the JVM's own garbage collector).

## C in detail: a native library (evaluation)

GraalVM Native Image can compile the bridge into a shared library (`--shared`, entry points with `@CEntryPoint`):
`call(json) -> json` over the C ABI, loaded with `ctypes`/`cffi` (Python), P/Invoke (.NET), FFM/JNI (Java), N-API
(Node). Expected properties (not built here):

- no JavaScript engine and no WebAssembly: start-up of a native image plus the engine build (estimated around 1 s),
  steps at compiled-Java speed, memory of the Java heap only (estimates, not measured);
- one build per operating system and CPU (Linux x64/arm64 glibc and musl, macOS x64/arm64, Windows x64/arm64): Native
  Image does not cross-compile, so CI needs a runner per platform; libraries estimated at 80-150 MB each (the engine,
  MyBatis, H2, the DMN/FEEL engines; not measured);
- the build needs the reachability metadata the project already records, without the WebAssembly-specific
  adjustments;
- distribution as platform wheels / runtime-specific NuGet packages / classifier jars, like any native dependency.

It would be the fastest host, but it gives up the single portable artifact that is the point of the project; it fits
as an optional accelerator for one platform, not as the base of the family.
