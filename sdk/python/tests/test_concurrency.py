# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Several engines in one process, several threads, asyncio."""
from __future__ import annotations

import asyncio
import threading
import time

import pytest

from fluxnova_wasm import FluxnovaError, create_async_engine, create_engine

pytestmark = pytest.mark.engine


def test_two_engines_are_independent(engine, bpmn):
    engine.reset()
    engine.deploy(bpmn("order.bpmn"))
    with create_engine() as other:
        with pytest.raises(FluxnovaError):
            other.start_process("order")
        other.deploy(bpmn("parallel.bpmn"))
        assert other.start_process("parallel")["activeActivityIds"] == ["checkCredit", "checkStock"]
        with pytest.raises(FluxnovaError):
            engine.start_process("parallel")
        assert engine.start_process("order")["activeActivityIds"] == ["enterOrder"]


def test_one_engine_from_many_threads(fresh, bpmn):
    fresh.deploy(bpmn("parallel.bpmn"))
    errors, ended = [], []

    def worker():
        try:
            for _ in range(5):
                s = fresh.start_process("parallel")
                for key in ("checkStock", "checkCredit", "ship"):
                    task = next(t for t in fresh.get_tasks(s["instanceId"]) if t["key"] == key)
                    s = fresh.complete_task(task["id"])
                ended.append(s["ended"])
        except Exception as e:  # noqa: BLE001
            errors.append(e)

    threads = [threading.Thread(target=worker) for _ in range(4)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    assert errors == [] and ended == [True] * 20


def test_two_engines_in_two_threads(engine, bpmn):
    engine.reset()
    with create_engine() as other:
        results = {}

        def run(name, e):
            e.deploy(bpmn("order.bpmn"))
            for _ in range(10):
                s = e.start_process("order")
                e.complete_task(s["tasks"][0]["id"], {"amount": 50})
            results[name] = len(e.get_external_tasks(topic="register"))

        threads = [threading.Thread(target=run, args=(n, e)) for n, e in (("a", engine), ("b", other))]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        assert results == {"a": 10, "b": 10}


def test_asyncio_does_not_block_the_event_loop(bpmn):
    async def scenario():
        ticks = []
        stop = asyncio.Event()

        async def heartbeat():
            while not stop.is_set():
                ticks.append(time.perf_counter())
                await asyncio.sleep(0.01)

        beat = asyncio.create_task(heartbeat())
        engine = await create_async_engine()
        try:
            await engine.deploy(bpmn("order.bpmn"))
            states = await asyncio.gather(*(engine.start_process("order", {"n": i}) for i in range(10)))
            assert sorted(s["activeActivityIds"][0] for s in states) == ["enterOrder"] * 10
            s = await engine.complete_task(states[0]["tasks"][0]["id"], {"amount": 2000})
            assert s["activeActivityIds"] == ["approve"]
            with pytest.raises(FluxnovaError):
                await engine.start_process("missing")
        finally:
            await engine.close()
            stop.set()
            await beat
        gaps = [b - a for a, b in zip(ticks, ticks[1:])]
        # the engine start (about two seconds) ran in a worker thread: the loop kept ticking every ~10 ms
        assert len(ticks) > 50 and max(gaps) < 0.5, max(gaps)

    asyncio.run(scenario())
