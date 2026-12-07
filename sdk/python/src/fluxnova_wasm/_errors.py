# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Errors raised by the SDK.

Two kinds of failures reach the caller:

* :class:`FluxnovaError` -- the engine (or the bridge inside the WebAssembly module) refused an operation. ``type`` is
  the engine's exception type (for example ``"ProcessEngineException"``) or ``"RequestError"`` for a request the
  bridge rejected; ``cause`` is the deepest cause reported by the engine.
* :class:`ParseError` -- a BPMN document cannot be deployed; ``problems`` lists every parser problem with its line,
  column and element id.

Failures of the SDK itself (the module cannot be found, its checksum does not match, the JavaScript engine that runs
it fails) are :class:`FluxnovaError` with ``type`` ``"ModuleError"`` or ``"HostError"``.
"""

from __future__ import annotations

from typing import Any, List, Mapping, Optional

from ._types import ErrorCause, ParseProblem

__all__ = ["FluxnovaError", "ParseError", "error_from_envelope"]


class FluxnovaError(Exception):
    """An error reported by the engine, by the bridge, or by the SDK host."""

    #: Engine or bridge error type, e.g. ``"ProcessEngineException"``, ``"RequestError"``, ``"HostError"``.
    type: str
    #: The engine's own message, without the cause.
    engine_message: Optional[str]
    #: The deepest cause (``{"type": <fully qualified Java class>, "message": ...}``), when there is one.
    cause: Optional[ErrorCause]
    #: Every cause, outermost first.
    causes: List[ErrorCause]

    def __init__(self, error: Optional[Mapping[str, Any]] = None, *, type: Optional[str] = None,
                 message: Optional[str] = None) -> None:
        error = dict(error or {})
        if type is not None:
            error["type"] = type
        if message is not None:
            error["message"] = message
        cause = error.get("cause")
        # Engine messages such as "check the server logs" say nothing: the message includes the deepest cause.
        detail = ""
        if cause:
            simple = str(cause.get("type")).split(".")[-1]
            first_line = str(cause.get("message")).split("\n")[0]
            detail = f" (caused by {simple}: {first_line})"
        engine_message = error.get("message")
        super().__init__((engine_message if engine_message is not None else "fluxnova-wasm error") + detail)
        self.type = error.get("type") or "Error"
        self.engine_message = engine_message
        self.cause = cause or None
        self.causes = list(error.get("causes") or [])
        self.error = error

    @property
    def message(self) -> str:
        """The full message (the engine's message followed by the deepest cause)."""
        return str(self.args[0]) if self.args else ""

    def to_dict(self) -> dict:
        """The error as the protocol reports it (``type``, ``message``, ``cause``, ``causes``, ``problems``)."""
        return dict(self.error)

    def __repr__(self) -> str:
        return f"{self.__class__.__name__}(type={self.type!r}, message={self.message!r})"


class ParseError(FluxnovaError):
    """The BPMN document cannot be deployed. ``problems`` lists every parser problem."""

    problems: List[ParseProblem]
    warnings: List[ParseProblem]

    def __init__(self, error: Optional[Mapping[str, Any]] = None) -> None:
        super().__init__(error)
        self.problems = list((error or {}).get("problems") or [])
        self.warnings = list((error or {}).get("warnings") or [])

    def __str__(self) -> str:
        base = super().__str__()
        if not self.problems:
            return base
        lines = [base]
        for p in self.problems:
            where = f"{p.get('line')}:{p.get('column')}"
            element = f" [{p.get('elementId')}]" if p.get("elementId") else ""
            lines.append(f"  {where}{element} {p.get('message')}")
        return "\n".join(lines)


def error_from_envelope(error: Optional[Mapping[str, Any]]) -> FluxnovaError:
    """Builds the exception for the ``error`` member of a failed envelope."""
    if error and error.get("type") == "ParseError":
        return ParseError(error)
    return FluxnovaError(error)
