# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Unit tests: no engine is started."""
from __future__ import annotations

import shutil
from datetime import datetime, timedelta, timezone

import pytest

from fluxnova_wasm import FluxnovaError, ParseError
from fluxnova_wasm._conformance import _Context, failure_view, same, trace_differences
from fluxnova_wasm._engine import _clock_time, _duration_ms, _encode
from fluxnova_wasm._errors import error_from_envelope
from fluxnova_wasm._module import locate
from fluxnova_wasm.cli import UsageError, flow_nodes, parse_assignments, parse_duration_ms, parse_value


def test_error_message_includes_the_deepest_cause():
    e = error_from_envelope({"type": "ProcessEngineException", "message": "check the server logs",
                             "cause": {"type": "org.h2.jdbc.JdbcSQLException", "message": "duplicate key\nmore"},
                             "causes": [{"type": "a.B", "message": "x"}]})
    assert type(e) is FluxnovaError
    assert e.type == "ProcessEngineException"
    assert e.engine_message == "check the server logs"
    assert str(e) == "check the server logs (caused by JdbcSQLException: duplicate key)"
    assert e.cause["type"] == "org.h2.jdbc.JdbcSQLException"
    assert e.causes == [{"type": "a.B", "message": "x"}]


def test_parse_error_keeps_the_problems():
    e = error_from_envelope({"type": "ParseError", "message": "The BPMN document cannot be deployed",
                             "problems": [{"message": "bad", "line": 3, "column": 4, "elementId": "t1",
                                           "elementIds": ["t1"], "resource": "p.bpmn"}], "warnings": []})
    assert isinstance(e, ParseError) and isinstance(e, FluxnovaError)
    assert e.problems[0]["elementId"] == "t1"
    assert "3:4 [t1] bad" in str(e)


def test_requests_that_are_not_json_are_refused_locally():
    with pytest.raises(FluxnovaError) as info:
        _encode({"op": "startProcess", "variables": {"x": float("nan")}})
    assert info.value.type == "RequestError"
    assert _encode({"op": "x", "text": "é"}) == '{"op":"x","text":"é"}'


def test_clock_values():
    assert _clock_time(datetime(2030, 1, 2, 3, 4, 5, tzinfo=timezone.utc)) == "2030-01-02T03:04:05.000Z"
    assert _clock_time(datetime(2030, 1, 2, 5, 4, 5, tzinfo=timezone(timedelta(hours=2)))) == "2030-01-02T03:04:05.000Z"
    assert _clock_time(1893456000000) == 1893456000000
    assert _clock_time(None) is None
    with pytest.raises(FluxnovaError):
        _clock_time(datetime(2030, 1, 1))
    assert _duration_ms(timedelta(hours=2)) == 7_200_000
    assert _duration_ms(1500) == 1500


def test_cli_values_and_durations():
    assert parse_value("1500") == 1500 and parse_value("true") is True and parse_value("null") is None
    assert parse_value("ACME") == "ACME" and parse_value('"1500"') == "1500" and parse_value("0.25") == 0.25
    assert parse_assignments(["a=1", "b=x=y", "c="]) == {"a": 1, "b": "x=y", "c": ""}
    with pytest.raises(UsageError):
        parse_assignments(["nothing"])
    with pytest.raises(UsageError):
        parse_assignments(["o={\"a\":1}"])
    assert parse_duration_ms("3600000") == 3_600_000
    assert parse_duration_ms("90s") == 90_000 and parse_duration_ms("2h") == 7_200_000 and parse_duration_ms("3d") == 259_200_000
    assert parse_duration_ms("PT1H30M") == 5_400_000 and parse_duration_ms("P2D") == 172_800_000
    with pytest.raises(UsageError):
        parse_duration_ms("soon")


def test_flow_nodes_of_a_document(bpmn):
    nodes = flow_nodes(bpmn("parallel.bpmn"))
    ids = [n[0] for n in nodes]
    assert "checkStock" in ids and "checkCredit" in ids
    assert any(kind == "parallelGateway" for _, kind, _ in nodes)


def test_trace_comparison_is_json_equality():
    assert same({"a": 1, "b": [1.0, None]}, {"b": [1, None], "a": 1.0})
    assert not same(True, 1) and not same(0, False)
    assert not same([1, 2], [2, 1])
    assert trace_differences([["x", 1]], [["x", 1]]) == []
    assert "missing record" in trace_differences([["x", 1], ["y", 2]], [["x", 1]])[0]


def test_scenario_expressions():
    ctx = _Context({"a.bpmn": "<x/>"})
    ctx.values["s"] = {"tasks": [{"id": "7", "key": "approve"}, {"id": "9", "key": "ship"}], "timers": [1, 2]}
    assert ctx.eval("${s.tasks.0.id}") == "7"
    assert ctx.eval("${s.tasks.*.key}") == ["approve", "ship"]
    assert ctx.eval("${s.timers.#}") == 2
    assert ctx.eval({"$find": "${s.tasks}", "where": {"key": "ship"}}) == {"id": "9", "key": "ship"}
    assert ctx.eval({"$map": "${s.tasks}", "item": {"t": "${item.id}"}}) == [{"t": "7"}, {"t": "9"}]
    assert ctx.eval({"$countBy": "key", "over": "${s.tasks}"}) == {"approve": 1, "ship": 1}
    assert ctx.eval({"$template": "{key}#{id}", "over": "${s.tasks}"}) == ["approve#7", "ship#9"]
    assert ctx.eval({"$replace": [{"$file": "a.bpmn"}, "x", "y"]}) == "<y/>"
    assert ctx.eval({"$repeat": 2, "item": {"op": "getClock"}}) == [{"op": "getClock"}, {"op": "getClock"}]
    assert ctx.eval("plain text") == "plain text"


def test_failure_view_replaces_known_ids():
    def fail():
        raise error_from_envelope({"type": "RequestError", "message": "No active task with id 42",
                                   "cause": {"type": "x.Y", "message": "task 42"}})
    assert failure_view(fail, {"taskId": "42"}) == {"failed": True, "type": "RequestError",
                                                    "message": "No active task with id <taskId>",
                                                    "cause": {"type": "x.Y", "message": "task <taskId>"}}
    assert failure_view(lambda: {"ok": 1}, {}) == {"failed": False, "result": {"ok": 1}}


def test_module_checksums_are_verified(tmp_path):
    files = locate()
    assert files.verified and len(files.wasm_sha256) == 64
    data = files.read_wasm()
    assert data[:4] == b"\0asm"
    copy = tmp_path / "module"
    copy.mkdir()
    (copy / "fluxnova-engine.wasm").write_bytes(data)
    for name in ("fluxnova-engine.js", "SHA256SUMS"):
        shutil.copy(files.directory / name, copy / name)
    plain = locate(copy)
    assert plain.verified and not plain.compressed and plain.read_wasm() == data
    # a damaged module is refused when it is read
    (copy / "fluxnova-engine.wasm").write_bytes(data[:-1] + bytes([data[-1] ^ 1]))
    with pytest.raises(FluxnovaError) as info:
        locate(copy).read_wasm()
    assert info.value.type == "ModuleError" and "checksum mismatch" in str(info.value)
    # so is a changed loader, as soon as the module is located
    (copy / "fluxnova-engine.wasm").write_bytes(data)
    with open(copy / "fluxnova-engine.js", "a", encoding="utf-8") as f:
        f.write("// changed\n")
    with pytest.raises(FluxnovaError) as info:
        locate(copy)
    assert info.value.type == "ModuleError" and "checksum mismatch" in str(info.value)


def test_a_missing_module_is_explained(tmp_path):
    with pytest.raises(FluxnovaError) as info:
        locate(tmp_path)
    assert info.value.type == "ModuleError" and "fluxnova-engine.wasm" in str(info.value)
