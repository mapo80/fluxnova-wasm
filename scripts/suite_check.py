#!/usr/bin/env python3
# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Fails when the Fluxnova suite in WebAssembly is worse than the recorded baseline.

Usage: suite_check.py <jvm.jsonl> <wasm.jsonl> <baseline.json>
baseline.json: {"minWasmPassed": n, "maxDifferences": m, "allowedDifferences": ["Class.method", ...]}
"""
import json
import sys


def load(path):
    rows = {}
    for line in open(path, encoding="utf-8"):
        if line.startswith('{"class"'):
            r = json.loads(line)
            rows[(r["class"].split(".")[-1], r["method"])] = r["status"]
    return rows


jvm, wasm = load(sys.argv[1]), load(sys.argv[2])
baseline = json.load(open(sys.argv[3], encoding="utf-8"))
passed = sum(1 for s in wasm.values() if s == "passed")
differences = sorted(f"{c}.{m}" for (c, m), s in jvm.items() if wasm.get((c, m)) != s)
unexpected = [d for d in differences if d not in baseline.get("allowedDifferences", [])]
print(f"suite_check: {passed} passed in WebAssembly (minimum {baseline['minWasmPassed']}), "
      f"{len(differences)} differences from the JVM (maximum {baseline['maxDifferences']})")
for d in unexpected:
    print(f"suite_check: unexpected difference {d}")
ok = passed >= baseline["minWasmPassed"] and len(differences) <= baseline["maxDifferences"] and not unexpected
sys.exit(0 if ok else 1)
