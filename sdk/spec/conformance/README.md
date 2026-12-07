# Conformance scenarios

Language-independent test scenarios for every fluxnova-wasm SDK. A scenario is **data**: the BPMN files it uses, a list
of steps (API operations and recorded values) and the **expected trace**, recorded on the Fluxnova engine running on a
JVM. Each SDK has a small runner that executes the steps through its own API and compares the trace it gets with the
expected one; all SDKs must produce the same traces.

```text
conformance/
  manifest.json        format version, what the traces were recorded with, the common setup, the scenario list
  bpmn/                the BPMN documents
  scenarios/NN-*.json  one scenario per file
```

There are 27 scenarios. Scenarios 01-16 and 22-24 are the integration scenarios of the project
(`tests/integration/scenarios.mjs`) written as data, with the same records. Scenarios 17-21 and 25-27 are added for the
SDK contract: the clock and the job executor, variable types, batch envelopes, history levels, the simulation helpers,
task documentation with variables set twice by listeners at the end of an embedded subprocess, a daily cycle timer
firing three times, and a bounded `R3/PT1H` cycle stepped hour by hour and jumped five hours at once.

| Scenarios | Covers |
|---|---|
| 01-07 | gateways (exclusive, parallel, inclusive, event-based), boundary timers, error end events, call activities, messages, external tasks, history |
| 08, 14 | parser errors, validation, documents that are not XML, not executable, not BPMN, truncated |
| 09, 18, 25 | variables: same value, another value, another type, large numbers, Unicode, listeners rewriting variables |
| 10, 19 | batch |
| 11-13, 15, 23 | errors: unknown ids, message correlation, conditions, malformed requests, errors the engine raises itself |
| 16 | task documentation, listeners in a subprocess and a called process |
| 17, 22, 26, 27 | clock and jobs, ISO 8601 cycle timers (bounded and unbounded, stepped and jumped) |
| 20 | history levels |
| 21 | simulation helpers |
| 24 | failed jobs, retries and incidents; a token waiting at a parallel join |

## Running them

- Python: `fluxnova conformance [DIRECTORY]` (or `pytest` in `sdk/python`).
- Any SDK: the `conformance` command of its `fluxnova` CLI (see [../CLI.md](../CLI.md)).

## Scenario format (version 1)

```json
{
 "format": 1,
 "id": "03-parallel-gateway",
 "name": "parallel gateway fork and join",
 "source": "tests/integration/scenarios.mjs",
 "status": "stable",
 "since": "0.1.1",
 "note": "why it needs that module version",
 "files": ["parallel.bpmn"],
 "steps": [
  {"do": "deploy", "args": {"xml": {"$file": "parallel.bpmn"}}},
  {"do": "startProcess", "args": {"key": "parallel"}, "as": "s"},
  {"record": "forked", "value": "${s.activeActivityIds}"}
 ],
 "expected": [["forked", ["checkCredit", "checkStock"]]]
}
```

Before the steps, the runner calls `reset()` and `setClock("2030-01-01T00:00:00Z")` on the engine (the `setup` of the
manifest). One engine can run all scenarios one after another.

### Steps

| Step | Meaning |
|---|---|
| `{"do": OP, "args": {...}, "as": NAME}` | Call the API operation `OP` (canonical name, see [../API.md](../API.md)) with the canonical parameters in `args`; store the result as `NAME`. An exception fails the scenario. |
| `{"try": OP, "args": {...}, "ids": {...}, "as": NAME}` | Call `OP` and store its **failure view** (below), whether it fails or not. |
| `{"catch": OP, "args": {...}, "as": NAME}` | Call `OP`, which must fail; store the protocol error object (`type`, `message`, `cause`, `causes`, `problems`, `warnings`). |
| `{"let": NAME, "value": EXPR}` | Store a value. |
| `{"record": LABEL, "value": EXPR}` | Append `[LABEL, value]` to the trace. |

`OP` is one of `configure`, `reset`, `deploy`, `validate`, `startProcess`, `getState`, `getActivities`, `getTasks`,
`completeTask`, `getExternalTasks`, `fetchExternalTasks`, `completeExternalTask`, `correlateMessage`, `getClock`,
`setClock`, `advanceClock`, `executeDueJobs`, `getHistory`, `getJobs`, `getIncidents`, `deleteInstance`, `batch`,
`makeExecutable`, `explore`, and
`request` (`args`: `{"op", "args"}`, a raw request; used for requests the typed API cannot express, such as a number
given as text). Runners must call the typed API method, not the raw protocol, for every other operation, and must not
validate arguments themselves (the engine reports the error).

**Failure view** (`try`): `{"failed": false, "result": RESULT}` when the call succeeds; otherwise
`{"failed": true, "type": TYPE, "message": MESSAGE, "cause": {"type", "message"}, "problems": [{"line", "column", "message"}]}`
where `MESSAGE` is the engine's message without the cause (`engineMessage`), `cause` is present only when the error has
one and `problems` only for `ParseError`. In every message, each value of `ids` (evaluated) is replaced by `<name>`, so
the stable part of messages that contain generated ids is compared.

### Expressions

Values in `args`, `value` and `ids` are evaluated:

| Form | Value |
|---|---|
| JSON literal | itself (objects and arrays are evaluated member by member) |
| `"${path}"` (the whole string) | the stored value at `path`: `name`, then `.field`, `.N` (array index), `.*` (map the rest of the path over an array), `.#` (array length) |
| `{"$file": "name.bpmn"}` | the text of a file of the scenario |
| `{"$replace": [EXPR, "old", "new"]}` | text replacement (every occurrence) |
| `{"$repeat": N, "item": EXPR}` | an array of N evaluations of `item` |
| `{"$map": EXPR, "item": EXPR}` | evaluates `item` for each element, available as `${item...}` |
| `{"$find": EXPR, "where": {...}}` | the first element whose fields equal `where` (fails if none) |
| `{"$filter": EXPR, "where": {...}}` | every such element |
| `{"$template": "{key}:{version}", "over": EXPR}` | one string per element, `{field}` replaced by the field |
| `{"$countBy": "field", "over": EXPR}` | `{value: count}`, keys sorted |
| `{"$count": EXPR, "where": {...}}` | how many elements have fields equal to `where` (0 when none) |
| `{"$eq": [EXPR, EXPR]}` | whether the two values are equal (by the trace comparison rules below) |
| `{"$pick": EXPR, "fields": [...]}` | an object with only those fields (missing ones are null) |
| `{"$activities": EXPR}` | from a `History`: `activityId` of each activity, with `(canceled)` appended to cancelled ones |
| `{"$trail": EXPR}` | from a `History`: `{"state", "activities": <as $activities>, "variables"}` |
| `{"$problemCodes": EXPR}` | from parser problems: `{"line", "column", "elementId", "code"}` where `code` is the message's leading `ENGINE-nnnnn` or `cvc-...` code, else its first 40 characters |
| `{"$matches": [EXPR, "regex"]}` | whether the text contains a match |
| `{"$all": EXPR}` | whether every element is true |
| `{"$okOrError": EXPR}` | for envelopes: `"ok"` or `{"type", "message"}` of the error |
| `{"$not": EXPR}` | boolean negation |

### Comparing traces

Traces are compared record by record, as JSON values: numbers by value (`4` equals `4.0`), booleans are not numbers,
object member order does not matter, array order does. A difference in a label or a value, a missing record and an extra
record are failures.

### Status and module versions

`status` is `stable`. `since` names the first module version whose behaviour the expected trace describes; a runner
that knows the module version reports a scenario that fails with an older module as `expected-failure` (with the
`note`), not as a failure. Every scenario that depends on a behaviour or a result field introduced in module 0.1.1
(variable updates, the engine's own error types, documents that are not XML, `failedJobs`, `waitingAtJoin`,
`incidentIds`, `getJobs`, `getIncidents`, task descriptions, cycle timers) declares `"since": "0.1.1"`.

## Recording the expected traces

`sdk/python/tools/record_expected.py` runs the scenarios on the JVM (the same bridge, `Cli stdio`) through the Python
runner and writes `expected` (or `--check` compares). It needs Java 21 and the host classes of a build:

```sh
cd sdk/python
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=src python tools/record_expected.py --classpath "../../build/fluxnova-wasm-host.jar:../../build/lib/*" ../spec/conformance --check
```

When a scenario changes, re-record it on the JVM and check that the WebAssembly engine (any SDK) produces the same
trace. The integration scenarios of the project and scenarios 01-16 must stay equivalent.
