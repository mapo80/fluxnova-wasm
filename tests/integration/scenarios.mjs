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

/**
 * Runs an action that must fail and returns what the parity tests compare: the error type, the engine's message and
 * the deepest cause (type and message), and the parser problems. Ids the scenario knows are replaced by their names,
 * so the stable part of the message is compared (every other character of the message is compared as it is).
 */
async function failure(action, ids = {}) {
  const stable = (text) => {
    let out = String(text ?? "");
    for (const [name, id] of Object.entries(ids)) if (id) out = out.split(id).join(`<${name}>`);
    return out;
  };
  try {
    const result = await action();
    return { failed: false, result };
  } catch (e) {
    const out = { failed: true, type: e.type, message: stable(e.engineMessage ?? e.message) };
    if (e.cause) out.cause = { type: e.cause.type, message: stable(e.cause.message) };
    if (e.problems) out.problems = e.problems.map((p) => ({ line: p.line, column: p.column, message: stable(p.message) }));
    return out;
  }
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
    name: "variables: create, update with the same value, another value, another type; large numbers and decimals",
    files: ["order.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["order.bpmn"]);
      const initial = { customer: "ACME", count: 3, ratio: 0.25, flag: true, nothing: null, big: 3000000000, maxSafe: 9007199254740991, negative: -42, tiny: 1e-7 };
      let s = await engine.startProcess("order", initial, { businessKey: "vars-1" });
      const id = s.instanceId;
      let h = await engine.getHistory(id);
      record("after start", h.variables);
      check(JSON.stringify(h.variables) === JSON.stringify(Object.fromEntries(Object.entries(initial).sort(([a], [b]) => a.localeCompare(b)))), "every type round-trips unchanged");
      // the same value again, together with a new variable
      s = await engine.completeTask(s.tasks[0].id, { amount: 1500, customer: "ACME" });
      record("enterOrder done", s.activeActivityIds);
      // the same value again (amount), a new one (approved), another value of the same type (customer, count)
      s = await engine.completeTask((await engine.getTasks({ instanceId: id }))[0].id, { amount: 1500, approved: true, customer: "ACME Corp", count: 4 });
      record("approve done", s.activeActivityIds);
      check(s.activeActivityIds.join() === "register", "resending an existing variable with the same value is accepted");
      // type changes: number -> text, integer -> decimal, boolean -> null; same value again
      s = await engine.completeExternalTask(s.externalTasks[0].id, { amount: "1500", count: 4.5, flag: null, approved: true });
      record("register done", s.activeActivityIds);
      // text -> number, null -> boolean, decimal again, a new text
      s = await engine.correlateMessage("confirmation", { businessKey: "vars-1", variables: { amount: 2000, flag: false, ratio: 0.25, note: "done" } });
      record("message done", s.activeActivityIds);
      h = await engine.getHistory(id);
      record("final variables", h.variables);
      check(h.variables.amount === 2000 && h.variables.count === 4.5 && h.variables.flag === false && h.variables.customer === "ACME Corp"
        && h.variables.big === 3000000000 && h.variables.maxSafe === 9007199254740991 && h.variables.tiny === 1e-7 && h.variables.note === "done",
        "final values and types are the last ones written");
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
  {
    name: "errors: unknown process key, task and external task ids; completing twice; deleting what does not exist",
    files: ["order.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["order.bpmn"]);
      let e = await failure(() => engine.startProcess("nonesiste", {}));
      record("unknown process key", e);
      check(e.type === "NullValueException" && /nonesiste/.test(e.message), "an unknown key is the engine's NullValueException, with the key");
      e = await failure(() => engine.startProcess("order", {}, { definitionId: "no-such-definition" }));
      record("unknown definition id", e);
      e = await failure(() => engine.completeTask("no-such-task"));
      record("unknown task id", e);
      check(e.type === "RequestError", "an unknown task id is reported");
      let s = await engine.startProcess("order");
      const taskId = s.tasks[0].id;
      const ids = { taskId, instanceId: s.instanceId };
      s = await engine.completeTask(taskId, { amount: 50 });
      e = await failure(() => engine.completeTask(taskId, { amount: 50 }), ids);
      record("task completed twice", e);
      check(e.failed, "completing the same task twice fails");
      e = await failure(() => engine.completeExternalTask("no-such-external-task"));
      record("unknown external task id", e);
      const externalId = s.externalTasks[0].id;
      ids.externalTaskId = externalId;
      await engine.completeExternalTask(externalId);
      e = await failure(() => engine.completeExternalTask(externalId), ids);
      record("external task completed twice", e);
      check(e.failed, "completing the same external task twice fails");
      e = await failure(() => engine.deleteInstance("no-such-instance"));
      record("delete an unknown instance", e);
      check(e.failed, "deleting an unknown instance fails");
      e = await failure(() => engine.getState("no-such-instance"));
      record("state of an unknown instance", e);
    },
  },
  {
    name: "errors: a message nobody waits for, a message several instances wait for",
    files: ["event-gateway.bpmn", "order.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["event-gateway.bpmn"]);
      let e = await failure(() => engine.correlateMessage("nobodyWaits"));
      record("message without a waiting instance", e);
      check(e.type === "MismatchingMessageCorrelationException", "no waiting instance: MismatchingMessageCorrelationException");
      const first = await engine.startProcess("eventGateway", {}, { businessKey: "inv-1" });
      const second = await engine.startProcess("eventGateway", {}, { businessKey: "inv-2" });
      e = await failure(() => engine.correlateMessage("paymentReceived"), { first: first.instanceId, second: second.instanceId });
      record("message matching two instances", e);
      check(e.type === "MismatchingMessageCorrelationException", "two waiting instances: MismatchingMessageCorrelationException");
      e = await failure(() => engine.correlateMessage("paymentReceived", { businessKey: "inv-3" }));
      record("message for an unknown business key", e);
      const s = await engine.correlateMessage("paymentReceived", { businessKey: "inv-2" });
      record("the right one still correlates", { ended: s.ended });
    },
  },
  {
    name: "errors: conditions on a value they cannot compare, on a variable that is missing",
    files: ["order.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["order.bpmn"]);
      for (const [label, variables] of [["text", { amount: "abc" }], ["boolean", { amount: true }], ["missing", {}]]) {
        const s = await engine.startProcess("order");
        const e = await failure(() => engine.completeTask(s.tasks[0].id, variables), { taskId: s.tasks[0].id, instanceId: s.instanceId });
        record(`condition on ${label}`, e);
        check(e.failed && e.type !== "MissingReflectionRegistrationError", `a condition on a ${label} value fails with an engine error`);
        record(`state after ${label}`, (await engine.getState(s.instanceId)).activeActivityIds);
      }
      // null and a numeric text are not errors: the expression language compares them (null as 0, "1500" as 1500)
      for (const [label, amount, branch] of [["null", null, "register"], ["a numeric text", "1500", "approve"]]) {
        const s = await engine.startProcess("order");
        const done = await engine.completeTask(s.tasks[0].id, { amount });
        record(`condition on ${label}`, done.activeActivityIds);
        check(done.activeActivityIds.join() === branch, `a condition on ${label} takes the ${branch} branch`);
      }
    },
  },
  {
    name: "errors: documents that are not XML, not executable, not BPMN",
    files: ["not-xml.bpmn", "not-executable.bpmn", "order.bpmn"],
    async run({ engine, xml, check, record, ParseError }) {
      let e = await failure(() => engine.deploy(xml["not-xml.bpmn"], { name: "not-xml.bpmn" }));
      record("deploy a text file", e);
      check(e.type === "ParseError" && e.problems.length === 1 && e.cause?.type === undefined, "a text file is a ParseError with the XML parser's problem");
      const v = await engine.validate(xml["not-xml.bpmn"]);
      record("validate a text file", v);
      check(v.valid === false && v.problems.length === 1, "validate reports a text file as not valid");
      e = await failure(() => engine.deploy(xml["not-executable.bpmn"], { name: "not-executable.bpmn" }));
      record("deploy a model without executable processes", e);
      e = await failure(() => engine.startProcess("sketch"));
      record("start a process that is not executable", e);
      e = await failure(() => engine.deploy("<definitions/>", { name: "empty.bpmn" }));
      record("deploy an XML document that is not BPMN", e);
      e = await failure(() => engine.deploy(xml["order.bpmn"].replace("</definitions>", ""), { name: "truncated.bpmn" }));
      record("deploy a truncated document", e);
      check(e.type === "ParseError", "a truncated document is a ParseError");
      void ParseError;
    },
  },
  {
    name: "errors: invalid clock values, unknown operations, malformed requests",
    files: [],
    async run({ engine, check, record }) {
      for (const [label, action] of [
        ["clock: not a date", () => engine.setClock("not a date")],
        ["clock: boolean", () => engine.setClock(true)],
        ["clock: advance by text", () => engine.request("advanceClock", { ms: "one hour" })],
        ["clock: advance without a value", () => engine.request("advanceClock", {})],
        ["unknown operation", () => engine.request("noSuchOperation")],
        ["variables that are not an object", () => engine.request("startProcess", { key: "x", variables: [1, 2] })],
        ["a variable that is an object", () => engine.startProcess("x", { nested: { a: 1 } })],
        ["history configuration out of range", () => engine.configure({ history: "everything" })],
      ]) {
        record(label, await failure(action));
      }
      const results = await engine.batch([{ op: "getClock" }, { op: "noSuchOperation" }, { op: "getClock" }]);
      record("batch with an unknown operation", results.map((r) => (r.ok ? "ok" : { type: r.error.type, message: r.error.message })));
      check(results.length === 2 && results[1].ok === false && results[1].error.type === "RequestError", "the batch stops at the unknown operation");
      const all = await engine.batch([{ op: "noSuchOperation" }, { op: "getClock" }], { stopOnError: false });
      record("batch that goes on after an error", all.map((r) => r.ok));
    },
  },
  {
    name: "tasks with documentation; variables written twice by listeners, expressions and scripts in a subprocess and a called process",
    files: ["listeners.bpmn"],
    async run({ engine, xml, check, record }) {
      const d = await engine.deploy(xml["listeners.bpmn"], { name: "listeners.bpmn" });
      record("definitions", d.processDefinitions.map((p) => p.key));
      let s = await engine.startProcess("listeners", { counter: 0 });
      const id = s.instanceId;
      record("first task", s.tasks.map((t) => ({ key: t.key, description: t.description })));
      check(s.tasks[0]?.description === "Check the request and write down the outcome.", "the task with documentation starts, with its description");
      s = await engine.completeTask(s.tasks[0].id, { counter: 0, outcome: "ok" });
      let h = await engine.getHistory(id);
      record("after the subprocess", { active: s.activeActivityIds, variables: h.variables });
      check(h.variables.stage === "subprocess" && h.variables.counter === 1 && h.variables.scripted === "subprocess",
        "the end listeners of the subprocess wrote and rewrote the variables");
      const child = (await engine.getTasks()).find((t) => t.key === "childWork");
      record("child task", { description: child?.description });
      await engine.completeTask(child.id, { counter: 1 });
      s = await engine.getState(id);
      h = await engine.getHistory(id);
      record("after the called process", { active: s.activeActivityIds, tasks: s.tasks.map((t) => t.description), variables: h.variables });
      check(h.variables.counter === 11 && h.variables.stage === "child again", "variables written in the called process are mapped back");
      s = await engine.completeTask(s.tasks[0].id, { counter: 12, stage: "closed" });
      check(s.ended, "ended");
      record("final", (await engine.getHistory(id)).variables);
    },
  },
  {
    name: "ISO 8601 cycle timers: R3/PT1H fires three times and stops, stepping by one hour or jumping; R/P1D every day",
    files: ["cycle-timers.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["cycle-timers.bpmn"]);
      const H = 3600 * 1000;
      const count = async (id) => {
        const tasks = await engine.getTasks({ instanceId: id });
        return { remind: tasks.filter((t) => t.key === "remind").length, report: tasks.filter((t) => t.key === "report").length };
      };
      // stepping by exactly one hour lands on each repetition, the third one included
      await engine.setClock("2030-01-01T08:00:00Z");
      let s = await engine.startProcess("cycleTimers");
      const stepping = s.instanceId;
      record("start", { active: s.activeActivityIds, timers: s.timers.map((t) => t.dueDate) });
      const counts = [];
      for (let hour = 1; hour <= 5; hour++) {
        const c = await engine.advanceClock(H);
        const n = await count(stepping);
        counts.push(n.remind);
        record(`+${hour}h`, { time: c.time, executed: c.executedJobs, failed: c.failedJobs, ...n, timers: (await engine.getState(stepping)).timers.map((t) => t.dueDate) });
      }
      check(counts.join() === "1,2,3,3,3", "R3/PT1H fires at 09:00, 10:00 and 11:00, then stops");
      await engine.completeTask((await engine.getTasks({ instanceId: stepping })).find((t) => t.key === "work").id);
      // jumping several hours at once: the repetitions on the way fire at their own times
      await engine.setClock("2030-01-10T08:00:00Z");
      s = await engine.startProcess("cycleTimers");
      const jumping = s.instanceId;
      let c = await engine.advanceClock(5 * H);
      let n = await count(jumping);
      record("+5h at once", { time: c.time, executed: c.executedJobs, ...n });
      check(n.remind === 3, "jumping five hours fires R3/PT1H three times");
      c = await engine.advanceClock(2 * 24 * H);
      n = await count(jumping);
      record("+2 days at once", { time: c.time, executed: c.executedJobs, ...n });
      check(n.remind === 3 && n.report === 2, "R/P1D fires once a day, R3/PT1H stays at three");
      const h = await engine.getHistory(jumping);
      record("firing times", h.activities.filter((a) => a.activityId === "threeReminders" || a.activityId === "everyDay").map((a) => `${a.activityId} ${a.startTime}`));
      const done = await engine.completeTask((await engine.getTasks({ instanceId: jumping })).find((t) => t.key === "work").id);
      record("work done", { timers: done.timers.length });
      check(done.timers.length === 0, "completing the task removes its boundary timers");
    },
  },
  {
    name: "a model that loops through an asynchronous step stops the call with an error instead of running forever",
    files: ["async-loop.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["async-loop.bpmn"]);
      const s = await engine.startProcess("asyncLoop", { passes: 0 });
      const e = await failure(() => engine.executeDueJobs(), { instanceId: s.instanceId });
      record("executeDueJobs", e);
      check(e.type === "RunawayJobException" && /ran 100 times/.test(e.message), "the runaway job is reported");
      const after = await engine.getJobs({ instanceId: s.instanceId });
      record("job left", after.map((j) => ({ type: j.type, activityId: j.activityId })));
      const passes = (await engine.getHistory(s.instanceId)).variables.passes;
      record("passes", passes);
      check(passes === 100, "the loop ran exactly up to the limit");
    },
  },
  {
    name: "simulation helper: explore drives the example models through every branch",
    files: ["order.bpmn", "inclusive.bpmn", "boundary.bpmn"],
    async run({ engine, xml, check, record }) {
      for (const file of ["order.bpmn", "inclusive.bpmn", "boundary.bpmn"]) {
        const d = await engine.deploy(xml[file], { name: file });
        const r = await engine.explore(d.processDefinitions[0].id, { cases: 6 });
        record(file, { cases: r.cases, actions: r.actions, flowNodes: r.flowNodes, reachedFlowNodes: r.reachedFlowNodes, stops: r.stops, errors: r.errors, errorMessages: r.errorMessages });
        check(r.stops.ended === 6 && Object.keys(r.errors).length === 0, `${file}: every case ends without errors`);
      }
      const order = await engine.deploy(xml["order.bpmn"], { name: "order-again.bpmn" });
      const r = await engine.explore(order.processDefinitions[0].id, { cases: 4 });
      check(r.reachedFlowNodes === r.flowNodes, "order: the cases reach every element, both gateway branches included");
    },
  },
  {
    name: "errors raised by the engine itself: a condition that is not a boolean, a missing called process, a script language without engine, an empty script",
    files: ["failures.bpmn", "empty-script.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["failures.bpmn"], { name: "failures.bpmn" });
      for (const [label, action, expected] of [
        ["condition that is not a boolean", () => engine.startProcess("textCondition", { outcome: "ok" }), "ProcessEngineException"],
        ["call activity to a process that is not deployed", () => engine.startProcess("missingCallee"), null],
        ["script language without a script engine", () => engine.startProcess("groovyScript"), null],
      ]) {
        const e = await failure(action);
        record(label, e);
        check(e.failed && !/ENGINE-09008|Exception while instantiating/.test(e.message), `${label}: the engine's own exception, not an instantiation failure`);
        if (expected) check(e.type === expected, `${label}: ${expected}`);
      }
      record("deploy a script task with an empty script", await failure(() => engine.deploy(xml["empty-script.bpmn"], { name: "empty-script.bpmn" })));
      for (const key of ["emptyScript", "emptyJuelScript"]) {
        const e = await failure(() => engine.startProcess(key));
        record(`run ${key}`, e);
        check(!/ENGINE-09008|Exception while instantiating/.test(e.message ?? ""), `${key}: the engine's own outcome`);
      }
    },
  },
  {
    name: "failed jobs and incidents; tokens waiting at a parallel join",
    files: ["failures.bpmn"],
    async run({ engine, xml, check, record }) {
      await engine.deploy(xml["failures.bpmn"], { name: "failures.bpmn" });
      let s = await engine.startProcess("failingJob");
      const id = s.instanceId;
      record("before the job", { active: s.activeActivityIds, jobs: (await engine.getJobs({ instanceId: id })).map((j) => ({ type: j.type, activityId: j.activityId, retries: j.retries })) });
      const c = await engine.executeDueJobs();
      record("job executions", { executed: c.executedJobs, failed: c.failedJobs });
      check(c.failedJobs > 0 && c.executedJobs === 0, "the failing job is reported as failed, the call does not raise");
      const jobs = await engine.getJobs({ instanceId: id });
      record("jobs after the failures", jobs.map((j) => ({ type: j.type, activityId: j.activityId, retries: j.retries, exceptionMessage: j.exceptionMessage, failedActivityId: j.failedActivityId })));
      check(jobs.length === 1 && jobs[0].retries === 0 && /missing/.test(jobs[0].exceptionMessage ?? ""), "no retries left, with the failure's message");
      const incidents = await engine.getIncidents({ instanceId: id });
      record("incidents", incidents.map((i) => ({ type: i.type, activityId: i.activityId, failedActivityId: i.failedActivityId, message: i.message, isTheJob: i.jobId === jobs[0].id })));
      check(incidents.length === 1 && incidents[0].type === "failedJob" && incidents[0].jobId === jobs[0].id, "one failedJob incident for the job");
      s = await engine.getState(id);
      record("state with an incident", { ended: s.ended, active: s.activeActivityIds, incidents: s.incidentIds.length });
      check(s.incidentIds.length === 1 && !s.ended, "the state reports the incident");
      record("all incidents", (await engine.getIncidents()).length);

      s = await engine.startProcess("join");
      record("one branch at the join", { active: s.activeActivityIds, waitingAtJoin: s.waitingAtJoin });
      check(s.waitingAtJoin.join() === "jJoin" && s.activeActivityIds.join() === "jTask", "the token at the join is reported, the active activity is the task");
      s = await engine.completeTask(s.tasks[0].id);
      record("joined", { ended: s.ended, waitingAtJoin: s.waitingAtJoin });
      check(s.ended && s.waitingAtJoin.length === 0, "joined and ended");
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
      await scenario.run({ engine, xml, check, record, trace, ...extras });
    } catch (e) {
      failures.push(`threw: ${e && (e.stack || e.message || e)}`);
    }
    results.push({ name: scenario.name, ok: failures.length === 0, failures, trace });
  }
  return results;
}
