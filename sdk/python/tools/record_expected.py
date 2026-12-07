# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Records the expected traces of the conformance scenarios on the engine running on a JVM.

The JVM runs the same bridge as the WebAssembly module (``io.github.mapo80.fluxnovawasm.Cli stdio``, one JSON request
per line); the scenarios are executed by this SDK's runner, so the expected trace is what the engine reports on the JVM.

    python tools/record_expected.py --classpath "build/fluxnova-wasm-host.jar:build/lib/*" ../spec/conformance
    python tools/record_expected.py --classpath ... --check ../spec/conformance   # compare instead of writing

Requires Java 21 or later and the host classes of a build (scripts/build.sh writes them to build/).
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

from fluxnova_wasm._conformance import load_scenarios, run_scenario, trace_differences
from fluxnova_wasm._engine import Engine
from fluxnova_wasm._errors import FluxnovaError


class JvmHost:
    """The bridge on a JVM, one JSON request per line on stdin, one envelope per line on stdout."""

    name = "jvm"

    def __init__(self, classpath: str, java: str = "java") -> None:
        self.proc = subprocess.Popen([java, "-cp", classpath, "io.github.mapo80.fluxnovawasm.Cli", "stdio"],
                                     stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                     text=True, encoding="utf-8", bufsize=1)
        line = self.proc.stdout.readline()
        if not line.startswith('{"ready"'):
            raise FluxnovaError(type="HostError", message=f"the JVM bridge did not start: {line!r}")
        self.startup_ms = 0.0

    def call(self, request_json: str) -> str:
        self.proc.stdin.write(request_json + "\n")
        self.proc.stdin.flush()
        return self.proc.stdout.readline()

    def logs(self):
        return []

    def close(self) -> None:
        self.proc.kill()


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("conformance_dir", type=Path)
    ap.add_argument("--classpath", required=True)
    ap.add_argument("--java", default="java")
    ap.add_argument("--check", action="store_true", help="compare with the stored traces instead of writing them")
    args = ap.parse_args()
    engine = Engine(JvmHost(args.classpath, args.java), module=None)
    status = 0
    try:
        for path, scenario in load_scenarios(args.conformance_dir):
            result = run_scenario(engine, args.conformance_dir, {**scenario, "expected": scenario.get("expected", [])})
            if result.error:
                print(f"ERROR {scenario['id']}: {result.error}")
                status = 1
                continue
            if args.check:
                diffs = trace_differences(scenario.get("expected", []), result.trace)
                print(("ok   " if not diffs else "DIFF ") + scenario["id"])
                for d in diffs:
                    print("     " + d)
                status |= bool(diffs)
            else:
                scenario["expected"] = result.trace
                path.write_text(json.dumps(scenario, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
                print(f"recorded {scenario['id']} ({len(result.trace)} records)")
    finally:
        engine.close()
    return status


if __name__ == "__main__":
    sys.exit(main())
