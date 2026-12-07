// Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.

/** A process variable value. Objects and arrays are not supported. */
export type VariableValue = string | number | boolean | null;
export type Variables = Record<string, VariableValue>;

export interface EngineOptions {
  /** History level kept by the engine. Default "full" (getHistory needs at least "activity"; variables need "audit"). */
  history?: "none" | "activity" | "audit" | "full";
  /** Reject deployments without a history time-to-live (engine default: true). */
  enforceHistoryTimeToLive?: boolean;
  /** Disable the DMN and CMMN engines (business rule tasks with decisions will not work). Default false. */
  bpmnOnly?: boolean;
}

export interface LoadOptions extends EngineOptions {
  /** Directory (URL) containing fluxnova-engine.js and fluxnova-engine.wasm. Defaults to the package directory. */
  baseUrl?: string | URL;
  /** Explicit URL of fluxnova-engine.wasm. */
  wasmUrl?: string | URL;
  /** Explicit URL of fluxnova-engine.js. */
  scriptUrl?: string | URL;
}

export interface WorkerOptions extends EngineOptions {
  baseUrl?: string | URL;
  /** URL of worker.js (defaults to the one next to index.js). */
  workerUrl?: string | URL;
}

export interface ParseProblem {
  message: string;
  line: number;
  column: number;
  /** Id of the BPMN element the problem is about, when the engine knows it. */
  elementId: string | null;
  elementIds: string[];
  resource: string;
}

export interface ProcessDefinition {
  id: string;
  key: string;
  version: number;
  name: string | null;
}

export interface DeployResult {
  deploymentId: string;
  processDefinitions: ProcessDefinition[];
}

export interface ValidationResult {
  valid: boolean;
  problems: ParseProblem[];
  processDefinitions?: ProcessDefinition[];
}

export interface TaskInfo {
  id: string;
  key: string;
  name: string | null;
  /** The task's documentation in the model. */
  description: string | null;
  instanceId: string;
  assignee: string | null;
}

export interface ExternalTaskInfo {
  id: string;
  activityId: string;
  topic: string;
  instanceId: string;
}

export interface InstanceState {
  instanceId: string;
  ended: boolean;
  /** Sorted ids of the activities the instance waits in. */
  activeActivityIds: string[];
  tasks: TaskInfo[];
  externalTasks: ExternalTaskInfo[];
  messageSubscriptions: { name: string; activityId: string }[];
  timers: { id: string; dueDate: string | null }[];
  /**
   * Gateways where a token waits for the other branches (one entry per waiting token, sorted). These tokens are not
   * active, so they are not in `activeActivityIds`.
   */
  waitingAtJoin: string[];
  /** Ids of the open incidents of the instance (a job without retries left, for example); see `getIncidents()`. */
  incidentIds: string[];
}

export interface ClockResult {
  /** ISO-8601 time of the engine clock. */
  time: string;
  /** Jobs (timers, asynchronous continuations) executed by this call. */
  executedJobs: number;
  /** Job executions that failed in this call (the engine lowers the job's retries; see `getJobs()`, `getIncidents()`). */
  failedJobs: number;
}

export interface IncidentInfo {
  id: string;
  /** For example "failedJob". */
  type: string;
  activityId: string | null;
  failedActivityId: string | null;
  message: string | null;
  /** The failed job, for a "failedJob" incident. */
  jobId: string | null;
  instanceId: string | null;
  time: string | null;
}

export interface JobInfo {
  id: string;
  /** For example "timer-intermediate-transition", "async-continuation". */
  type: string | null;
  activityId: string | null;
  /** Retries left; 0 means the job no longer runs and has an incident. */
  retries: number;
  /** Message of the last failure. */
  exceptionMessage: string | null;
  failedActivityId: string | null;
  dueDate: string | null;
  suspended: boolean;
  instanceId: string | null;
}

export interface HistoricActivity {
  activityId: string;
  type: string;
  name: string | null;
  startTime: string | null;
  endTime: string | null;
  canceled: boolean;
}

export interface History {
  instanceId: string;
  state: string | null;
  activities: HistoricActivity[];
  variables: Record<string, VariableValue>;
}

export interface Envelope<T = unknown> {
  ok: boolean;
  result?: T;
  error?: { type: string; message: string; problems?: ParseProblem[]; cause?: ErrorCause; causes?: ErrorCause[] };
  durationMs: number;
}

export interface ExploreResult {
  cases: number;
  actions: number;
  elapsedMs: number;
  flowNodes: number;
  reachedFlowNodes: number;
  stops: Record<string, number>;
  errors: Record<string, number>;
  /** The first message of each error type. */
  errorMessages: Record<string, string>;
}

export interface ErrorCause {
  /** Fully qualified Java class name of the exception. */
  type: string;
  message: string;
}

export class FluxnovaError extends Error {
  /** Engine or bridge error type, e.g. "ProcessEngineException" or "RequestError". */
  type: string;
  /** The engine's own message (the `message` property also contains the deepest cause). */
  engineMessage: string | null;
  /** The deepest cause, when the engine wrapped another exception. */
  cause?: ErrorCause;
  /** Every cause, outermost first. */
  causes: ErrorCause[];
}

export class ParseError extends FluxnovaError {
  problems: ParseProblem[];
  warnings: ParseProblem[];
}

export class Engine {
  /** Duration of the last call inside the engine, in milliseconds. */
  lastDurationMs: number;
  /** Time spent starting the engine (worker engines only). */
  startupMs?: number;
  request<T = unknown>(op: string, args?: object): Promise<T>;
  configure(options: EngineOptions): Promise<Required<EngineOptions>>;
  deploy(xml: string, options?: { name?: string }): Promise<DeployResult>;
  validate(xml: string, options?: { name?: string }): Promise<ValidationResult>;
  startProcess(key: string, variables?: Variables, options?: { businessKey?: string; definitionId?: string }): Promise<InstanceState>;
  getState(instanceId: string): Promise<InstanceState>;
  getActivities(instanceId: string): Promise<string[]>;
  getTasks(options?: { instanceId?: string }): Promise<TaskInfo[]>;
  completeTask(taskId: string, variables?: Variables): Promise<InstanceState>;
  getExternalTasks(options?: { topic?: string; instanceId?: string }): Promise<ExternalTaskInfo[]>;
  fetchExternalTasks(options?: { topic?: string; instanceId?: string }): Promise<ExternalTaskInfo[]>;
  completeExternalTask(externalTaskId: string, variables?: Variables, options?: { workerId?: string }): Promise<InstanceState>;
  correlateMessage(name: string, options?: { instanceId?: string; businessKey?: string; variables?: Variables }): Promise<InstanceState | Record<string, never>>;
  getClock(): Promise<ClockResult>;
  setClock(time: string | number | Date | null, options?: { executeDueJobs?: boolean; instanceId?: string }): Promise<ClockResult>;
  advanceClock(ms: number, options?: { executeDueJobs?: boolean; instanceId?: string }): Promise<ClockResult>;
  executeDueJobs(options?: { instanceId?: string }): Promise<ClockResult>;
  getHistory(instanceId: string): Promise<History>;
  /** Open incidents, of one instance or of all. */
  getIncidents(options?: { instanceId?: string }): Promise<IncidentInfo[]>;
  /** Jobs (timers, asynchronous continuations, failed jobs), of one instance or of all. */
  getJobs(options?: { instanceId?: string }): Promise<JobInfo[]>;
  deleteInstance(instanceId: string, reason?: string): Promise<InstanceState>;
  reset(): Promise<Record<string, never>>;
  batch(commands: Array<{ op: string; [key: string]: unknown }>, options?: { stopOnError?: boolean }): Promise<Envelope[]>;
  makeExecutable(xml: string): Promise<{ xml: string; variables: Variables; applied: Record<string, number> }>;
  explore(definitionId: string, options?: { cases?: number; variables?: Variables; maxSteps?: number }): Promise<ExploreResult>;
  close(): void;
}

/** Starts the engine in the current thread (one engine per JavaScript realm). */
export function createEngine(options?: LoadOptions): Promise<Engine>;

/** Starts an independent engine in a Web Worker (browser) or worker thread (Node). */
export function createWorkerEngine(options?: WorkerOptions): Promise<Engine>;
