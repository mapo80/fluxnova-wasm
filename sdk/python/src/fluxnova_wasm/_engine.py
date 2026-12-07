# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""The engine API: one method per operation of the protocol (sdk/spec/API.md), synchronous and asynchronous."""

from __future__ import annotations

import asyncio
import json
import os
import threading
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Union

from ._errors import FluxnovaError, error_from_envelope
from ._module import ModuleFiles, locate
from ._types import (ClockResult, DeployResult, EngineOptions, Envelope, ExploreResult, ExternalTaskInfo, History,
                     HistoryLevel, IncidentInfo, InstanceState, JobInfo, MakeExecutableResult, TaskInfo,
                     ValidationResult, Variables)

ClockTime = Union[str, int, float, datetime, None]
Duration = Union[int, float, timedelta]

__all__ = ["Engine", "AsyncEngine", "create_engine", "create_async_engine"]


def _drop_none(args: Mapping[str, Any]) -> Dict[str, Any]:
    return {k: v for k, v in args.items() if v is not None}


def _encode(request: Mapping[str, Any]) -> str:
    try:
        return json.dumps(request, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    except (TypeError, ValueError) as e:
        raise FluxnovaError(type="RequestError", message=f"the request cannot be encoded as JSON: {e}") from e


def _clock_time(time: ClockTime) -> Union[str, int, float, None]:
    if isinstance(time, datetime):
        if time.tzinfo is None:
            raise FluxnovaError(type="RequestError", message="set_clock needs a timezone-aware datetime")
        return time.astimezone(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    return time


def _duration_ms(ms: Duration) -> Union[int, float]:
    if isinstance(ms, timedelta):
        return int(round(ms.total_seconds() * 1000))
    return ms


class Engine:
    """A Fluxnova engine running in WebAssembly. Create it with :func:`create_engine`.

    Every method sends one request to the engine and returns the operation's result, or raises
    :class:`~fluxnova_wasm.FluxnovaError` (:class:`~fluxnova_wasm.ParseError` for models that cannot be deployed).
    One engine handles one call at a time; calls from several threads are serialized.
    """

    def __init__(self, host: Any, module: ModuleFiles) -> None:
        self._host = host
        self.module = module
        #: Time spent inside the engine by the last call, in milliseconds.
        self.last_duration_ms: float = 0.0
        #: Time spent starting the engine (module load, compilation, engine build), in milliseconds.
        self.startup_ms: float = float(getattr(host, "startup_ms", 0.0))
        self._closed = False

    # -- low level -------------------------------------------------------------------------------------------------

    def call_raw(self, request: Mapping[str, Any]) -> Envelope:
        """Sends a request object and returns the envelope ``{ok, result | error, durationMs}`` without raising."""
        envelope = json.loads(self._host.call(_encode(request)))
        self.last_duration_ms = float(envelope.get("durationMs") or 0.0)
        return envelope

    def request(self, op: str, args: Optional[Mapping[str, Any]] = None) -> Any:
        """Sends ``{"op": op, **args}`` and returns its result (every bridge operation is reachable this way)."""
        request = {"op": op}
        if args:
            request.update(args)
        envelope = self.call_raw(request)
        if not envelope.get("ok"):
            raise error_from_envelope(envelope.get("error"))
        return envelope.get("result")

    # -- engine ----------------------------------------------------------------------------------------------------

    def configure(self, *, history: Optional[HistoryLevel] = None, enforce_history_time_to_live: Optional[bool] = None,
                  bpmn_only: Optional[bool] = None) -> EngineOptions:
        """Rebuilds the engine with other options; drops every deployment and instance, like :meth:`reset`."""
        return self.request("configure", _drop_none({"history": history,
                                                     "enforceHistoryTimeToLive": enforce_history_time_to_live,
                                                     "bpmnOnly": bpmn_only}))

    def reset(self) -> Dict[str, Any]:
        """Drops every deployment, instance and history entry and starts from a fresh engine."""
        return self.request("reset")

    # -- deployment ------------------------------------------------------------------------------------------------

    def deploy(self, xml: str, *, name: str = "process.bpmn") -> DeployResult:
        """Deploys a BPMN 2.0 document. Raises ParseError when the engine refuses it."""
        return self.request("deploy", {"xml": xml, "name": name})

    def validate(self, xml: str, *, name: str = "process.bpmn") -> ValidationResult:
        """Checks whether a document deploys, without keeping it. Never raises for parser problems."""
        return self.request("validate", {"xml": xml, "name": name})

    # -- instances -------------------------------------------------------------------------------------------------

    def start_process(self, key: Optional[str] = None, variables: Optional[Variables] = None, *,
                      business_key: Optional[str] = None, definition_id: Optional[str] = None) -> InstanceState:
        """Starts an instance of the latest version of ``key`` (or of ``definition_id``)."""
        return self.request("startProcess", _drop_none({"key": key, "variables": variables if variables is not None else {},
                                                        "businessKey": business_key, "definitionId": definition_id}))

    def get_state(self, instance_id: str) -> InstanceState:
        """Active activities, open tasks, external tasks, message subscriptions and timers of an instance."""
        return self.request("getState", {"instanceId": instance_id})

    def get_activities(self, instance_id: str) -> List[str]:
        """Sorted ids of the activities an instance is waiting in."""
        return self.get_state(instance_id)["activeActivityIds"]

    def delete_instance(self, instance_id: str, reason: Optional[str] = None) -> InstanceState:
        return self.request("deleteInstance", _drop_none({"instanceId": instance_id, "reason": reason}))

    def get_history(self, instance_id: str) -> History:
        """Activities in the order they happened, and the variables of the instance."""
        return self.request("getHistory", {"instanceId": instance_id})

    # -- tasks -----------------------------------------------------------------------------------------------------

    def get_tasks(self, instance_id: Optional[str] = None) -> List[TaskInfo]:
        return self.request("getTasks", _drop_none({"instanceId": instance_id}))["tasks"]

    def complete_task(self, task_id: str, variables: Optional[Variables] = None) -> InstanceState:
        return self.request("completeTask", {"taskId": task_id, "variables": variables if variables is not None else {}})

    def get_external_tasks(self, *, topic: Optional[str] = None, instance_id: Optional[str] = None) -> List[ExternalTaskInfo]:
        return self.request("getExternalTasks", _drop_none({"topic": topic, "instanceId": instance_id}))["externalTasks"]

    def fetch_external_tasks(self, *, topic: Optional[str] = None, instance_id: Optional[str] = None) -> List[ExternalTaskInfo]:
        """Alias of :meth:`get_external_tasks`, named after the external task pattern."""
        return self.get_external_tasks(topic=topic, instance_id=instance_id)

    def complete_external_task(self, external_task_id: str, variables: Optional[Variables] = None, *,
                               worker_id: Optional[str] = None) -> InstanceState:
        return self.request("completeExternalTask", _drop_none({"externalTaskId": external_task_id,
                                                                "variables": variables if variables is not None else {},
                                                                "workerId": worker_id}))

    # -- messages --------------------------------------------------------------------------------------------------

    def correlate_message(self, name: str, *, instance_id: Optional[str] = None, business_key: Optional[str] = None,
                          variables: Optional[Variables] = None) -> Union[InstanceState, Dict[str, Any]]:
        return self.request("correlateMessage", _drop_none({"name": name, "instanceId": instance_id,
                                                            "businessKey": business_key,
                                                            "variables": variables if variables is not None else {}}))

    # -- clock and jobs --------------------------------------------------------------------------------------------

    def get_clock(self) -> ClockResult:
        return self.request("getClock")

    def set_clock(self, time: ClockTime, *, execute_due_jobs: bool = True, instance_id: Optional[str] = None) -> ClockResult:
        """Sets the engine clock (ISO-8601 string, aware datetime, epoch milliseconds; None = real time)."""
        args = {"time": _clock_time(time), "executeDueJobs": execute_due_jobs}
        if instance_id is not None:
            args["instanceId"] = instance_id
        return self.request("setClock", args)

    def advance_clock(self, ms: Duration, *, execute_due_jobs: bool = True, instance_id: Optional[str] = None) -> ClockResult:
        """Moves the clock forward (milliseconds or timedelta) and runs the jobs that became due."""
        return self.request("advanceClock", _drop_none({"ms": _duration_ms(ms), "executeDueJobs": execute_due_jobs,
                                                        "instanceId": instance_id}))

    def execute_due_jobs(self, instance_id: Optional[str] = None) -> ClockResult:
        """Runs every job that is due now (there is no background job executor). A failing job does not raise: the
        engine lowers its retries (an incident is opened when none are left) and ``failedJobs`` counts the failures."""
        return self.request("executeDueJobs", _drop_none({"instanceId": instance_id}))

    def get_jobs(self, instance_id: Optional[str] = None) -> List[JobInfo]:
        """Jobs (timers, asynchronous continuations, failed jobs), of one instance or of all."""
        return self.request("getJobs", _drop_none({"instanceId": instance_id}))["jobs"]

    def get_incidents(self, instance_id: Optional[str] = None) -> List[IncidentInfo]:
        """Open incidents (a job without retries left, for example), of one instance or of all."""
        return self.request("getIncidents", _drop_none({"instanceId": instance_id}))["incidents"]

    # -- many operations -------------------------------------------------------------------------------------------

    def batch(self, commands: Sequence[Mapping[str, Any]], *, stop_on_error: bool = True) -> List[Envelope]:
        """Runs several requests in one call; returns one envelope per command run."""
        return self.request("batch", {"commands": list(commands), "stopOnError": stop_on_error})["results"]

    # -- simulation helpers ----------------------------------------------------------------------------------------

    def make_executable(self, xml: str) -> MakeExecutableResult:
        """Turns a draft into an executable model and proposes variable values read from its conditions."""
        return self.request("makeExecutable", {"xml": xml})

    def explore(self, definition_id: str, *, cases: int = 10, variables: Optional[Variables] = None,
                max_steps: int = 400) -> ExploreResult:
        """Drives ``cases`` instances automatically, spreading them over the conditional branches."""
        return self.request("explore", {"definitionId": definition_id, "cases": cases,
                                        "variables": variables if variables is not None else {}, "maxSteps": max_steps})

    # -- lifecycle -------------------------------------------------------------------------------------------------

    def logs(self) -> List[str]:
        """The last lines the engine printed (Java standard output and error)."""
        return self._host.logs()

    @property
    def closed(self) -> bool:
        return self._closed

    def close(self) -> None:
        """Releases the engine and its memory. Further calls raise FluxnovaError(type="EngineClosed")."""
        if not self._closed:
            self._closed = True
            self._host.close()

    def __enter__(self) -> "Engine":
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()


def _make_host(files: ModuleFiles, host: Optional[str]) -> Any:
    name = (host or os.environ.get("FLUXNOVA_WASM_HOST") or "v8").lower()
    if name == "v8":
        from ._v8host import V8Host
        return V8Host(files)
    raise FluxnovaError(type="HostError", message=f"unknown host {name!r} (available: v8)")


def create_engine(*, history: Optional[HistoryLevel] = None, enforce_history_time_to_live: Optional[bool] = None,
                  bpmn_only: Optional[bool] = None, module_dir: Union[str, "os.PathLike[str]", None] = None,
                  host: Optional[str] = None) -> Engine:
    """Starts an independent engine. Each call creates a new engine with its own memory.

    ``history`` ("none" | "activity" | "audit" | "full", default "full"), ``enforce_history_time_to_live`` (default
    True, like the engine) and ``bpmn_only`` configure the engine; ``module_dir`` points to another build of the module.
    """
    files = locate(module_dir)
    engine = Engine(_make_host(files, host), files)
    if history is not None or enforce_history_time_to_live is not None or bpmn_only is not None:
        try:
            engine.configure(history=history, enforce_history_time_to_live=enforce_history_time_to_live,
                             bpmn_only=bpmn_only)
        except BaseException:
            engine.close()
            raise
    return engine


class AsyncEngine:
    """The asynchronous API: the same methods as :class:`Engine`, as coroutines.

    Each engine runs its calls in its own worker thread, so the event loop is never blocked. Calls to one engine are
    executed one after another in the order they were made.
    """

    def __init__(self, engine: Engine, executor: ThreadPoolExecutor) -> None:
        self._engine = engine
        self._executor = executor

    @property
    def engine(self) -> Engine:
        """The underlying synchronous engine (do not use it from the event loop thread)."""
        return self._engine

    @property
    def last_duration_ms(self) -> float:
        return self._engine.last_duration_ms

    @property
    def startup_ms(self) -> float:
        return self._engine.startup_ms

    @property
    def module(self) -> ModuleFiles:
        return self._engine.module

    async def _run(self, fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
        loop = asyncio.get_running_loop()
        return await loop.run_in_executor(self._executor, lambda: fn(*args, **kwargs))

    async def call_raw(self, request: Mapping[str, Any]) -> Envelope:
        return await self._run(self._engine.call_raw, request)

    async def request(self, op: str, args: Optional[Mapping[str, Any]] = None) -> Any:
        return await self._run(self._engine.request, op, args)

    async def configure(self, *, history: Optional[HistoryLevel] = None,
                        enforce_history_time_to_live: Optional[bool] = None,
                        bpmn_only: Optional[bool] = None) -> EngineOptions:
        return await self._run(self._engine.configure, history=history,
                               enforce_history_time_to_live=enforce_history_time_to_live, bpmn_only=bpmn_only)

    async def reset(self) -> Dict[str, Any]:
        return await self._run(self._engine.reset)

    async def deploy(self, xml: str, *, name: str = "process.bpmn") -> DeployResult:
        return await self._run(self._engine.deploy, xml, name=name)

    async def validate(self, xml: str, *, name: str = "process.bpmn") -> ValidationResult:
        return await self._run(self._engine.validate, xml, name=name)

    async def start_process(self, key: Optional[str] = None, variables: Optional[Variables] = None, *,
                            business_key: Optional[str] = None, definition_id: Optional[str] = None) -> InstanceState:
        return await self._run(self._engine.start_process, key, variables, business_key=business_key,
                               definition_id=definition_id)

    async def get_state(self, instance_id: str) -> InstanceState:
        return await self._run(self._engine.get_state, instance_id)

    async def get_activities(self, instance_id: str) -> List[str]:
        return await self._run(self._engine.get_activities, instance_id)

    async def delete_instance(self, instance_id: str, reason: Optional[str] = None) -> InstanceState:
        return await self._run(self._engine.delete_instance, instance_id, reason)

    async def get_history(self, instance_id: str) -> History:
        return await self._run(self._engine.get_history, instance_id)

    async def get_tasks(self, instance_id: Optional[str] = None) -> List[TaskInfo]:
        return await self._run(self._engine.get_tasks, instance_id)

    async def complete_task(self, task_id: str, variables: Optional[Variables] = None) -> InstanceState:
        return await self._run(self._engine.complete_task, task_id, variables)

    async def get_external_tasks(self, *, topic: Optional[str] = None,
                                 instance_id: Optional[str] = None) -> List[ExternalTaskInfo]:
        return await self._run(self._engine.get_external_tasks, topic=topic, instance_id=instance_id)

    async def fetch_external_tasks(self, *, topic: Optional[str] = None,
                                   instance_id: Optional[str] = None) -> List[ExternalTaskInfo]:
        return await self._run(self._engine.fetch_external_tasks, topic=topic, instance_id=instance_id)

    async def complete_external_task(self, external_task_id: str, variables: Optional[Variables] = None, *,
                                     worker_id: Optional[str] = None) -> InstanceState:
        return await self._run(self._engine.complete_external_task, external_task_id, variables, worker_id=worker_id)

    async def correlate_message(self, name: str, *, instance_id: Optional[str] = None,
                                business_key: Optional[str] = None,
                                variables: Optional[Variables] = None) -> Union[InstanceState, Dict[str, Any]]:
        return await self._run(self._engine.correlate_message, name, instance_id=instance_id,
                               business_key=business_key, variables=variables)

    async def get_clock(self) -> ClockResult:
        return await self._run(self._engine.get_clock)

    async def set_clock(self, time: ClockTime, *, execute_due_jobs: bool = True,
                        instance_id: Optional[str] = None) -> ClockResult:
        return await self._run(self._engine.set_clock, time, execute_due_jobs=execute_due_jobs, instance_id=instance_id)

    async def advance_clock(self, ms: Duration, *, execute_due_jobs: bool = True,
                            instance_id: Optional[str] = None) -> ClockResult:
        return await self._run(self._engine.advance_clock, ms, execute_due_jobs=execute_due_jobs,
                               instance_id=instance_id)

    async def execute_due_jobs(self, instance_id: Optional[str] = None) -> ClockResult:
        return await self._run(self._engine.execute_due_jobs, instance_id)

    async def get_jobs(self, instance_id: Optional[str] = None) -> List[JobInfo]:
        return await self._run(self._engine.get_jobs, instance_id)

    async def get_incidents(self, instance_id: Optional[str] = None) -> List[IncidentInfo]:
        return await self._run(self._engine.get_incidents, instance_id)

    async def batch(self, commands: Sequence[Mapping[str, Any]], *, stop_on_error: bool = True) -> List[Envelope]:
        return await self._run(self._engine.batch, commands, stop_on_error=stop_on_error)

    async def make_executable(self, xml: str) -> MakeExecutableResult:
        return await self._run(self._engine.make_executable, xml)

    async def explore(self, definition_id: str, *, cases: int = 10, variables: Optional[Variables] = None,
                      max_steps: int = 400) -> ExploreResult:
        return await self._run(self._engine.explore, definition_id, cases=cases, variables=variables,
                               max_steps=max_steps)

    async def logs(self) -> List[str]:
        return await self._run(self._engine.logs)

    @property
    def closed(self) -> bool:
        return self._engine.closed

    async def close(self) -> None:
        await self._run(self._engine.close)
        self._executor.shutdown(wait=False)

    async def __aenter__(self) -> "AsyncEngine":
        return self

    async def __aexit__(self, *exc: Any) -> None:
        await self.close()


async def create_async_engine(**options: Any) -> AsyncEngine:
    """Starts an engine without blocking the event loop. Accepts the options of :func:`create_engine`."""
    executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="fluxnova-engine")
    loop = asyncio.get_running_loop()
    try:
        engine = await loop.run_in_executor(executor, lambda: create_engine(**options))
    except BaseException:
        executor.shutdown(wait=False)
        raise
    return AsyncEngine(engine, executor)
