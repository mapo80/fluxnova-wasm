# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
from __future__ import annotations

from pathlib import Path

import pytest

from fluxnova_wasm import create_engine
from fluxnova_wasm.cli import default_conformance_dir


@pytest.fixture(scope="session")
def conformance_dir() -> Path:
    return default_conformance_dir()


@pytest.fixture(scope="session")
def bpmn(conformance_dir: Path):
    def read(name: str) -> str:
        return (conformance_dir / "bpmn" / name).read_text(encoding="utf-8")
    return read


@pytest.fixture(scope="session")
def engine():
    """One engine for the tests that reset it themselves (starting an engine takes about two seconds)."""
    e = create_engine()
    yield e
    e.close()


@pytest.fixture()
def fresh(engine):
    engine.reset()
    engine.set_clock("2030-01-01T00:00:00Z")
    return engine
