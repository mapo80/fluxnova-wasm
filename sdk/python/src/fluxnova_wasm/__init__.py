# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""fluxnova-wasm for Python: the Fluxnova BPMN engine compiled to WebAssembly, without a JVM and without Node.js.

    from fluxnova_wasm import create_engine

    with create_engine() as engine:
        engine.deploy(xml)
        state = engine.start_process("order", {"amount": 1500})
"""

from ._engine import AsyncEngine, Engine, create_async_engine, create_engine
from ._errors import FluxnovaError, ParseError
from ._module import ModuleFiles, locate as locate_module
from ._types import (ClockResult, DeployResult, EngineOptions, Envelope, ErrorCause, ExploreResult, ExternalTaskInfo,
                     HistoricActivity, History, IncidentInfo, InstanceState, JobInfo, MakeExecutableResult,
                     MessageSubscription, ParseProblem, ProcessDefinition, TaskInfo, TimerInfo, ValidationResult,
                     VariableValue, Variables)
from ._version import API_VERSION, __version__

__all__ = [
    "create_engine", "create_async_engine", "Engine", "AsyncEngine", "FluxnovaError", "ParseError", "ModuleFiles",
    "locate_module", "ClockResult", "DeployResult", "EngineOptions", "Envelope", "ErrorCause", "ExploreResult",
    "ExternalTaskInfo", "HistoricActivity", "History", "IncidentInfo", "InstanceState", "JobInfo",
    "MakeExecutableResult", "MessageSubscription", "ParseProblem", "ProcessDefinition", "TaskInfo", "TimerInfo",
    "ValidationResult", "VariableValue", "Variables", "API_VERSION", "__version__",
]
