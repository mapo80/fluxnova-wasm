# The `fluxnova` command line

Every SDK ships the same command, `fluxnova`, with the same commands, options, output and exit codes, so that a model
can be checked and a scenario replayed the same way from any language. The Python SDK installs it as the `fluxnova`
script and as `python -m fluxnova_wasm`.

```text
fluxnova version
fluxnova validate <file.bpmn>...
fluxnova run <file.bpmn> [--key K] [--var NAME=VALUE]... [--business-key BK] [--step STEP]... [--scenario FILE] [--clock TIME]
fluxnova explore <file.bpmn> [--key K] [--cases N] [--max-steps N] [--var NAME=VALUE]...
fluxnova conformance [DIRECTORY] [--only ID]... [--trace]
fluxnova bench [--actions N] [--explore CASES]
fluxnova repl [--clock TIME]
```

Options available on every command: `--json` (machine-readable output on standard output, nothing else is printed
there) and `--module-dir DIR` (another build of the module; default: the module bundled with the SDK, or
`FLUXNOVA_WASM_MODULE_DIR`). Commands that start an engine also accept `--history none|activity|audit|full` and
`--no-ttl` (accept processes without `historyTimeToLive`).

## Exit codes

| Code | Meaning |
|---:|---|
| 0 | success |
| 1 | the command ran and found a failure: invalid model, failed step, failing conformance scenario |
| 2 | usage error: unknown option, unreadable file, malformed step, no such task in a step |
| 3 | the engine could not run: module missing or damaged (`ModuleError`), host failure (`HostError`) |
| 130 | interrupted |

Errors are printed on standard error as `fluxnova <command>: <ErrorType>: <message>`; with `--json`, as
`{"error": {"type", "message"}}` on standard output.

## Values and durations

- `NAME=VALUE`: the value is read as JSON when it is valid JSON (`1500`, `0.25`, `true`, `null`, `"1500"`), otherwise it
  is text (`customer=ACME`). Objects and arrays are refused (variables are flat).
- Durations: milliseconds (`3600000`), `90s`, `15m`, `2h`, `3d`, or ISO-8601 (`PT1H30M`, `P2D`).
- Times: ISO-8601 (`2030-01-01T08:00:00Z`). The commands that drive instances set the engine clock to
  `2030-01-01T00:00:00Z` first, unless `--clock` says otherwise, so runs are reproducible.

## `version`

Prints the SDK version, the API contract version, the module version, the module's SHA-256 and whether it was
verified against `SHA256SUMS`, the host (for example `v8 14.4` through `mini-racer 0.14.1`) and the platform. JSON:

```json
{"sdk": "0.1.0", "api": "1.0", "python": "3.11.14", "platform": "Darwin arm64",
 "module": {"version": "0.1.1", "sha256": "...", "loaderSha256": "...", "path": "...", "bundled": true, "verified": true, "sizeBytes": 43615894},
 "host": {"name": "v8", "package": "mini-racer 0.14.1", "v8": "14.4.258.23"}}
```

Exit 3 if the module cannot be found or verified.

## `validate`

Validates each file with the engine (deploys it and removes it). Prints `FILE: valid (keys)` or `FILE: N problem(s)`
followed by one line per problem in the compiler format `FILE:LINE:COLUMN: [elementId] message`. Exit 1 if any file is
invalid. JSON: the `ValidationResult` with a `file` member (an array when several files are given).

## `run`

Deploys the file, starts one instance and executes the steps in order, printing the state after each one (active
activities, open tasks with their ids, external tasks, message subscriptions, timers, gateways where a token waits for
the other branches, open incidents). Clock steps print the jobs executed and, when there are any, the failed job
executions (a failing job does not stop the run: the engine lowers its retries and opens an incident when none are
left). `advance` runs every job at its own due time, so a jump fires a timer cycle once per repetition it passes; a job
that runs 100 times in one step stops the run with `RunawayJobException` (exit 1). At the end it prints the path (activities in order, `(canceled)` for cancelled ones), the history state, the
variables and the open incidents.

Steps (the current instance is the one started):

| Step | Effect |
|---|---|
| `complete <task key or id> [NAME=VALUE ...]` | completes the open user task |
| `external <topic, activity id or external task id> [NAME=VALUE ...]` | locks and completes the external task |
| `message <name> [NAME=VALUE ...]` | correlates the message to the current instance |
| `advance <duration>` | moves the clock and runs the jobs that became due |
| `clock <time>` | sets the clock and runs due jobs |
| `jobs` | runs the jobs that are due |
| `delete [reason]` | deletes the instance |

`--scenario FILE` reads `{"process": "order", "variables": {...}, "businessKey": "...", "clock": "...", "steps": ["complete enterOrder amount=1500", ...]}`;
`--var` and `--step` are added after it. When the file has more than one process, `--key` (or `process`) is required.
A step the engine refuses stops the run (exit 1, the error printed with its type and cause); a step that names a task
that is not open is a usage error (exit 2). JSON: `{"file", "steps": [{"step", "state"} | {"step", "error"}], "history", "incidents"}`.

```text
$ fluxnova run order.bpmn --var customer=ACME --step "complete enterOrder amount=1500" --step "complete approve approved=true" \
    --step "external register" --step "message confirmation" --step "advance P2D"
start order
  instance 5: waiting in enterOrder
    task       enterOrder             id=10  Enter order
complete enterOrder
  instance 5: waiting in approve
...
advance P2D -> 2030-01-03T00:00:00Z, 1 job(s)
  instance 5: ended

path: start -> enterOrder -> amountCheck -> approve -> register -> waitConfirmation -> coolingOff -> end
state: COMPLETED  variables: {"amount": 1500, "approved": true, "customer": "ACME", "reference": "R-1"}
```

## `explore`

Deploys the file and runs the `explore` simulation helper on each process (or `--key`): `--cases` cases (default 20),
at most `--max-steps` steps each (default 400), with the `--var` variables at the start. Prints how many flow nodes were
reached out of how many, how the cases stopped (`ended`, `engine error`, `nothing to do`, `loop`, `step limit`,
`start failed`) and the engine errors met, each with its first message. When the module reports `reachedFlowNodeIds` (proposed in API.md), it also
lists the end events reached and the flow nodes never reached; until then it prints the number of flow nodes never
reached. JSON: the `ExploreResult` of each process (including `errorMessages`) with a `process` member.

## `conformance`

Runs the conformance scenarios of a directory (default: the copy bundled with the SDK) on one engine and prints one line
per scenario: `pass`, `fail` (with the first differences against the expected trace) or `expected-failure` (the module
is older than the scenario's `since`). Exit 1 if any scenario fails. `--only ID` (repeatable) selects scenarios;
`--trace` adds the traces to the JSON output. JSON: `{"directory", "elapsedSeconds", "counts", "results": [{"id",
"outcome", "error", "differences", "trace"}]}`.

## `bench`

Runs the workload of the project's benchmark (`bench/node.mjs`), so the numbers compare across SDKs, hosts and the JVM:
engine start; first deploy and the medians of 10 warm deploys, starts and user-task completions of `order.bpmn`
(the completion goes through an exclusive gateway); then `--actions` actions (default 1000; the project reports 5000) as
cases of `parallel.bpmn` (start, two parallel tasks, the task after the join: 4 actions per case); `reset()`; and, with
`--explore CASES`, the `explore` helper on `order.bpmn`. Memory is the process resident set size. JSON:
`{"readyMs", "firstDeployMs", "deployMs", "startMs", "stepMs", "actions", "actionsMs", "resetMs", "rssBeforeMiB",
"rssReadyMiB", "rssAfterActionsMiB", "rssAfterResetMiB", "explore": {"cases", "actions", "ms"}}`.

## `repl`

An interactive session on one engine (clock set to `2030-01-01T00:00:00Z` unless `--clock`). Commands:

| Command | Effect |
|---|---|
| `deploy <file>` / `validate <file>` | deploy or validate a document |
| `start <key> [NAME=VALUE ...]` | start an instance; it becomes the current instance |
| `complete`, `external`, `message`, `advance`, `jobs` | the `run` steps, on the current instance |
| `jobs list` | the jobs of the current instance: type, activity, retries left, due date, last error |
| `incidents [all]` | the open incidents of the current instance (or of every instance) |
| `clock [time]` | show or set the clock |
| `state [id]`, `use <id>`, `tasks [all]`, `history [id]` | inspect instances |
| `reset` | drop everything |
| `raw <json>` | send a request as it is and print the envelope |
| `help`, `quit` | |

Errors are printed (`error: <type>: <message>`) and the session goes on.
