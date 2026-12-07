// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
// Unit tests of the JavaScript API with a fake transport (no WebAssembly involved).
import { test } from "node:test";
import assert from "node:assert/strict";
import { Engine, FluxnovaError, ParseError } from "../src/engine.js";

function fake(reply) {
  const sent = [];
  const engine = new Engine(async (request) => {
    sent.push(request);
    return reply(request);
  });
  return { engine, sent };
}

test("requests carry the operation and its arguments", async () => {
  const { engine, sent } = fake(() => ({ ok: true, result: { instanceId: "1" }, durationMs: 2.5 }));
  await engine.startProcess("order", { amount: 5 }, { businessKey: "b" });
  assert.deepEqual(sent[0], { op: "startProcess", key: "order", variables: { amount: 5 }, businessKey: "b", definitionId: undefined });
  assert.equal(engine.lastDurationMs, 2.5);
});

test("results are unwrapped from the envelope", async () => {
  const { engine } = fake(() => ({ ok: true, result: { tasks: [{ id: "t1" }] }, durationMs: 1 }));
  assert.deepEqual(await engine.getTasks(), [{ id: "t1" }]);
});

test("parser errors become ParseError with structured problems", async () => {
  const problems = [{ message: "m", line: 3, column: 7, elementId: "task", elementIds: ["task"], resource: "p.bpmn" }];
  const { engine } = fake(() => ({ ok: false, error: { type: "ParseError", message: "cannot deploy", problems, warnings: [] }, durationMs: 1 }));
  await assert.rejects(engine.deploy("<x/>"), (e) => {
    assert.ok(e instanceof ParseError);
    assert.ok(e instanceof FluxnovaError);
    assert.deepEqual(e.problems, problems);
    assert.equal(e.type, "ParseError");
    return true;
  });
});

test("engine errors become FluxnovaError with the engine type", async () => {
  const { engine } = fake(() => ({ ok: false, error: { type: "ProcessEngineException", message: "boom" }, durationMs: 1 }));
  await assert.rejects(engine.completeTask("t"), (e) => e instanceof FluxnovaError && !(e instanceof ParseError) && e.type === "ProcessEngineException" && e.message === "boom");
});

test("setClock accepts a Date", async () => {
  const { engine, sent } = fake(() => ({ ok: true, result: {}, durationMs: 0 }));
  await engine.setClock(new Date("2030-01-02T03:04:05Z"));
  assert.equal(sent[0].time, "2030-01-02T03:04:05.000Z");
  assert.equal(sent[0].executeDueJobs, true);
});

test("batch returns one envelope per command", async () => {
  const { engine, sent } = fake(() => ({ ok: true, result: { results: [{ ok: true }, { ok: false }] }, durationMs: 0 }));
  const results = await engine.batch([{ op: "getTasks" }, { op: "completeTask", taskId: "x" }], { stopOnError: false });
  assert.equal(results.length, 2);
  assert.equal(sent[0].stopOnError, false);
});

test("convenience methods map to the expected operations", async () => {
  const { engine, sent } = fake(() => ({ ok: true, result: { activeActivityIds: ["a"], externalTasks: [] }, durationMs: 0 }));
  assert.deepEqual(await engine.getActivities("i"), ["a"]);
  await engine.fetchExternalTasks({ topic: "t" });
  await engine.correlateMessage("m", { businessKey: "k" });
  await engine.advanceClock(1000, { executeDueJobs: false });
  assert.deepEqual(sent.map((r) => r.op), ["getState", "getExternalTasks", "correlateMessage", "advanceClock"]);
  assert.equal(sent[3].executeDueJobs, false);
});
