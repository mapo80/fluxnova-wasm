# Testing

| Layer | What | Command | Runs where |
|---|---|---|---|
| Unit, Java | JSON reader/writer, bridge envelopes, error mapping, validation, batch, the self test | `scripts/test-unit.sh` | JVM (JUnit 5) |
| Unit, JavaScript | API request shapes, envelope unwrapping, `ParseError`/`FluxnovaError` mapping | `scripts/test-unit.sh` | Node (`node:test`) |
| Integration | 21 scenarios through the public API: exclusive, parallel, inclusive and event-based gateways; user and external tasks; messages; timers with the engine clock; interrupting and non-interrupting timer boundary events; error end event caught on a subprocess; call activity with variable mapping; expression service task; parser errors; validation; batch; variables created and written again with the same value, another value and another type, large integers and decimals; tasks with documentation; variables written and rewritten by execution listeners (expressions and JUEL scripts) at the end of an embedded subprocess and of a called process; ISO 8601 cycle timers (`R3/PT1H`, `R/P1D`) on non-interrupting boundary events, stepping the clock by one hour and jumping several hours; a model that loops through an asynchronous step (stopped with an error); the simulation helper `explore` on the example models; failed jobs with their retries and incidents; tokens waiting at a parallel join; and error paths: unknown process key, definition, task, external task and instance; completing twice; messages nobody or several instances wait for; conditions on values they cannot compare and on missing variables; documents that are not XML, not executable, not BPMN or truncated; invalid clock values, unknown operations, malformed requests and batches; exceptions the engine creates itself (a condition that is not a boolean, a call activity to a process that is not deployed, a script language without a script engine, empty scripts) | `node --test tests/integration/wasm.test.mjs` | WebAssembly in Node: same thread and worker thread |
| Parity | the same 21 scenarios on the JVM (same host code, `Cli stdio`) and in WebAssembly: traces must be identical, error type and message included | `node --test tests/integration/parity.test.mjs` | JVM + Node |
| Reflection families | every member of every reflection family (computed on the JVM by `Cli reflection-inventory`): the engine's reflective operation on it in WebAssembly and on the JVM, identical results; Java serialization round trips of object variable values | `node --test tests/integration/reflection.test.mjs` | JVM + Node |
| Metadata check | the committed metadata contains every member of every family, with the flags it needs | `Cli reflection-check` in `scripts/build.sh` and in the unit tests | JVM |
| Browser | the 21 scenarios in the page and in a Web Worker, compared with the JVM traces | `node tests/browser/run.mjs --jvm-trace build/jvm-trace.json` | Chromium, WebKit, Firefox (headless Playwright) |
| Fluxnova suite | the engine's own test suite (BPMN packages) inside WebAssembly, compared with the JVM | `scripts/build-suite.sh` | JVM + Node |
| Benchmarks and budgets | start-up, deploy, step, many actions, memory, size | `bench/` | Node, Chromium, WebKit |
| Hygiene | credentials, personal paths, files over 1 MB | `scripts/check-repo.sh` | anywhere |

The parity and reflection tests start a JVM for the reference side. Run them with `JAVA_HOME` set to the JDK the
module was built with (the one `scripts/build.sh` uses; it is in the toolchain cache) and with `FLUXNOVA_WASM_BUILD`
pointing at the build output that holds `fluxnova-wasm-host.jar`. With another JDK the reflection test reports the
members that differ between the two JDKs (for example a `java.lang.CharSequence` method that an older JDK does not
have): that is a difference of the reference JVM, not of the module.

## The Fluxnova test suite inside WebAssembly

The published artifact `org.finos.fluxnova.bpm:fluxnova-engine:3.1.1:tests` contains the compiled test classes of the
engine and their BPMN resources. `scripts/build-suite.sh`:

1. runs every test class of the package `org.finos.fluxnova.bpm.engine.test.bpmn` (153 classes, listed in
   `suite/src/main/resources/suite-classes.txt`) on the JVM with `suite/SuiteRunner`;
2. records the reflection metadata of that run with the tracing agent;
3. compiles the runner, the test classes, the engine and the test libraries into one WebAssembly image;
4. runs the same classes inside WebAssembly (Node) and writes [suite-results.md](suite-results.md).

`SuiteRunner` replaces only the JUnit Platform launcher (class-path scanning and service loading do not fit a
closed-world image). It honors `@Test`, `@BeforeEach`, `@AfterEach`, `@RegisterExtension` callbacks, `@Disabled` and
assumptions, and provides the parts of JUnit's `ExtensionContext` the Fluxnova extensions use (test class, method,
instance, store). The shared engine is configured exactly like the suite's `camunda.cfg.xml` (built in code, because
reading that file needs Spring).

The same class path is used on both sides: the engine's run-time dependencies plus the test libraries
(JUnit Jupiter API, AssertJ, Hamcrest, commons-lang3, commons-io, Logback, `fluxnova-commons-testing`). Optional
integrations are not included (script engines, Spring, JavaMail): the tests that need them fail on **both** sides.

### Results (Fluxnova 3.1.1, 1737 tests)

| | JVM (HotSpot 25) | WebAssembly (Node 22) |
|---|---:|---:|
| passed | 1569 | 1567 |
| failed | 137 | 139 |
| skipped (`@Disabled`, assumptions) | 20 | 20 |
| error (class cannot be loaded: Spring, JavaMail) | 11 | 11 |
| run time | 83 s | 27 s |

**1735 of 1737 tests have the same outcome.** The two differences:

| Test | Why it differs |
|---|---|
| `EndEventTest.testConcurrentEndOfSameProcess` | starts two threads that race to end the same instance; WebAssembly has one thread |
| `ShellTaskTest.testOsDetection` | detects the operating system to run a shell command; there are no processes in WebAssembly |

**With the stricter measure, 1732 of 1737 tests have the same outcome and see the same exception types.** A command
interceptor at the top of the shared engine's chain records the type of every exception that leaves an engine command
during a test (what a test that expects an exception receives from the engine), and tests with the same outcome are
compared on that sequence too. No test that passes on both sides differs. The three that differ fail on both sides,
for an environment reason: they load an external script file through its path; on the JVM the file is inside a jar and
the test stops there (`Cannot read path of '/…/sum.js'`), in WebAssembly the test reads it and then stops because
there is no JavaScript engine (`NullValueException: Can't find scripting engine`):

| Test | JVM | WebAssembly |
|---|---|---|
| `ScriptTaskNashornTest.shouldLoadExternalScript` | fails before calling the engine | fails, `NullValueException` (no script engine) |
| `ScriptTaskTest.shouldFailOnLoadExternalScriptJavascriptIfNotEnabled` | fails before calling the engine | fails, `NullValueException` (no script engine) |
| `ScriptTaskTest.shouldLoadExternalScriptJavascript` | fails before calling the engine | fails, `NullValueException` (no script engine) |

The suite image carries the same reflection metadata as the module (recorded, additions and reflection families),
plus what the suite's own classes need.

Failures that are the same on both sides (environment of the runner, not WebAssembly):

| Cause | Tests |
|---|---:|
| script engines (Groovy, Python, JavaScript, Ruby) not on the class path | 115 |
| Spring not on the class path | 27 (+ 9 classes that cannot load) |
| JavaMail not on the class path | 3 (+ 2 classes) |
| `hamcrest-junit` not on the class path | 1 |
| other | 1 |

#### The job executor in the suite

WebAssembly has one thread. 54 tests of the suite start the engine's job executor and wait for its threads
(`ProcessEngineTestRule.waitForJobExecutorToProcessAllJobs`). In the WebAssembly image that helper is substituted
(`suite/src/substitutions`) by a loop that executes the due jobs on the calling thread with the engine's own
`ManagementService.executeJob` (same failure and retry handling), which is also what `executeDueJobs()` does in the
API. Without that substitution the 54 tests fail with "the job executor needs threads" and the totals are 1514 passed,
1682 same outcomes. The engine itself is never substituted.

The run time difference (27 s vs 83 s) comes from ahead-of-time compilation: every test starts from cold code on the
JVM, while the WebAssembly image is already compiled.

CI checks the results against `suite/baseline.json` (minimum passed, maximum and allowed differences of outcome and of
exception types) with `scripts/suite_check.py`.

## Parity

Every integration scenario records a trace (active activities after each step, history, variables, error types and
messages with their deepest cause, parser problem positions). Error messages are compared as they are, except the ids
a scenario knows (a task id, an instance id), which are replaced by their names (`<taskId>`). The parity test fails if a single value differs between the JVM and WebAssembly, in Node,
Chromium, WebKit or Firefox. Ids are compared too: the engine's id generator produces the same ids on both.
