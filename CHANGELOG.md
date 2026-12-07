# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses [Semantic Versioning](https://semver.org/).

## [0.1.1] - 2026-12-07

### Fixed

- Paths that the recorded reflection metadata did not cover failed in WebAssembly only, with another error than on the
  JVM. Examples: updating a variable that already exists (`ProcessEnginePersistenceException`: MyBatis could not read
  `revisionNext`); every exception the engine creates from its class (`EnsureUtil`), which came out as
  `ENGINE-09008 Exception while instantiating class '…'` instead of the engine's own exception: an unknown process key
  (`NullValueException`), a condition that is not a boolean (`ProcessEngineException`), a call activity to a process
  that is not deployed, a script language without a script engine; expressions calling methods on values
  (`${name.toUpperCase()}`, `${amount.intValue()}`, `${dateTime().plusDays(1)}`) or on the engine services, or storing
  a `dateTime()` result. The metadata now also registers the engine's **reflection families**, derived from the
  engine's own code (`ReflectionFamilies`, `Cli reflection-metadata`, `native/engine-reflection-families.json`): every
  exception with its constructors, loggers, session managers, classes a model can name, the MyBatis mapped types and
  query parameters with all members, what expressions can call (expression functions, value types, variable scopes and
  every type their methods return, with implementations), the classes the Java serializer of object variables writes,
  `ServiceLoader` providers, and the resources and bundles read by name (engine schemas, scripts and messages,
  joda-time zone data and messages, the Scala runtime properties). See
  [docs/build.md](docs/build.md#problems-solved).
- ISO 8601 cycle timers (`R3/PT1H`, `R/P1D`) failed at their first firing: joda-time could not read its time zone
  data (`Resource not found: "org/joda/time/tz/data/ZoneInfoMap"`), the job failed and the clock call rejected, so the
  instance never moved on. Single timers (durations, dates) were not affected. Fixed by the resource family above.
- `deploy` of a document that is not well-formed XML rejected with a `ProcessEngineException` instead of a `ParseError`,
  and `validate` rejected instead of answering `valid: false`. Both now report the XML parser's problem with its line
  and column.
- A cycle timer with a bounded count (`R3/PT1H`) ran away when the clock stood exactly on its last repetition
  (stepping the clock by one hour): the job fired, scheduled itself again for the same instant and fired again,
  thousands of times, in one call. The engine computes the next repetition as the first one not before the clock; on
  the last repetition that is the current instant, which with a real clock has already passed. A repetition that a timer
  schedules at or before the time of the firing that created it is now removed, so `R3/PT1H` fires exactly three times.
- Moving the clock forward ran every due job at the new time, so a timer cycle fired once for all the repetitions it had
  passed (jumping five hours fired `R3/PT1H` once). `advanceClock()` and `setClock()` now run each due job with the
  clock on its due date, as if the time had passed with a job executor running, and end on the new time.
- `explore()` failed on every case of the order example: it found the branches of a gateway through
  `FlowNode.getOutgoing()`, which reads the optional `<outgoing>` child elements that most models leave out, so it never
  set the variable a condition reads; it also understood only `==` and `!=`, never took default branches and set no
  variables for a gateway right after the start event. It now follows `sourceRef`, handles `<, <=, >, >=` (and the
  keyword forms) and boolean conditions, alternates conditional and default branches, and reports `errorMessages`.
- A failing job made `executeDueJobs()`, `advanceClock()` and `setClock()` reject, and the other due jobs did not run.
  A failure is now handled as by the job executor: the engine lowers the job's retries (and opens an incident when
  none are left), the other due jobs run, and the result counts the failed executions (`failedJobs`).

### Added

- A guard against models that keep creating jobs due now (a loop through an asynchronous step): a job that runs 100
  times in one call stops the call with a `RunawayJobException` that names the activity, instead of running forever.
- `getIncidents({instanceId})` and `getJobs({instanceId})` (id, type, activity, retries left, last exception message,
  due date); instance states report `waitingAtJoin` (gateways where a token waits for the other branches, which are not
  active activities) and `incidentIds`.
- Errors carry their chain of causes: `FluxnovaError.cause` (the deepest exception, `{type, message}`),
  `FluxnovaError.causes`, `FluxnovaError.engineMessage`; `message` now ends with the deepest cause.
- Tasks carry their documentation: `description` in `getTasks()` and in instance states.
- Guards against missing reflection metadata: `Cli reflection-check`, run by `scripts/build.sh` before compiling and by
  the unit tests, fails when the metadata misses a member of a family; `tests/integration/reflection.test.mjs` performs
  the engine's reflective operation on every member of every family (create the exception, check that constructors and
  methods can be invoked, list fields, serialize, open resources and bundles) in WebAssembly and on the JVM and requires
  identical results.
- Conformance scenarios with JVM parity (same outcome, error type and error message), 21 in all: variables written
  again with the same value, another value and another type, large integers and decimals; unknown process key,
  definition id, task id and external task id; completing a task or an external task twice; deleting an unknown
  instance; messages nobody, several instances or an unknown business key wait for; conditions on text, booleans,
  null, numeric text and missing variables; documents that are not XML, not executable, not BPMN or truncated; invalid
  clock values, unknown operations, malformed requests and batches; tasks with documentation; variables written and
  rewritten by execution listeners (expressions and JUEL scripts) at the end of an embedded subprocess and of a called
  process; ISO 8601 cycle timers on non-interrupting boundary events, stepping by one hour and jumping several hours; a model
  that loops through an asynchronous step; `explore()` on the example models; a failing asynchronous step with its retries and
  incident; a token waiting at a parallel join; exceptions the engine creates itself.
- The Fluxnova suite comparison also compares the types of the exceptions that leave engine commands in each test.

### Changed

- The module grows from 35.3 MB to 45.1 MB (brotli 8.4 MB to 10.3 MB) because of the reflection families; engine
  start-up changes by 0 to about 0.2 s (measurements in [docs/performance.md](docs/performance.md)). The size limits
  in `bench/budgets.json` were raised accordingly.

## [0.1.0] - 2026-12-07

### Added

- The Fluxnova 3.1.1 process engine compiled to WebAssembly (WasmGC) with GraalVM Web Image, built from the open-source
  GraalVM sources (tag `vm-25.6.5.1`), with an in-memory H2 database.
- JavaScript API with TypeScript types: `createEngine` (current thread) and `createWorkerEngine` (Web Worker / Node
  worker thread); deploy with structured parser errors, validate, start, tasks, external tasks, messages, engine clock
  with due-job execution, history, deletion, reset, batch, and simulation helpers (`makeExecutable`, `explore`).
- Reproducible build (`scripts/build.sh`) with every input pinned by version and SHA-256.
- Unit tests (Java host, JavaScript API), integration scenarios on Node, Chromium, WebKit and Firefox with JVM parity,
  the Fluxnova engine test suite (BPMN packages) running inside WebAssembly, benchmarks with CI budgets.
- GitHub Actions: CI on push and pull request, release on `v*` tags with the built package.
