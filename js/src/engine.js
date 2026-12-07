// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
//
// The public API. Every method sends one JSON request to the engine and resolves with the operation result, or
// rejects with a FluxnovaError (ParseError for models the engine refuses to deploy).

/** An error reported by the engine or by the bridge. */
export class FluxnovaError extends Error {
  constructor(error) {
    const cause = error?.cause;
    // engine messages such as "check the server logs" say nothing: the message includes the deepest cause
    const detail = cause ? ` (caused by ${String(cause.type).split(".").pop()}: ${String(cause.message).split("\n")[0]})` : "";
    super((error?.message ?? "fluxnova-wasm error") + detail, cause ? { cause } : undefined);
    this.name = "FluxnovaError";
    /** Engine or bridge error type, for example "ProcessEngineException" or "RequestError". */
    this.type = error?.type ?? "Error";
    /** The engine's own message, without the cause. */
    this.engineMessage = error?.message ?? null;
    /** The deepest cause {type, message} (fully qualified Java class name), when there is one. */
    this.cause = cause ?? undefined;
    /** Every cause, outermost first. */
    this.causes = error?.causes ?? [];
  }
}

/** The BPMN document cannot be deployed. `problems` lists every parser error. */
export class ParseError extends FluxnovaError {
  constructor(error) {
    super(error);
    this.name = "ParseError";
    /** @type {Array<{message: string, line: number, column: number, elementId: string|null, elementIds: string[], resource: string}>} */
    this.problems = error?.problems ?? [];
    this.warnings = error?.warnings ?? [];
  }
}

function toError(error) {
  return error?.type === "ParseError" ? new ParseError(error) : new FluxnovaError(error);
}

export class Engine {
  /** @param {(request: object) => Promise<object>} transport sends a request and returns the envelope */
  constructor(transport, close = () => {}) {
    this._transport = transport;
    this._close = close;
    this.lastDurationMs = 0;
  }

  /** Sends a raw request and returns its result. */
  async request(op, args = {}) {
    const envelope = await this._transport({ op, ...args });
    this.lastDurationMs = envelope.durationMs;
    if (!envelope.ok) {
      throw toError(envelope.error);
    }
    return envelope.result;
  }

  /**
   * Rebuilds the engine with other options (drops everything, like reset):
   * history level ("none" | "activity" | "audit" | "full", default "full"), enforceHistoryTimeToLive (default true),
   * bpmnOnly (disables the DMN and CMMN engines, default false).
   */
  configure({ history, enforceHistoryTimeToLive, bpmnOnly } = {}) {
    return this.request("configure", { history, enforceHistoryTimeToLive, bpmnOnly });
  }

  /** Deploys a BPMN 2.0 XML document. Rejects with ParseError when the engine refuses it. */
  deploy(xml, { name = "process.bpmn" } = {}) {
    return this.request("deploy", { xml, name });
  }

  /** Checks whether a document deploys, without keeping it. Never rejects for parser errors. */
  validate(xml, { name = "process.bpmn" } = {}) {
    return this.request("validate", { xml, name });
  }

  /** Starts an instance of the latest version of `key` (or of `definitionId`). Resolves with the instance state. */
  startProcess(key, variables = {}, { businessKey, definitionId } = {}) {
    return this.request("startProcess", { key, variables, businessKey, definitionId });
  }

  /** Active activities, open tasks, external tasks, message subscriptions and timers of an instance. */
  getState(instanceId) {
    return this.request("getState", { instanceId });
  }

  /** Ids of the activities an instance is currently waiting in. */
  async getActivities(instanceId) {
    return (await this.getState(instanceId)).activeActivityIds;
  }

  async getTasks({ instanceId } = {}) {
    return (await this.request("getTasks", { instanceId })).tasks;
  }

  completeTask(taskId, variables = {}) {
    return this.request("completeTask", { taskId, variables });
  }

  async getExternalTasks({ topic, instanceId } = {}) {
    return (await this.request("getExternalTasks", { topic, instanceId })).externalTasks;
  }

  /** Alias of getExternalTasks, named after the external task pattern (fetch, work, complete). */
  fetchExternalTasks(options = {}) {
    return this.getExternalTasks(options);
  }

  completeExternalTask(externalTaskId, variables = {}, { workerId } = {}) {
    return this.request("completeExternalTask", { externalTaskId, variables, workerId });
  }

  correlateMessage(name, { instanceId, businessKey, variables = {} } = {}) {
    return this.request("correlateMessage", { name, instanceId, businessKey, variables });
  }

  /** The engine clock. Timers are evaluated against it. */
  getClock() {
    return this.request("getClock");
  }

  /** Sets the engine clock (ISO-8601 string, Date or epoch milliseconds; null = real time) and runs due jobs. */
  setClock(time, { executeDueJobs = true, instanceId } = {}) {
    const value = time instanceof Date ? time.toISOString() : time;
    return this.request("setClock", { time: value, executeDueJobs, instanceId });
  }

  /** Moves the engine clock forward and runs the timers and jobs that became due. */
  advanceClock(ms, { executeDueJobs = true, instanceId } = {}) {
    return this.request("advanceClock", { ms, executeDueJobs, instanceId });
  }

  /** Runs every job that is due now (there is no background job executor). */
  executeDueJobs({ instanceId } = {}) {
    return this.request("executeDueJobs", { instanceId });
  }

  /** Activities in the order they happened, and the variables of the instance. */
  getHistory(instanceId) {
    return this.request("getHistory", { instanceId });
  }

  /** Open incidents (a job without retries left, for example), of one instance or of all. */
  async getIncidents({ instanceId } = {}) {
    return (await this.request("getIncidents", { instanceId })).incidents;
  }

  /** Jobs (timers, asynchronous continuations, failed jobs) with retries left and last failure, of one instance or of all. */
  async getJobs({ instanceId } = {}) {
    return (await this.request("getJobs", { instanceId })).jobs;
  }

  deleteInstance(instanceId, reason) {
    return this.request("deleteInstance", { instanceId, reason });
  }

  /** Drops every deployment, instance and history entry and starts from a fresh engine. */
  reset() {
    return this.request("reset");
  }

  /**
   * Runs several requests in one call (one crossing of the JS/wasm boundary).
   * @param {Array<{op: string}>} commands
   * @returns {Promise<Array<{ok: boolean, result?: any, error?: any, durationMs: number}>>}
   */
  async batch(commands, { stopOnError = true } = {}) {
    return (await this.request("batch", { commands, stopOnError })).results;
  }

  /** Simulation helper: makes a draft executable and proposes variable values read from its conditions. */
  makeExecutable(xml) {
    return this.request("makeExecutable", { xml });
  }

  /** Simulation helper: drives `cases` instances automatically, spreading them over the conditional branches. */
  explore(definitionId, { cases = 10, variables = {}, maxSteps = 400 } = {}) {
    return this.request("explore", { definitionId, cases, variables, maxSteps });
  }

  /** Releases the engine (terminates the worker when there is one). */
  close() {
    this._close();
  }
}
