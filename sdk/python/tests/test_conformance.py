# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""The shared conformance scenarios (sdk/spec/conformance): same traces as the engine on a JVM."""
from __future__ import annotations

import pytest

from fluxnova_wasm._conformance import load_scenarios, run_scenario

pytestmark = pytest.mark.engine


def _scenarios():
    from fluxnova_wasm.cli import default_conformance_dir
    return [s for _, s in load_scenarios(default_conformance_dir())]


@pytest.mark.parametrize("scenario", _scenarios(), ids=lambda s: s["id"])
def test_scenario(engine, conformance_dir, scenario):
    result = run_scenario(engine, conformance_dir, scenario, engine.module.version)
    if result.outcome == "expected-failure":
        pytest.xfail(result.note or "known defect of this module version")
    assert result.error is None, result.error
    assert result.differences == []
