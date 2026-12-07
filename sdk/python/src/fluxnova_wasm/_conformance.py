# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Runner of the shared conformance scenarios (sdk/spec/conformance, format in sdk/spec/conformance/README.md).

A scenario is data: BPMN files, a list of steps (API operations, recorded values) and the expected trace, recorded on
the engine running on a JVM. Every SDK runs the same files and must produce the same trace.
"""

from __future__ import annotations

import json
import math
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Tuple

from ._errors import FluxnovaError

FORMAT_VERSION = 1
SETUP_CLOCK = "2030-01-01T00:00:00Z"

# canonical operation name -> (Engine method, positional parameters, keyword parameters as (canonical, python))
_OPERATIONS: Dict[str, Tuple[str, Tuple[str, ...], Tuple[Tuple[str, str], ...]]] = {
    "configure": ("configure", (), (("history", "history"), ("enforceHistoryTimeToLive", "enforce_history_time_to_live"),
                                    ("bpmnOnly", "bpmn_only"))),
    "reset": ("reset", (), ()),
    "deploy": ("deploy", ("xml",), (("name", "name"),)),
    "validate": ("validate", ("xml",), (("name", "name"),)),
    "startProcess": ("start_process", ("key", "variables"), (("businessKey", "business_key"), ("definitionId", "definition_id"))),
    "getState": ("get_state", ("instanceId",), ()),
    "getActivities": ("get_activities", ("instanceId",), ()),
    "deleteInstance": ("delete_instance", ("instanceId", "reason"), ()),
    "getHistory": ("get_history", ("instanceId",), ()),
    "getIncidents": ("get_incidents", ("instanceId",), ()),
    "getJobs": ("get_jobs", ("instanceId",), ()),
    "getTasks": ("get_tasks", ("instanceId",), ()),
    "completeTask": ("complete_task", ("taskId", "variables"), ()),
    "getExternalTasks": ("get_external_tasks", (), (("topic", "topic"), ("instanceId", "instance_id"))),
    "fetchExternalTasks": ("fetch_external_tasks", (), (("topic", "topic"), ("instanceId", "instance_id"))),
    "completeExternalTask": ("complete_external_task", ("externalTaskId", "variables"), (("workerId", "worker_id"),)),
    "correlateMessage": ("correlate_message", ("name",), (("instanceId", "instance_id"), ("businessKey", "business_key"),
                                                          ("variables", "variables"))),
    "getClock": ("get_clock", (), ()),
    "setClock": ("set_clock", ("time",), (("executeDueJobs", "execute_due_jobs"), ("instanceId", "instance_id"))),
    "advanceClock": ("advance_clock", ("ms",), (("executeDueJobs", "execute_due_jobs"), ("instanceId", "instance_id"))),
    "executeDueJobs": ("execute_due_jobs", ("instanceId",), ()),
    "batch": ("batch", ("commands",), (("stopOnError", "stop_on_error"),)),
    "makeExecutable": ("make_executable", ("xml",), ()),
    "explore": ("explore", ("definitionId",), (("cases", "cases"), ("variables", "variables"), ("maxSteps", "max_steps"))),
}

_CODE = re.compile(r"^(ENGINE-\d+|cvc-[\w.-]+)")


class _StepFailed(Exception):
    pass


class ScenarioError(Exception):
    """The scenario file is malformed or refers to something that does not exist."""


def call_operation(engine: Any, op: str, args: Mapping[str, Any]) -> Any:
    """Calls the typed API method for a canonical operation (``request`` sends a raw request)."""
    if op == "request":
        return engine.request(args["op"], args.get("args") or {})
    try:
        method, positional, keywords = _OPERATIONS[op]
    except KeyError:
        raise ScenarioError(f"unknown operation {op!r}") from None
    known = set(positional) | {k for k, _ in keywords}
    unknown = set(args) - known
    if unknown:
        raise ScenarioError(f"operation {op!r} has no parameter(s) {sorted(unknown)}")
    pos = [args.get(p) for p in positional]
    while pos and positional[len(pos) - 1] not in args:
        pos.pop()
    kw = {py: args[canon] for canon, py in keywords if canon in args}
    return getattr(engine, method)(*pos, **kw)


def failure_view(action: Callable[[], Any], ids: Mapping[str, Any]) -> Dict[str, Any]:
    """What the scenarios compare about an action that may fail (same rules as tests/integration/scenarios.mjs)."""

    def stable(text: Any) -> str:
        out = "" if text is None else str(text)
        for name, value in ids.items():
            if value:
                out = out.replace(str(value), f"<{name}>")
        return out

    try:
        result = action()
    except FluxnovaError as e:
        out: Dict[str, Any] = {"failed": True, "type": e.type,
                               "message": stable(e.engine_message if e.engine_message is not None else e.message)}
        if e.cause:
            out["cause"] = {"type": e.cause.get("type"), "message": stable(e.cause.get("message"))}
        problems = getattr(e, "problems", None)
        if problems is not None:
            out["problems"] = [{"line": p.get("line"), "column": p.get("column"), "message": stable(p.get("message"))}
                               for p in problems]
        return out
    return {"failed": False, "result": result}


class _Context:
    def __init__(self, files: Mapping[str, str]) -> None:
        self.values: Dict[str, Any] = {}
        self.files = files

    def path(self, expr: str, local: Optional[Mapping[str, Any]] = None) -> Any:
        parts = expr.split(".")
        scope = dict(self.values)
        if local:
            scope.update(local)
        if parts[0] not in scope:
            raise ScenarioError(f"unknown name {parts[0]!r} in ${{{expr}}}")
        return _walk(scope[parts[0]], parts[1:], expr)

    def eval(self, value: Any, local: Optional[Mapping[str, Any]] = None) -> Any:
        if isinstance(value, str):
            if value.startswith("${") and value.endswith("}"):
                return self.path(value[2:-1], local)
            return value
        if isinstance(value, list):
            return [self.eval(v, local) for v in value]
        if isinstance(value, dict):
            ops = [k for k in value if k.startswith("$")]
            if ops:
                return self._operator(ops[0], value, local)
            return {k: self.eval(v, local) for k, v in value.items()}
        return value

    def _operator(self, op: str, node: Mapping[str, Any], local: Optional[Mapping[str, Any]]) -> Any:
        arg = node[op]
        if op == "$file":
            try:
                return self.files[arg]
            except KeyError:
                raise ScenarioError(f"file {arg!r} is not listed in the scenario") from None
        if op == "$replace":
            text, old, new = (self.eval(a, local) for a in arg)
            return str(text).replace(old, new)
        if op == "$repeat":
            return [self.eval(node["item"], local) for _ in range(int(arg))]
        if op in ("$map", "$filter", "$find"):
            items = self.eval(arg, local)
            if op == "$map":
                return [self.eval(node["item"], {**(local or {}), "item": it}) for it in items]
            where = self.eval(node["where"], local)
            matches = [it for it in items if all(it.get(k) == v for k, v in where.items())]
            if op == "$filter":
                return matches
            if not matches:
                raise ScenarioError(f"$find: nothing matches {where}")
            return matches[0]
        if op == "$template":
            items = self.eval(node["over"], local)
            return [arg.format(**it) for it in items]
        if op == "$countBy":
            counts: Dict[str, int] = {}
            for it in self.eval(node["over"], local):
                counts[str(it[arg])] = counts.get(str(it[arg]), 0) + 1
            return dict(sorted(counts.items()))
        if op == "$activities":
            history = self.eval(arg, local)
            return [a["activityId"] + ("(canceled)" if a.get("canceled") else "") for a in history["activities"]]
        if op == "$trail":
            history = self.eval(arg, local)
            return {"state": history.get("state"),
                    "activities": [a["activityId"] + ("(canceled)" if a.get("canceled") else "") for a in history["activities"]],
                    "variables": history.get("variables")}
        if op == "$problemCodes":
            problems = self.eval(arg, local) or []
            out = []
            for p in problems:
                m = _CODE.match(p["message"])
                out.append({"line": p.get("line"), "column": p.get("column"), "elementId": p.get("elementId"),
                            "code": m.group(0) if m else p["message"][:40]})
            return out
        if op == "$matches":
            text, pattern = (self.eval(a, local) for a in arg)
            return re.search(pattern, "" if text is None else str(text)) is not None
        if op == "$all":
            return all(bool(x) for x in self.eval(arg, local))
        if op == "$okOrError":
            return ["ok" if r.get("ok") else {"type": r["error"]["type"], "message": r["error"]["message"]}
                    for r in self.eval(arg, local)]
        if op == "$pick":
            source = self.eval(arg, local)
            return {k: source.get(k) for k in node["fields"]}
        if op == "$count":
            where = self.eval(node["where"], local)
            return sum(1 for it in self.eval(arg, local) if all(it.get(k) == v for k, v in where.items()))
        if op == "$eq":
            left, right = (self.eval(a, local) for a in arg)
            return same(left, right)
        if op == "$not":
            return not self.eval(arg, local)
        raise ScenarioError(f"unknown operator {op}")


def _walk(value: Any, parts: List[str], expr: str) -> Any:
    for i, part in enumerate(parts):
        if part == "#":
            value = len(value)
        elif part == "*":
            return [_walk(v, parts[i + 1:], expr) for v in value]
        elif isinstance(value, list):
            try:
                value = value[int(part)]
            except (ValueError, IndexError):
                raise ScenarioError(f"${{{expr}}}: no element {part}") from None
        elif isinstance(value, dict):
            value = value.get(part)
        else:
            raise ScenarioError(f"${{{expr}}}: cannot read {part!r} of {type(value).__name__}")
    return value


def same(a: Any, b: Any) -> bool:
    """JSON equality: numbers by value (1 == 1.0), booleans are not numbers, object key order does not matter."""
    if isinstance(a, bool) or isinstance(b, bool):
        return isinstance(a, bool) and isinstance(b, bool) and a == b
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return a == b or (isinstance(a, float) and isinstance(b, float) and math.isnan(a) and math.isnan(b))
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(same(x, y) for x, y in zip(a, b))
    if isinstance(a, dict) and isinstance(b, dict):
        return a.keys() == b.keys() and all(same(a[k], b[k]) for k in a)
    return a == b


@dataclass
class ScenarioResult:
    id: str
    name: str
    status: str
    passed: bool
    trace: List[List[Any]] = field(default_factory=list)
    differences: List[str] = field(default_factory=list)
    error: Optional[str] = None
    note: Optional[str] = None

    @property
    def outcome(self) -> str:
        if self.passed:
            return "pass"
        return "expected-failure" if self.status == "pending-fix" else "fail"


def load_scenarios(directory: Path) -> List[Tuple[Path, Dict[str, Any]]]:
    directory = Path(directory)
    files = sorted(p for p in (directory / "scenarios").glob("*.json"))
    if not files:
        raise ScenarioError(f"no scenarios in {directory / 'scenarios'}")
    out = []
    for p in files:
        data = json.loads(p.read_text(encoding="utf-8"))
        if data.get("format") != FORMAT_VERSION:
            raise ScenarioError(f"{p.name}: format {data.get('format')!r} is not {FORMAT_VERSION}")
        out.append((p, data))
    return out


def _version_tuple(v: Optional[str]) -> Tuple[int, ...]:
    out = []
    for part in (v or "").split("."):
        digits = "".join(ch for ch in part if ch.isdigit())
        if not digits:
            break
        out.append(int(digits))
    return tuple(out)


def run_scenario(engine: Any, directory: Path, scenario: Mapping[str, Any],
                 module_version: Optional[str] = None) -> ScenarioResult:
    files = {name: (Path(directory) / "bpmn" / name).read_text(encoding="utf-8") for name in scenario.get("files", [])}
    ctx = _Context(files)
    trace: List[List[Any]] = []
    status = scenario.get("status", "stable")
    since = scenario.get("since")
    if since and module_version and _version_tuple(module_version) < _version_tuple(since):
        status = "pending-fix"
    result = ScenarioResult(id=scenario["id"], name=scenario["name"], status=status, passed=False,
                            note=scenario.get("note"))
    try:
        engine.reset()
        engine.set_clock(SETUP_CLOCK)
        for step in scenario["steps"]:
            if "do" in step:
                value = call_operation(engine, step["do"], ctx.eval(step.get("args", {})))
                if "as" in step:
                    ctx.values[step["as"]] = value
            elif "try" in step:
                args = ctx.eval(step.get("args", {}))
                ids = ctx.eval(step.get("ids", {}))
                value = failure_view(lambda: call_operation(engine, step["try"], args), ids)
                if "as" in step:
                    ctx.values[step["as"]] = value
            elif "catch" in step:
                args = ctx.eval(step.get("args", {}))
                try:
                    call_operation(engine, step["catch"], args)
                except FluxnovaError as e:
                    ctx.values[step["as"]] = e.to_dict()
                else:
                    raise _StepFailed(f"{step['catch']} was expected to fail and did not")
            elif "record" in step:
                trace.append([step["record"], json.loads(json.dumps(ctx.eval(step["value"])))])
            elif "let" in step:
                ctx.values[step["let"]] = ctx.eval(step["value"])
            else:
                raise ScenarioError(f"unknown step {step}")
    except ScenarioError:
        raise
    except Exception as e:  # noqa: BLE001 - reported per scenario
        result.error = f"{type(e).__name__}: {e}"
    result.trace = trace
    expected = scenario.get("expected")
    if expected is None:
        result.differences.append("the scenario has no expected trace")
    elif result.error is None:
        result.differences = trace_differences(expected, trace)
    result.passed = result.error is None and not result.differences
    return result


def trace_differences(expected: List[List[Any]], actual: List[List[Any]]) -> List[str]:
    diffs = []
    for i in range(max(len(expected), len(actual))):
        if i >= len(expected):
            diffs.append(f"unexpected record {actual[i][0]!r}: {json.dumps(actual[i][1])}")
        elif i >= len(actual):
            diffs.append(f"missing record {expected[i][0]!r}: expected {json.dumps(expected[i][1])}")
        elif expected[i][0] != actual[i][0] or not same(expected[i][1], actual[i][1]):
            diffs.append(f"record {expected[i][0]!r}: expected {json.dumps(expected[i][1])}, got "
                         f"{actual[i][0]!r} {json.dumps(actual[i][1])}")
    return diffs


def run_all(engine: Any, directory: Path, only: Optional[List[str]] = None,
            module_version: Optional[str] = None) -> List[ScenarioResult]:
    """Runs every scenario of a conformance directory (or the ids in ``only``) on one engine."""
    if module_version is None:
        module_version = getattr(getattr(engine, "module", None), "version", None)
    results = []
    for _, scenario in load_scenarios(Path(directory)):
        if only and scenario["id"] not in only:
            continue
        results.append(run_scenario(engine, Path(directory), scenario, module_version))
    return results
