# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""The ``fluxnova`` command line (behaviour specified in sdk/spec/CLI.md, the same for every SDK).

    fluxnova version
    fluxnova validate order.bpmn
    fluxnova run order.bpmn --var customer=ACME --step "complete enterOrder amount=1500" --step "advance P2D"
    fluxnova explore order.bpmn --cases 50
    fluxnova conformance
    fluxnova bench
    fluxnova repl
"""

from __future__ import annotations

import argparse
import cmd
import json
import os
import platform
import re
import shlex
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

from ._engine import Engine, create_engine
from ._errors import FluxnovaError, ParseError
from ._version import API_VERSION, __version__

EXIT_OK, EXIT_FAILED, EXIT_USAGE, EXIT_ERROR = 0, 1, 2, 3
BPMN_NS = "http://www.omg.org/spec/BPMN/20100524/MODEL"


# ------------------------------------------------------------------------------------------------------------- helpers

class UsageError(Exception):
    pass


def parse_value(text: str) -> Any:
    """``1500`` -> 1500, ``true`` -> True, ``null`` -> None, ``"x"`` -> "x"; anything else is a string."""
    try:
        return json.loads(text)
    except ValueError:
        return text


def parse_assignments(items: Sequence[str]) -> Dict[str, Any]:
    out: Dict[str, Any] = {}
    for item in items:
        if "=" not in item:
            raise UsageError(f"expected name=value, got {item!r}")
        name, value = item.split("=", 1)
        if not name:
            raise UsageError(f"missing variable name in {item!r}")
        value = parse_value(value)
        if isinstance(value, (dict, list)):
            raise UsageError(f"variable {name!r}: only strings, numbers, booleans and null are supported")
        out[name] = value
    return out


_DURATION = re.compile(r"^P(?:(\d+(?:\.\d+)?)D)?(?:T(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?)?$",
                       re.IGNORECASE)


def parse_duration_ms(text: str) -> int:
    """Milliseconds from ``3600000``, ``90s``, ``15m``, ``2h``, ``3d`` or an ISO-8601 duration (``PT1H``, ``P2DT3H``)."""
    t = text.strip()
    if re.fullmatch(r"\d+", t):
        return int(t)
    m = re.fullmatch(r"(\d+(?:\.\d+)?)(ms|s|m|h|d)", t, re.IGNORECASE)
    if m:
        factor = {"ms": 1, "s": 1000, "m": 60_000, "h": 3_600_000, "d": 86_400_000}[m.group(2).lower()]
        return int(float(m.group(1)) * factor)
    m = _DURATION.fullmatch(t)
    if m and any(m.groups()):
        d, h, mi, s = (float(x) if x else 0.0 for x in m.groups())
        return int(((d * 24 + h) * 60 + mi) * 60_000 + s * 1000)
    raise UsageError(f"not a duration: {text!r} (use milliseconds, 90s, 15m, 2h, 3d or ISO-8601 such as PT1H)")


def flow_nodes(xml: str) -> List[Tuple[str, str, Optional[str]]]:
    """(id, element type, name) of the flow nodes of every process in a BPMN document."""
    root = ET.fromstring(xml.encode("utf-8"))
    kinds = {"task", "userTask", "serviceTask", "sendTask", "receiveTask", "manualTask", "scriptTask", "businessRuleTask",
             "callActivity", "subProcess", "startEvent", "endEvent", "intermediateCatchEvent", "intermediateThrowEvent",
             "boundaryEvent", "exclusiveGateway", "parallelGateway", "inclusiveGateway", "eventBasedGateway",
             "complexGateway"}
    out = []
    for el in root.iter():
        tag = el.tag.split("}")[-1]
        if tag in kinds and el.get("id"):
            out.append((el.get("id"), tag, el.get("name")))
    return out


class Output:
    def __init__(self, as_json: bool) -> None:
        self.as_json = as_json

    def line(self, text: str = "") -> None:
        if not self.as_json:
            print(text)

    def data(self, obj: Any) -> None:
        if self.as_json:
            print(json.dumps(obj, ensure_ascii=False, indent=1))


def describe_state(state: Dict[str, Any]) -> List[str]:
    if not state:
        return ["(no instance)"]
    if state.get("ended"):
        return [f"instance {state.get('instanceId')}: ended"]
    lines = [f"instance {state.get('instanceId')}: waiting in {', '.join(state.get('activeActivityIds') or []) or '-'}"]
    for t in state.get("tasks") or []:
        lines.append(f"  task       {t['key']:<22} id={t['id']}" + (f"  {t['name']}" if t.get("name") else ""))
    for x in state.get("externalTasks") or []:
        lines.append(f"  external   {x['activityId']:<22} id={x['id']}  topic={x['topic']}")
    for m in state.get("messageSubscriptions") or []:
        lines.append(f"  message    {m['name']:<22} at {m['activityId']}")
    for t in state.get("timers") or []:
        lines.append(f"  timer      due {t.get('dueDate')}")
    for g in state.get("waitingAtJoin") or []:
        lines.append(f"  join       {g:<22} a token waits for the other branches")
    for i in state.get("incidentIds") or []:
        lines.append(f"  incident   id={i}")
    return lines


def _jobs_text(c: Dict[str, Any]) -> str:
    failed = c.get("failedJobs") or 0
    return f"{c['executedJobs']} job(s)" + (f", {failed} failed" if failed else "")


def print_problems(out: Output, path: str, problems: List[Dict[str, Any]]) -> None:
    for p in problems:
        element = f" [{p['elementId']}]" if p.get("elementId") else ""
        out.line(f"{path}:{p.get('line')}:{p.get('column')}:{element} {p.get('message')}")


def _engine_from(args: argparse.Namespace) -> Engine:
    return create_engine(module_dir=args.module_dir, history=getattr(args, "history", None),
                         enforce_history_time_to_live=False if getattr(args, "no_ttl", False) else None)


def _read(path: str) -> str:
    try:
        return Path(path).read_text(encoding="utf-8")
    except OSError as e:
        raise UsageError(f"cannot read {path}: {e.strerror or e}") from None


# ------------------------------------------------------------------------------------------------------------ commands

def cmd_version(args: argparse.Namespace, out: Output) -> int:
    from ._module import locate
    info: Dict[str, Any] = {"sdk": __version__, "api": API_VERSION, "python": platform.python_version(),
                            "platform": f"{platform.system()} {platform.machine()}"}
    try:
        files = locate(args.module_dir)
        data = files.read_wasm()
        import hashlib
        info["module"] = {"version": files.version, "sha256": hashlib.sha256(data).hexdigest(),
                          "loaderSha256": files.loader_sha256, "path": str(files.wasm), "bundled": files.bundled,
                          "verified": files.verified, "sizeBytes": len(data), "compressed": files.compressed}
    except FluxnovaError as e:
        info["module"] = {"error": str(e)}
    try:
        from importlib.metadata import version as dist_version
        from ._v8host import _import_mini_racer
        mr = _import_mini_racer()
        info["host"] = {"name": "v8", "package": f"mini-racer {dist_version('mini-racer')}"}
        ctx = mr.MiniRacer()
        try:
            v = ctx.v8_version
            info["host"]["v8"] = v() if callable(v) else v
        finally:
            ctx.close()
    except Exception as e:  # noqa: BLE001
        info["host"] = {"error": str(e)}
    if out.as_json:
        out.data(info)
    else:
        out.line(f"fluxnova-wasm SDK {info['sdk']} (API {info['api']}), Python {info['python']}, {info['platform']}")
        m = info["module"]
        if "error" in m:
            out.line(f"module: {m['error']}")
        else:
            out.line(f"module: {m['version'] or 'unknown version'}  sha256 {m['sha256']}"
                     f"  ({'bundled' if m['bundled'] else m['path']}, {'verified' if m['verified'] else 'not verified'})")
        h = info.get("host", {})
        out.line(f"host: {h.get('name', '?')} {h.get('v8', '')} ({h.get('package', h.get('error', ''))})".rstrip())
    return EXIT_OK if "error" not in info["module"] else EXIT_ERROR


def cmd_validate(args: argparse.Namespace, out: Output) -> int:
    with _engine_from(args) as engine:
        results = []
        status = EXIT_OK
        for path in args.files:
            v = engine.validate(_read(path), name=Path(path).name)
            results.append({"file": path, **v})
            if v["valid"]:
                keys = ", ".join(f"{d['key']}" for d in v.get("processDefinitions") or [])
                out.line(f"{path}: valid ({keys or 'no executable process'})")
            else:
                status = EXIT_FAILED
                out.line(f"{path}: {len(v['problems'])} problem(s)")
                print_problems(out, path, v["problems"])
        out.data(results if len(results) > 1 else results[0])
        return status


def _do_step(engine: Engine, state: Dict[str, Any], step: str) -> Tuple[str, Any, Dict[str, Any]]:
    """Executes one textual step on the current instance; returns (description, raw result, new state)."""
    words = shlex.split(step)
    if not words:
        raise UsageError("empty step")
    verb, rest = words[0].lower(), words[1:]
    instance = state.get("instanceId")
    if verb == "complete":
        if not rest:
            raise UsageError("complete needs a task key or id")
        target, variables = rest[0], parse_assignments(rest[1:])
        tasks = engine.get_tasks(instance)
        task = next((t for t in tasks if t["key"] == target or t["id"] == target), None)
        if task is None:
            raise UsageError(f"no open task {target!r} (open: {', '.join(t['key'] for t in tasks) or 'none'})")
        new = engine.complete_task(task["id"], variables)
        return f"complete {task['key']}", new, new
    if verb == "external":
        if not rest:
            raise UsageError("external needs a topic, activity id or external task id")
        target, variables = rest[0], parse_assignments(rest[1:])
        tasks = engine.get_external_tasks(instance_id=instance)
        task = next((t for t in tasks if target in (t["topic"], t["activityId"], t["id"])), None)
        if task is None:
            raise UsageError(f"no external task {target!r} (open: {', '.join(t['activityId'] for t in tasks) or 'none'})")
        new = engine.complete_external_task(task["id"], variables)
        return f"external {task['activityId']}", new, new
    if verb == "message":
        if not rest:
            raise UsageError("message needs a name")
        new = engine.correlate_message(rest[0], instance_id=instance, variables=parse_assignments(rest[1:]))
        return f"message {rest[0]}", new, engine.get_state(instance) if instance else new
    if verb == "advance":
        if len(rest) != 1:
            raise UsageError("advance needs one duration")
        c = engine.advance_clock(parse_duration_ms(rest[0]))
        return f"advance {rest[0]} -> {c['time']}, {_jobs_text(c)}", c, engine.get_state(instance) if instance else {}
    if verb == "clock":
        c = engine.set_clock(rest[0] if rest else None)
        return f"clock {c['time']}, {_jobs_text(c)}", c, engine.get_state(instance) if instance else {}
    if verb == "jobs":
        c = engine.execute_due_jobs()
        return f"jobs: {_jobs_text(c)}", c, engine.get_state(instance) if instance else {}
    if verb == "delete":
        new = engine.delete_instance(instance, " ".join(rest) or None)
        return "delete", new, new
    raise UsageError(f"unknown step {verb!r} (complete, external, message, advance, clock, jobs, delete)")


def cmd_run(args: argparse.Namespace, out: Output) -> int:
    scenario: Dict[str, Any] = {}
    if args.scenario:
        try:
            scenario = json.loads(_read(args.scenario))
        except ValueError as e:
            raise UsageError(f"{args.scenario} is not valid JSON: {e}") from None
    variables = {**scenario.get("variables", {}), **parse_assignments(args.var or [])}
    steps = list(scenario.get("steps", [])) + list(args.step or [])
    report: Dict[str, Any] = {"file": args.file, "steps": []}
    with _engine_from(args) as engine:
        engine.set_clock(args.clock or scenario.get("clock") or "2030-01-01T00:00:00Z")
        try:
            deployed = engine.deploy(_read(args.file), name=Path(args.file).name)
        except ParseError as e:
            out.line(f"{args.file}: the engine cannot deploy it")
            print_problems(out, args.file, e.problems)
            out.data({"file": args.file, "error": e.to_dict()})
            return EXIT_FAILED
        keys = [d["key"] for d in deployed["processDefinitions"]]
        key = args.key or scenario.get("process") or (keys[0] if len(keys) == 1 else None)
        if key is None:
            raise UsageError(f"the document has {len(keys)} processes ({', '.join(keys)}): choose one with --key")
        state = engine.start_process(key, variables, business_key=args.business_key or scenario.get("businessKey"))
        out.line(f"start {key}")
        for line in describe_state(state):
            out.line("  " + line)
        report["steps"].append({"step": "start", "state": state})
        failed = False
        for step in steps:
            try:
                text, _, state = _do_step(engine, state, step)
            except FluxnovaError as e:
                out.line(f"{step}: FAILED {e.type}: {e}")
                report["steps"].append({"step": step, "error": e.to_dict()})
                failed = True
                break
            out.line(text)
            for line in describe_state(state):
                out.line("  " + line)
            report["steps"].append({"step": step, "state": state})
        instance = report["steps"][0]["state"]["instanceId"]
        history = engine.get_history(instance)
        path = [a["activityId"] + (" (canceled)" if a.get("canceled") else "") for a in history["activities"]]
        out.line("")
        out.line(f"path: {' -> '.join(path) or '-'}")
        out.line(f"state: {history.get('state')}  variables: {json.dumps(history.get('variables'), ensure_ascii=False)}")
        incidents = engine.get_incidents(instance)
        for i in incidents:
            out.line(f"incident {i['type']} at {i.get('activityId')}: {i.get('message')}")
        report["history"] = history
        report["incidents"] = incidents
        out.data(report)
        return EXIT_FAILED if failed else EXIT_OK


def cmd_explore(args: argparse.Namespace, out: Output) -> int:
    xml = _read(args.file)
    nodes = flow_nodes(xml)
    results = []
    with _engine_from(args) as engine:
        try:
            deployed = engine.deploy(xml, name=Path(args.file).name)
        except ParseError as e:
            out.line(f"{args.file}: the engine cannot deploy it")
            print_problems(out, args.file, e.problems)
            out.data({"file": args.file, "error": e.to_dict()})
            return EXIT_FAILED
        for d in deployed["processDefinitions"]:
            if args.key and d["key"] != args.key:
                continue
            r = engine.explore(d["id"], cases=args.cases, variables=parse_assignments(args.var or []),
                               max_steps=args.max_steps)
            results.append({"process": d["key"], **r})
            out.line(f"{d['key']}: {r['cases']} cases, {r['actions']} actions, "
                     f"{r['reachedFlowNodes']} of {r['flowNodes']} flow nodes reached")
            out.line("  how the cases stopped: " + ", ".join(f"{k} {v}" for k, v in r["stops"].items()))
            if r.get("errors"):
                out.line("  engine errors: " + ", ".join(f"{k} {v}" for k, v in r["errors"].items()))
                for k, message in (r.get("errorMessages") or {}).items():
                    out.line(f"    {k}: {message}")
            reached = r.get("reachedFlowNodeIds")
            if reached is not None:
                never = [n for n in nodes if n[0] not in set(reached)]
                ends = [n[0] for n in nodes if n[1] == "endEvent" and n[0] in set(reached)]
                out.line("  end events reached: " + (", ".join(ends) or "none"))
                out.line("  never reached: " + (", ".join(f"{i} ({k})" for i, k, _ in never) or "none"))
            elif r["reachedFlowNodes"] < r["flowNodes"]:
                out.line(f"  {r['flowNodes'] - r['reachedFlowNodes']} flow node(s) never reached (this module reports "
                         "counts only; ids need the reachedFlowNodeIds field, see sdk/spec/API.md)")
    out.data(results)
    return EXIT_OK if results else EXIT_FAILED


def default_conformance_dir() -> Path:
    bundled = Path(__file__).resolve().parent / "_conformance_data"
    if bundled.is_dir():
        return bundled
    return Path(__file__).resolve().parents[3] / "spec" / "conformance"


def cmd_conformance(args: argparse.Namespace, out: Output) -> int:
    from ._conformance import run_all
    directory = Path(args.directory) if args.directory else default_conformance_dir()
    t0 = time.perf_counter()
    with _engine_from(args) as engine:
        results = run_all(engine, directory, only=args.only or None)
    counts: Dict[str, int] = {}
    for r in results:
        counts[r.outcome] = counts.get(r.outcome, 0) + 1
        out.line(f"{r.outcome:<17} {r.id}" + (f"  ({r.note})" if r.outcome == "expected-failure" and r.note else ""))
        if r.outcome == "fail":
            for d in ([r.error] if r.error else []) + r.differences[:5]:
                out.line(f"    {d}")
    elapsed = time.perf_counter() - t0
    out.line(f"{len(results)} scenarios: " + ", ".join(f"{v} {k}" for k, v in sorted(counts.items())) + f" ({elapsed:.1f} s)")
    out.data({"directory": str(directory), "elapsedSeconds": round(elapsed, 2), "counts": counts,
              "results": [{"id": r.id, "outcome": r.outcome, "error": r.error, "differences": r.differences,
                           "trace": r.trace if args.trace else None} for r in results]})
    return EXIT_OK if counts.get("fail", 0) == 0 else EXIT_FAILED


def _rss_mib() -> Optional[float]:
    try:
        with open("/proc/self/status", encoding="ascii") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    return int(line.split()[1]) / 1024
    except OSError:
        pass
    try:
        import subprocess
        return int(subprocess.check_output(["ps", "-o", "rss=", "-p", str(os.getpid())]).strip()) / 1024
    except Exception:  # noqa: BLE001
        return None


def cmd_bench(args: argparse.Namespace, out: Output) -> int:
    """The workload of the project's benchmark (bench/node.mjs), so the numbers compare across SDKs and hosts."""
    bpmn_dir = default_conformance_dir() / "bpmn"
    order = (bpmn_dir / "order.bpmn").read_text(encoding="utf-8")
    parallel = (bpmn_dir / "parallel.bpmn").read_text(encoding="utf-8")

    def since(t: float) -> float:
        return round((time.perf_counter() - t) * 1000, 2)

    def median(values: List[float]) -> float:
        return sorted(values)[len(values) // 2]

    result: Dict[str, Any] = {"rssBeforeMiB": _rss_mib()}
    t = time.perf_counter()
    engine = _engine_from(args)
    result["readyMs"] = since(t)
    try:
        result["rssReadyMiB"] = _rss_mib()
        t = time.perf_counter(); engine.deploy(order); result["firstDeployMs"] = since(t)
        deploys, starts, steps = [], [], []
        for _ in range(10):
            t = time.perf_counter(); engine.deploy(order); deploys.append(since(t))
            t = time.perf_counter(); s = engine.start_process("order"); starts.append(since(t))
            t = time.perf_counter(); engine.complete_task(s["tasks"][0]["id"], {"amount": 1500}); steps.append(since(t))
        result.update(deployMs=median(deploys), startMs=median(starts), stepMs=median(steps))
        engine.reset()
        engine.deploy(parallel)
        cases = max(1, args.actions // 4)   # one case of the parallel process = 4 actions
        t = time.perf_counter()
        for _ in range(cases):
            s = engine.start_process("parallel")
            for task in s["tasks"]:
                engine.complete_task(task["id"])
            for task in engine.get_tasks(s["instanceId"]):
                engine.complete_task(task["id"])
        result["actions"] = cases * 4
        result["actionsMs"] = since(t)
        result["rssAfterActionsMiB"] = _rss_mib()
        t = time.perf_counter(); engine.reset(); result["resetMs"] = since(t)
        result["rssAfterResetMiB"] = _rss_mib()
        if args.explore:
            d = engine.deploy(order)
            t = time.perf_counter()
            x = engine.explore(d["processDefinitions"][0]["id"], cases=args.explore,
                               variables={"amount": 1500, "approved": True})
            result["explore"] = {"cases": args.explore, "actions": x["actions"], "ms": since(t)}
    finally:
        engine.close()
    if out.as_json:
        out.data(result)
    else:
        out.line(f"engine ready          {result['readyMs']:>10.0f} ms")
        out.line(f"first deploy          {result['firstDeployMs']:>10.1f} ms")
        out.line(f"deploy (warm)         {result['deployMs']:>10.1f} ms")
        out.line(f"start an instance     {result['startMs']:>10.1f} ms")
        out.line(f"complete a user task  {result['stepMs']:>10.1f} ms")
        out.line(f"{result['actions']} actions{'':<{12 - len(str(result['actions']))}}{result['actionsMs'] / 1000:>10.2f} s")
        out.line(f"reset()               {result['resetMs']:>10.1f} ms")
        if "explore" in result:
            out.line(f"explore, {args.explore} cases{'':<{7 - len(str(args.explore))}}{result['explore']['ms'] / 1000:>10.2f} s")
        if result.get("rssReadyMiB"):
            out.line(f"memory (process RSS)  {result['rssReadyMiB']:>10.0f} MiB ready, "
                     f"{result['rssAfterActionsMiB']:.0f} MiB after the actions, {result['rssAfterResetMiB']:.0f} MiB after reset()")
    return EXIT_OK


class Repl(cmd.Cmd):
    intro = "fluxnova repl -- type help for the commands, quit to leave."
    prompt = "fluxnova> "

    def __init__(self, engine: Engine) -> None:
        super().__init__()
        self.engine = engine
        self.state: Dict[str, Any] = {}

    def _show(self, value: Any) -> None:
        if isinstance(value, dict) and "activeActivityIds" in value:
            self.state = value
            for line in describe_state(value):
                print(line)
        else:
            print(json.dumps(value, ensure_ascii=False, indent=1))

    def onecmd(self, line: str) -> bool:
        try:
            return super().onecmd(line)
        except (FluxnovaError, UsageError, ValueError, OSError) as e:
            print(f"error: {getattr(e, 'type', type(e).__name__)}: {e}")
            return False

    def emptyline(self) -> bool:
        return False

    def do_deploy(self, arg: str) -> None:
        """deploy <file.bpmn>: deploys a BPMN document."""
        self._show(self.engine.deploy(_read(arg.strip()), name=Path(arg.strip()).name))

    def do_validate(self, arg: str) -> None:
        """validate <file.bpmn>: checks a document without deploying it."""
        v = self.engine.validate(_read(arg.strip()))
        print("valid" if v["valid"] else f"{len(v['problems'])} problem(s)")
        print_problems(Output(False), arg.strip(), v["problems"])

    def do_start(self, arg: str) -> None:
        """start <key> [name=value ...]: starts an instance; it becomes the current instance."""
        words = shlex.split(arg)
        if not words:
            raise UsageError("start needs a process key")
        self._show(self.engine.start_process(words[0], parse_assignments(words[1:])))

    def _step(self, line: str) -> None:
        text, _, state = _do_step(self.engine, self.state, line)
        print(text)
        if state:
            self._show(state)

    def do_complete(self, arg: str) -> None:
        """complete <task key or id> [name=value ...]: completes an open task of the current instance."""
        self._step("complete " + arg)

    def do_external(self, arg: str) -> None:
        """external <topic, activity or id> [name=value ...]: completes an external task."""
        self._step("external " + arg)

    def do_message(self, arg: str) -> None:
        """message <name> [name=value ...]: correlates a message to the current instance."""
        self._step("message " + arg)

    def do_advance(self, arg: str) -> None:
        """advance <duration>: moves the clock (90s, 15m, 2h, 3d, PT1H, milliseconds) and runs due jobs."""
        self._step("advance " + arg)

    def do_clock(self, arg: str) -> None:
        """clock [ISO time]: shows or sets the engine clock."""
        if arg.strip():
            self._step("clock " + arg)
        else:
            self._show(self.engine.get_clock())

    def do_jobs(self, arg: str) -> None:
        """jobs [list]: runs the jobs that are due; "jobs list" shows the jobs of the current instance instead."""
        if arg.strip() == "list":
            for j in self.engine.get_jobs(self.state.get("instanceId")):
                error = f"  last error: {j['exceptionMessage']}" if j.get("exceptionMessage") else ""
                print(f"{j.get('type') or '-':<30} at {j.get('activityId') or '-':<18} retries={j['retries']}"
                      f"  due={j.get('dueDate')}{error}")
        else:
            self._step("jobs")

    def do_incidents(self, arg: str) -> None:
        """incidents [all]: open incidents of the current instance (or of every instance)."""
        instance = None if arg.strip() == "all" else self.state.get("instanceId")
        for i in self.engine.get_incidents(instance):
            print(f"{i['type']:<12} at {i.get('activityId') or '-':<18} id={i['id']}  {i.get('message')}")

    def do_state(self, arg: str) -> None:
        """state [instance id]: shows an instance (default: the current one)."""
        self._show(self.engine.get_state(arg.strip() or self.state.get("instanceId")))

    def do_use(self, arg: str) -> None:
        """use <instance id>: makes another instance current."""
        self._show(self.engine.get_state(arg.strip()))

    def do_tasks(self, arg: str) -> None:
        """tasks [all]: open tasks of the current instance (or of every instance)."""
        instance = None if arg.strip() == "all" else self.state.get("instanceId")
        for t in self.engine.get_tasks(instance):
            print(f"{t['key']:<22} id={t['id']}  instance={t['instanceId']}")

    def do_history(self, arg: str) -> None:
        """history [instance id]: activities in order and variables."""
        h = self.engine.get_history(arg.strip() or self.state.get("instanceId"))
        print(" -> ".join(a["activityId"] + (" (canceled)" if a["canceled"] else "") for a in h["activities"]))
        print(json.dumps(h["variables"], ensure_ascii=False))

    def do_reset(self, arg: str) -> None:
        """reset: drops every deployment and instance."""
        self.engine.reset()
        self.state = {}
        print("engine reset")

    def do_raw(self, arg: str) -> None:
        """raw <json request>: sends a request as it is, e.g. raw {"op": "getClock"}."""
        self._show(self.engine.call_raw(json.loads(arg)))

    def do_quit(self, arg: str) -> bool:
        """quit: leaves the repl."""
        return True

    do_exit = do_quit
    do_EOF = do_quit


def cmd_repl(args: argparse.Namespace, out: Output) -> int:
    with _engine_from(args) as engine:
        engine.set_clock(args.clock or "2030-01-01T00:00:00Z")
        Repl(engine).cmdloop()
    return EXIT_OK


# ---------------------------------------------------------------------------------------------------------- argparse

def build_parser() -> argparse.ArgumentParser:
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--json", action="store_true", help="print machine-readable JSON instead of text")
    common.add_argument("--module-dir", help="directory with fluxnova-engine.wasm and fluxnova-engine.js (default: bundled)")
    engine_opts = argparse.ArgumentParser(add_help=False)
    engine_opts.add_argument("--history", choices=["none", "activity", "audit", "full"], help="history level (default full)")
    engine_opts.add_argument("--no-ttl", action="store_true", help="accept processes without historyTimeToLive")

    p = argparse.ArgumentParser(prog="fluxnova", description="The Fluxnova BPMN engine in WebAssembly, from the command line.")
    p.add_argument("--version", action="version", version=f"fluxnova-wasm {__version__}")
    sub = p.add_subparsers(dest="command", required=True, metavar="command")

    s = sub.add_parser("version", parents=[common], help="SDK, module and host versions, module checksum")
    s.set_defaults(fn=cmd_version)

    s = sub.add_parser("validate", parents=[common, engine_opts], help="parser problems of BPMN files (exit 1 if any)")
    s.add_argument("files", nargs="+")
    s.set_defaults(fn=cmd_validate)

    s = sub.add_parser("run", parents=[common, engine_opts], help="deploy, start and drive one instance step by step",
                       description="Steps: 'complete <task> [k=v ...]', 'external <topic|activity> [k=v ...]', "
                                   "'message <name> [k=v ...]', 'advance <duration>', 'clock <time>', 'jobs', 'delete'.")
    s.add_argument("file")
    s.add_argument("--key", help="process key (needed when the file has several processes)")
    s.add_argument("--var", action="append", metavar="NAME=VALUE", help="start variable (JSON value or text)")
    s.add_argument("--business-key")
    s.add_argument("--step", action="append", metavar="STEP", help="a step, in order (repeatable)")
    s.add_argument("--scenario", help='JSON file: {"process", "variables", "businessKey", "clock", "steps": [...]}')
    s.add_argument("--clock", help="engine clock at the start (default 2030-01-01T00:00:00Z)")
    s.set_defaults(fn=cmd_run)

    s = sub.add_parser("explore", parents=[common, engine_opts], help="drive many cases automatically over the branches")
    s.add_argument("file")
    s.add_argument("--key")
    s.add_argument("--cases", type=int, default=20)
    s.add_argument("--max-steps", type=int, default=400)
    s.add_argument("--var", action="append", metavar="NAME=VALUE")
    s.set_defaults(fn=cmd_explore)

    s = sub.add_parser("conformance", parents=[common], help="run the shared conformance scenarios")
    s.add_argument("directory", nargs="?", help="conformance directory (default: the bundled copy)")
    s.add_argument("--only", action="append", metavar="ID")
    s.add_argument("--trace", action="store_true", help="include the traces in the JSON output")
    s.set_defaults(fn=cmd_conformance)

    s = sub.add_parser("bench", parents=[common, engine_opts], help="start-up, step and throughput measurements")
    s.add_argument("--actions", type=int, default=1000, help="actions of the throughput run (default 1000)")
    s.add_argument("--explore", type=int, default=0, metavar="CASES", help="also time explore() with this many cases")
    s.set_defaults(fn=cmd_bench)

    s = sub.add_parser("repl", parents=[common, engine_opts], help="interactive session")
    s.add_argument("--clock")
    s.set_defaults(fn=cmd_repl)
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    out = Output(getattr(args, "json", False))
    try:
        return args.fn(args, out)
    except UsageError as e:
        print(f"fluxnova {args.command}: {e}", file=sys.stderr)
        return EXIT_USAGE
    except FluxnovaError as e:
        if out.as_json:
            print(json.dumps({"error": {"type": e.type, "message": str(e)}}))
        else:
            print(f"fluxnova {args.command}: {e.type}: {e}", file=sys.stderr)
        return EXIT_ERROR
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())
