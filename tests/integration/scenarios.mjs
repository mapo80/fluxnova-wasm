// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// Integration scenarios, written once against the public Engine API and executed on every backend:
// WebAssembly in Node (same thread and worker thread), WebAssembly in headless browsers, and the same engine on a JVM.
// Each scenario records a trace of what the engine reported; the parity tests require identical traces on all backends.

const H = 3600 * 1000;

/** Finds the open task with the given definition key of an instance. */
async function task(engine, instanceId, key) {
  const tasks = await engine.getTasks({ instanceId });
  const found = tasks.find((t) => t.key === key);
  if (!found) throw new Error(`no open task '${key}' (open: ${tasks.map((t) => t.key).join(", ") || "none"})`);
  return found.id;
}

async function history(engine, instanceId) {
  const h = await engine.getHistory(instanceId);
  return { state: h.state, activities: h.activities.map((a) => a.activityId + (a.canceled ? "(canceled)" : "")), variables: h.variables };
}

export const scenarios = [
  {
    name: "deploy, user task with variables, exclusive gateway (conditional branch), external task, message, timer, history",
    files: ["order.bpmn"],
    async run({ engine, xml, check, record }) {
      const d = await engine.deploy(xml["order.bpmn"], { name: "order.bpmn" });
      record("definitions", d.processDefinitions.map((p) => `${p.key}:${p.version}`));
      let s = await engine.startProcess("order", { customer: "ACME" }, { businessKey: "order-1" });
      const id = s.instanceId;
      record("start", s.activeActivityIds);
      check(s.tasks.length === 1 && s.tasks[0].key === "enterOrder", "start waits at enterOrder");
      s = await engine.completeTask(s.tasks[0].id, { amount: 1500 });
      record("after enterOrder", s.activeActivityIds);
      check(s.activeActivityIds.join() === "approve", "amount 1500 takes the conditional branch");
      s = await engine.completeTask(await task(engine, id, "approve"), { approved: true });
      record("after approve", s.activeActivityIds);
      const ext = await engine.fetchExternalTasks({ topic: "register" });
      check(ext.length === 1 && ext[0].activityId === "register", "one external task on topic register");
      s = await engine.completeExternalTask(ext[0].id, { reference: "R-1" });
      record("after external task", { active: s.activeActivityIds, messages: s.messageSubscriptions.map((m) => m.name) });
      s = await engine.correlateMessage("confirmation", { businessKey: "order-1" });
      record("after message", { active: s.activeActivityIds, timers: s.timers.length });
      let c = await engine.advanceClock(1 * H);
      record("+1h", c.executedJobs);
      check(c.executedJobs === 0, "timer not due after one hour");
      c = await engine.advanceClock(48 * H);
      record("+48h", c.executedJobs);
      s = await engine.getState(id);
      check(s.ended, "instance ended after the timer");
      record("history", await history(engine, id));
    },
  },
  {
    name: "exclusive gateway default branch, missing variable error, deletion",
    files: ["order.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["order.bpmn"]);
      let s = await engine.startProcess("order");
      s = await engine.completeTask(s.tasks[0].id, { amount: 50 });
      record("default branch", s.activeActivityIds);
      check(s.activeActivityIds.join() === "register", "amount 50 takes the default branch");
      s = await engine.deleteInstance(s.instanceId, "test cleanup");
      check(s.ended, "deleted instance is no longer running");
      record("deleted history", await history(engine, s.instanceId));
      s = await engine.startProcess("order");
      let error = null;
      try {
        await engine.completeTask(s.tasks[0].id);
      } catch (e) {
        error = e;
      }
      check(error && /amount/.test(error.message), "unknown variable in a condition is reported by the engine");
      record("missing variable", { type: error?.type, mentionsVariable: /amount/.test(error?.message ?? "") });
      record("state after failed completion", (await engine.getState(s.instanceId)).activeActivityIds);
    },
  },
  {
    name: "parallel gateway fork and join",
    files: ["parallel.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["parallel.bpmn"]);
      let s = await engine.startProcess("parallel");
      record("forked", s.activeActivityIds);
      check(s.activeActivityIds.join() === "checkCredit,checkStock", "both branches active");
      s = await engine.completeTask(await task(engine, s.instanceId, "checkStock"));
      record("one branch done", s.activeActivityIds);
      check(s.activeActivityIds.join() === "checkCredit", "join waits for the other branch");
      s = await engine.completeTask(await task(engine, s.instanceId, "checkCredit"));
      record("joined", s.activeActivityIds);
      s = await engine.completeTask(await task(engine, s.instanceId, "ship"));
      check(s.ended, "ended");
      record("history", (await history(engine, s.instanceId)).activities);
    },
  },
  {
    name: "inclusive gateway: several conditions true, then default only",
    files: ["inclusive.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["inclusive.bpmn"]);
      let s = await engine.startProcess("inclusive", { email: true, sms: true });
      record("email+sms", s.activeActivityIds);
      check(s.activeActivityIds.join() === "sendEmail,sendSms", "two branches");
      s = await engine.completeTask(await task(engine, s.instanceId, "sendEmail"));
      record("after email", s.activeActivityIds);
      s = await engine.completeTask(await task(engine, s.instanceId, "sendSms"));
      check(s.ended, "merged and ended");
      s = await engine.startProcess("inclusive", { email: false, sms: false });
      record("none true", s.activeActivityIds);
      check(s.activeActivityIds.join() === "archive", "default branch only");
    },
  },
  {
    name: "boundary events: non-interrupting and interrupting timers, error end event caught on a subprocess",
    files: ["boundary.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["boundary.bpmn"]);
      await engine.setClock("2030-01-01T08:00:00Z");
      let s = await engine.startProcess("boundary");
      record("start", { active: s.activeActivityIds, timers: s.timers.length });
      let c = await engine.advanceClock(1 * H + 1000);
      record("reminder fired", { executed: c.executedJobs, active: (await engine.getState(s.instanceId)).activeActivityIds });
      check((await engine.getState(s.instanceId)).activeActivityIds.join() === "answer,remind", "non-interrupting timer adds remind");
      await engine.completeTask(await task(engine, s.instanceId, "remind"));
      c = await engine.advanceClock(3 * H);
      s = await engine.getState(s.instanceId);
      record("deadline fired", { executed: c.executedJobs, active: s.activeActivityIds });
      check(s.activeActivityIds.join() === "escalate", "interrupting timer cancels answer");
      s = await engine.completeTask(await task(engine, s.instanceId, "escalate"));
      check(s.ended, "escalated and ended");
      record("history escalated", (await history(engine, s.instanceId)).activities);

      s = await engine.startProcess("boundary");
      s = await engine.completeTask(await task(engine, s.instanceId, "answer"));
      record("in subprocess", s.activeActivityIds);
      s = await engine.completeTask(await task(engine, s.instanceId, "charge"), { charged: false });
      record("error caught", s.activeActivityIds);
      check(s.activeActivityIds.join() === "handleFailure", "error end event is caught by the boundary event");
      s = await engine.completeTask(await task(engine, s.instanceId, "handleFailure"));
      check(s.ended, "ended after handling");
      record("history error", (await history(engine, s.instanceId)).activities);
    },
  },
  {
    name: "call activity with variable mapping and an expression service task",
    files: ["call-activity.bpmn"],
    async run({ engine, xml, check, record }) {
      const d = await engine.deploy(xml["call-activity.bpmn"]);
      record("definitions", d.processDefinitions.map((p) => p.key));
      let parent = await engine.startProcess("parent", { input: 21 });
      record("parent waits in", parent.activeActivityIds);
      const children = (await engine.getTasks()).filter((t) => t.key === "work");
      check(children.length === 1, "child instance waits in its user task");
      await engine.completeTask(children[0].id);
      parent = await engine.getState(parent.instanceId);
      record("parent after child", parent.activeActivityIds);
      const h = await engine.getHistory(parent.instanceId);
      record("parent variables", h.variables);
      check(h.variables.output === 42, "output mapped back from the child (21 * 2)");
    },
  },
  {
    name: "event-based gateway: message first, then timer first",
    files: ["event-gateway.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["event-gateway.bpmn"]);
      let s = await engine.startProcess("eventGateway", {}, { businessKey: "inv-1" });
      record("waiting", { active: s.activeActivityIds, messages: s.messageSubscriptions.map((m) => m.name), timers: s.timers.length });
      s = await engine.correlateMessage("paymentReceived", { businessKey: "inv-1" });
      record("paid", (await history(engine, s.instanceId)).activities);
      check(s.ended, "message path ended");
      s = await engine.startProcess("eventGateway", {}, { businessKey: "inv-2" });
      const c = await engine.advanceClock(8 * 24 * H);
      record("timer path", { executed: c.executedJobs, activities: (await history(engine, s.instanceId)).activities });
      check((await engine.getState(s.instanceId)).ended, "timer path ended");
    },
  },
  {
    name: "parser errors of a broken model, validation without deploying",
    files: ["broken.bpmn", "order.bpmn"],
    async run({ engine, xml, check, record, ParseError }) {
      let error = null;
      try {
        await engine.deploy(xml["broken.bpmn"], { name: "broken.bpmn" });
      } catch (e) {
        error = e;
      }
      check(error instanceof ParseError, "deploy rejects with ParseError");
      const problems = (error?.problems ?? []).map((p) => ({ line: p.line, column: p.column, elementId: p.elementId, code: (p.message.match(/^(ENGINE-\d+|cvc-[\w.-]+)/) || [p.message.slice(0, 40)])[0] }));
      record("problems", problems);
      check(problems.length === 4, "four problems");
      check(problems.some((p) => p.elementId === "calculate"), "the unbound service task is named");
      const v = await engine.validate(xml["broken.bpmn"]);
      record("validate broken", { valid: v.valid, count: v.problems.length });
      const ok = await engine.validate(xml["order.bpmn"]);
      record("validate order", { valid: ok.valid, definitions: ok.processDefinitions.map((p) => p.key) });
      check(ok.valid && !v.valid, "validate distinguishes the two");
    },
  },
  {
    name: "batch: many actions in one call",
    files: ["parallel.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["parallel.bpmn"]);
      const starts = await engine.batch(Array.from({ length: 20 }, () => ({ op: "startProcess", key: "parallel" })));
      check(starts.every((r) => r.ok), "20 starts in one batch");
      const tasks = await engine.getTasks();
      const completions = await engine.batch(tasks.map((t) => ({ op: "completeTask", taskId: t.id })));
      record("batch", { starts: starts.length, completions: completions.length, ok: completions.every((r) => r.ok) });
      const open = await engine.getTasks();
      record("open after batch", open.map((t) => t.key).sort().reduce((m, k) => ((m[k] = (m[k] || 0) + 1), m), {}));
      const failing = await engine.batch([{ op: "completeTask", taskId: "no-such-task" }, { op: "getTasks" }]);
      record("stop on error", failing.map((r) => r.ok));
      check(failing.length === 1 && failing[0].ok === false, "batch stops at the first error");
    },
  },
];

/** Runs every scenario on an engine factory; returns [{name, ok, failures, trace}]. */
export async function runScenarios(engine, loadXml, extras = {}) {
  const results = [];
  for (const scenario of scenarios) {
    const xml = {};
    for (const f of scenario.files) xml[f] = await loadXml(f);
    const trace = [];
    const failures = [];
    const check = (ok, what) => {
      if (!ok) failures.push(what);
    };
    const record = (label, value) => trace.push([label, value]);
    try {
      await engine.reset();
      await engine.setClock("2030-01-01T00:00:00Z");
      await scenario.run({ engine, xml, check, record, ...extras });
    } catch (e) {
      failures.push(`threw: ${e && (e.stack || e.message || e)}`);
    }
    results.push({ name: scenario.name, ok: failures.length === 0, failures, trace });
  }
  return results;
}
