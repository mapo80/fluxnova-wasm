# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""The fluxnova command line (sdk/spec/CLI.md)."""
from __future__ import annotations

import json

import pytest

from fluxnova_wasm.cli import main

pytestmark = pytest.mark.engine


def run(capsys, *argv):
    code = main(list(argv))
    out = capsys.readouterr()
    return code, out.out, out.err


def test_version(capsys):
    code, out, _ = run(capsys, "version", "--json")
    info = json.loads(out)
    assert code == 0 and info["module"]["verified"] and len(info["module"]["sha256"]) == 64
    assert info["host"]["name"] == "v8"


def test_validate_exit_codes(capsys, conformance_dir):
    code, out, _ = run(capsys, "validate", str(conformance_dir / "bpmn" / "order.bpmn"))
    assert code == 0 and "valid (order)" in out
    code, out, _ = run(capsys, "validate", str(conformance_dir / "bpmn" / "broken.bpmn"))
    assert code == 1 and ":6:51: [calculate]" in out
    code, out, _ = run(capsys, "validate", "--json", str(conformance_dir / "bpmn" / "broken.bpmn"))
    assert code == 1 and len(json.loads(out)["problems"]) == 4


def test_run_with_steps(capsys, conformance_dir):
    code, out, _ = run(capsys, "run", str(conformance_dir / "bpmn" / "order.bpmn"), "--var", "customer=ACME",
                       "--step", "complete enterOrder amount=1500", "--step", "complete approve approved=true",
                       "--step", "external register", "--step", "message confirmation", "--step", "advance P2D")
    assert code == 0
    assert "path: start -> enterOrder -> amountCheck -> approve -> register" in out
    assert "state: COMPLETED" in out


def test_run_reports_a_failing_step(capsys, conformance_dir):
    code, out, _ = run(capsys, "run", str(conformance_dir / "bpmn" / "order.bpmn"), "--step", "complete enterOrder")
    assert code == 1 and "FAILED ProcessEngineException" in out


def test_run_usage_errors(capsys, conformance_dir):
    code, _, err = run(capsys, "run", str(conformance_dir / "bpmn" / "order.bpmn"), "--step", "complete nothing")
    assert code == 2 and "no open task" in err


def test_explore(capsys, conformance_dir):
    code, out, _ = run(capsys, "explore", "--json", "--cases", "5", str(conformance_dir / "bpmn" / "parallel.bpmn"))
    r = json.loads(out)[0]
    assert code == 0 and r["cases"] == 5 and r["stops"] == {"ended": 5} and r["reachedFlowNodes"] == r["flowNodes"]


def test_conformance_subset(capsys):
    code, out, _ = run(capsys, "conformance", "--only", "03-parallel-gateway", "--only", "10-batch")
    assert code == 0 and "2 scenarios: 2 pass" in out


def test_bench(capsys):
    code, out, _ = run(capsys, "bench", "--json", "--actions", "40")
    r = json.loads(out)
    assert code == 0 and r["actions"] >= 40 and r["readyMs"] > 0


def test_missing_module_is_an_error(capsys, tmp_path):
    code, _, err = run(capsys, "validate", "--module-dir", str(tmp_path), str(tmp_path / "x.bpmn"))
    assert code == 3 and "ModuleError" in err


def test_repl_session(capsys, engine, conformance_dir):
    from fluxnova_wasm.cli import Repl
    engine.reset()
    engine.set_clock("2030-01-01T00:00:00Z")
    repl = Repl(engine)
    for line in (f"deploy {conformance_dir / 'bpmn' / 'order.bpmn'}", "start order customer=ACME",
                 "complete enterOrder amount=50", "external register", "message confirmation", "advance 2d",
                 "history", "complete nothing", "raw {\"op\": \"getClock\"}"):
        assert not repl.onecmd(line)
    out = capsys.readouterr().out
    assert "waiting in enterOrder" in out and "instance 5: ended" in out
    assert "start -> enterOrder -> amountCheck -> register" in out
    assert "error: UsageError: no open task 'nothing'" in out
    assert '"executedJobs": 0' in out
    assert repl.onecmd("quit") is True


def test_run_reports_failed_jobs_and_incidents(capsys, conformance_dir):
    code, out, _ = run(capsys, "run", str(conformance_dir / "bpmn" / "failures.bpmn"), "--key", "failingJob", "--step", "jobs")
    assert code == 0
    assert "jobs: 0 job(s), 3 failed" in out
    assert "incident   id=" in out and "incident failedJob at fjCompute" in out
