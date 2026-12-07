# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""The API against a real engine."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone

import pytest

from fluxnova_wasm import FluxnovaError, ParseError, create_engine

pytestmark = pytest.mark.engine


def test_order_process_end_to_end(fresh, bpmn):
    d = fresh.deploy(bpmn("order.bpmn"), name="order.bpmn")
    assert [p["key"] for p in d["processDefinitions"]] == ["order"]
    s = fresh.start_process("order", {"customer": "ACME"}, business_key="o-1")
    assert s["activeActivityIds"] == ["enterOrder"] and not s["ended"]
    s = fresh.complete_task(s["tasks"][0]["id"], {"amount": 1500})
    assert fresh.get_activities(s["instanceId"]) == ["approve"]
    s = fresh.complete_task(fresh.get_tasks(s["instanceId"])[0]["id"], {"approved": True})
    ext = fresh.fetch_external_tasks(topic="register")
    assert [x["activityId"] for x in ext] == ["register"]
    s = fresh.complete_external_task(ext[0]["id"], {"reference": "R-1"}, worker_id="py")
    s = fresh.correlate_message("confirmation", business_key="o-1")
    assert len(s["timers"]) == 1
    assert fresh.advance_clock(timedelta(hours=1))["executedJobs"] == 0
    c = fresh.advance_clock(timedelta(days=2))
    assert c["executedJobs"] == 1 and c["time"] == "2030-01-03T01:00:00Z"
    assert fresh.get_state(s["instanceId"])["ended"]
    h = fresh.get_history(s["instanceId"])
    assert h["state"] == "COMPLETED"
    assert [a["activityId"] for a in h["activities"]][:2] == ["start", "enterOrder"]
    assert h["variables"] == {"amount": 1500, "approved": True, "customer": "ACME", "reference": "R-1"}
    assert fresh.last_duration_ms >= 0


def test_parse_errors_are_structured(fresh, bpmn):
    with pytest.raises(ParseError) as info:
        fresh.deploy(bpmn("broken.bpmn"), name="broken.bpmn")
    problems = info.value.problems
    assert len(problems) == 4
    assert {p["elementId"] for p in problems} >= {"calculate", "wait"}
    assert all(isinstance(p["line"], int) and isinstance(p["column"], int) for p in problems)
    v = fresh.validate(bpmn("broken.bpmn"))
    assert v["valid"] is False and len(v["problems"]) == 4
    assert fresh.validate(bpmn("order.bpmn"))["valid"] is True


def test_engine_errors_carry_type_and_cause(fresh, bpmn):
    fresh.deploy(bpmn("order.bpmn"))
    s = fresh.start_process("order")
    with pytest.raises(FluxnovaError) as info:
        fresh.complete_task(s["tasks"][0]["id"], {"amount": "abc"})
    e = info.value
    assert e.type == "ProcessEngineException"
    assert e.cause and e.cause["type"].endswith("ELException")
    assert "caused by ELException" in str(e)
    assert "check the server logs" not in str(e)
    with pytest.raises(FluxnovaError) as info:
        fresh.request("noSuchOperation")
    assert info.value.type == "RequestError" and "noSuchOperation" in str(info.value)


def test_clock_accepts_datetimes_and_epoch_milliseconds(fresh):
    c = fresh.set_clock(datetime(2031, 5, 6, 7, 8, 9, 250000, tzinfo=timezone.utc))
    assert c["time"] == "2031-05-06T07:08:09.250Z"
    assert fresh.set_clock(1924992000000)["time"] == "2031-01-01T00:00:00Z"
    assert fresh.get_clock()["time"] == "2031-01-01T00:00:00Z"


def test_batch_and_raw_envelopes(fresh, bpmn):
    fresh.deploy(bpmn("parallel.bpmn"))
    results = fresh.batch([{"op": "startProcess", "key": "parallel"}, {"op": "nope"}, {"op": "getClock"}],
                          stop_on_error=False)
    assert [r["ok"] for r in results] == [True, False, True]
    assert results[1]["error"]["type"] == "RequestError"
    env = fresh.call_raw({"op": "getClock"})
    assert env["ok"] is True and "durationMs" in env


def test_variables_round_trip(fresh, bpmn):
    fresh.deploy(bpmn("order.bpmn"))
    big = 2 ** 62  # beyond JavaScript's safe integers: exact in Python and on the engine (64-bit long)
    values = {"text": "Grüße 東京 \U0001F600", "int": 42, "neg": -7, "dec": 0.125, "yes": True, "no": False,
              "none": None, "big": big}
    s = fresh.start_process("order", values)
    assert fresh.get_history(s["instanceId"])["variables"] == values


def test_reset_and_configure(fresh, bpmn):
    fresh.deploy(bpmn("order.bpmn"))
    fresh.reset()
    with pytest.raises(FluxnovaError):
        fresh.start_process("order")
    assert fresh.configure(history="activity")["history"] == "activity"
    assert fresh.configure(history="full")["history"] == "full"


def test_closed_engine_refuses_calls():
    with create_engine() as e:
        assert e.startup_ms > 0
        assert e.get_clock()["executedJobs"] == 0
    assert e.closed
    with pytest.raises(FluxnovaError) as info:
        e.get_clock()
    assert info.value.type == "EngineClosed"


def test_engine_options_at_creation(bpmn):
    xml = bpmn("order.bpmn").replace(' fluxnova:historyTimeToLive="P1D"', "")
    with create_engine(enforce_history_time_to_live=False, history="none") as e:
        assert e.deploy(xml)["processDefinitions"][0]["key"] == "order"
        s = e.start_process("order")
        assert e.get_history(s["instanceId"])["activities"] == []


def test_failing_job_opens_an_incident_without_raising(fresh, bpmn):
    fresh.deploy(bpmn("failures.bpmn"), name="failures.bpmn")
    s = fresh.start_process("failingJob")
    assert [j["retries"] for j in fresh.get_jobs(s["instanceId"])] == [3]
    c = fresh.execute_due_jobs()
    assert c["executedJobs"] == 0 and c["failedJobs"] == 3
    job = fresh.get_jobs(s["instanceId"])[0]
    assert job["retries"] == 0 and "missing" in job["exceptionMessage"] and job["type"] == "async-continuation"
    incidents = fresh.get_incidents(s["instanceId"])
    assert [(i["type"], i["jobId"]) for i in incidents] == [("failedJob", job["id"])]
    assert fresh.get_state(s["instanceId"])["incidentIds"] == [incidents[0]["id"]]
    assert len(fresh.get_incidents()) == 1


def test_token_waiting_at_a_join_and_task_description(fresh, bpmn):
    fresh.deploy(bpmn("failures.bpmn"), name="failures.bpmn")
    s = fresh.start_process("join")
    assert s["activeActivityIds"] == ["jTask"] and s["waitingAtJoin"] == ["jJoin"]
    s = fresh.complete_task(s["tasks"][0]["id"])
    assert s["ended"] and s["waitingAtJoin"] == []
    fresh.deploy(bpmn("subprocess-listeners.bpmn"))
    s = fresh.start_process("subprocessListeners", {"counter": 1})
    assert s["tasks"][0]["description"] == "Check the documents.\nWrite down what is missing."
    fresh.complete_task(s["tasks"][0]["id"])
    assert fresh.get_history(s["instanceId"])["variables"] == {"counter": 20, "result": "final"}


def test_a_document_that_is_not_xml(fresh, bpmn):
    with pytest.raises(ParseError) as info:
        fresh.deploy(bpmn("not-xml.bpmn"))
    p = info.value.problems
    assert len(p) == 1 and p[0]["line"] >= 1 and p[0]["column"] >= 1
    assert fresh.validate(bpmn("not-xml.bpmn"))["valid"] is False
