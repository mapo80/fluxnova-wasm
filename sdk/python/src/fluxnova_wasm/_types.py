# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Result types. Field names are the protocol's (see sdk/spec/API.md); results are plain dictionaries."""

from __future__ import annotations

import sys
from typing import Any, Dict, List, Literal, Optional, Union

if sys.version_info >= (3, 11):
    from typing import NotRequired, TypedDict
else:  # pragma: no cover
    from typing_extensions import NotRequired, TypedDict

#: A process variable value. Objects and lists are not supported by the engine.
VariableValue = Union[str, int, float, bool, None]
Variables = Dict[str, VariableValue]
HistoryLevel = Literal["none", "activity", "audit", "full"]


class ErrorCause(TypedDict):
    type: str
    message: str


class ParseProblem(TypedDict):
    message: str
    line: int
    column: int
    elementId: Optional[str]
    elementIds: List[str]
    resource: Optional[str]


class ProcessDefinition(TypedDict):
    id: str
    key: str
    version: int
    name: Optional[str]


class DeployResult(TypedDict):
    deploymentId: str
    processDefinitions: List[ProcessDefinition]


class ValidationResult(TypedDict):
    valid: bool
    problems: List[ParseProblem]
    processDefinitions: NotRequired[List[ProcessDefinition]]


class TaskInfo(TypedDict):
    id: str
    key: str
    name: Optional[str]
    #: The task's documentation in the model.
    description: Optional[str]
    instanceId: str
    assignee: Optional[str]


class ExternalTaskInfo(TypedDict):
    id: str
    activityId: str
    topic: str
    instanceId: str


class MessageSubscription(TypedDict):
    name: str
    activityId: str


class TimerInfo(TypedDict):
    id: str
    dueDate: Optional[str]


class InstanceState(TypedDict):
    instanceId: str
    ended: bool
    activeActivityIds: List[str]
    tasks: List[TaskInfo]
    externalTasks: List[ExternalTaskInfo]
    messageSubscriptions: List[MessageSubscription]
    timers: List[TimerInfo]
    #: Gateways where a token waits for the other branches (one entry per waiting token, sorted); these tokens are
    #: not active, so they are not in activeActivityIds.
    waitingAtJoin: List[str]
    #: Ids of the open incidents of the instance (see Engine.get_incidents).
    incidentIds: List[str]


class ClockResult(TypedDict):
    time: str
    #: Jobs (timers, asynchronous continuations) executed by the call.
    executedJobs: int
    #: Job executions that failed in the call (the engine lowered their retries; see get_jobs and get_incidents).
    failedJobs: int


class IncidentInfo(TypedDict):
    id: str
    #: For example "failedJob".
    type: str
    activityId: Optional[str]
    failedActivityId: Optional[str]
    message: Optional[str]
    #: The failed job, for a "failedJob" incident.
    jobId: Optional[str]
    instanceId: Optional[str]
    time: Optional[str]


class JobInfo(TypedDict):
    id: str
    #: For example "timer-intermediate-transition" or "async-continuation".
    type: Optional[str]
    activityId: Optional[str]
    #: Retries left; 0 means the job no longer runs and has an incident.
    retries: int
    #: Message of the last failure.
    exceptionMessage: Optional[str]
    failedActivityId: Optional[str]
    dueDate: Optional[str]
    suspended: bool
    instanceId: Optional[str]


class HistoricActivity(TypedDict):
    activityId: str
    type: str
    name: Optional[str]
    startTime: Optional[str]
    endTime: Optional[str]
    canceled: bool


class History(TypedDict):
    instanceId: str
    state: Optional[str]
    activities: List[HistoricActivity]
    variables: Variables


class EngineOptions(TypedDict, total=False):
    history: HistoryLevel
    enforceHistoryTimeToLive: bool
    bpmnOnly: bool


class EnvelopeError(TypedDict, total=False):
    type: str
    message: str
    problems: List[ParseProblem]
    warnings: List[ParseProblem]
    cause: ErrorCause
    causes: List[ErrorCause]


class Envelope(TypedDict, total=False):
    ok: bool
    result: Any
    error: EnvelopeError
    durationMs: float


class MakeExecutableResult(TypedDict):
    xml: str
    variables: Variables
    applied: Dict[str, int]


class ExploreResult(TypedDict, total=False):
    cases: int
    actions: int
    elapsedMs: float
    flowNodes: int
    reachedFlowNodes: int
    stops: Dict[str, int]
    errors: Dict[str, int]
    #: The first message of each error type.
    errorMessages: Dict[str, str]


__all__ = [
    "VariableValue", "Variables", "HistoryLevel", "ErrorCause", "ParseProblem", "ProcessDefinition", "DeployResult",
    "ValidationResult", "TaskInfo", "ExternalTaskInfo", "MessageSubscription", "TimerInfo", "InstanceState",
    "ClockResult", "IncidentInfo", "JobInfo", "HistoricActivity", "History", "EngineOptions", "Envelope", "EnvelopeError",
    "MakeExecutableResult", "ExploreResult",
]
