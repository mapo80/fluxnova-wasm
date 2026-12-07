#!/usr/bin/env python3
# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Fails when the Fluxnova suite in WebAssembly is worse than the recorded baseline.

Usage: suite_check.py <jvm.jsonl> <wasm.jsonl> <baseline.json>
baseline.json: {"minWasmPassed": n, "maxDifferences": m, "allowedDifferences": ["Class.method", ...],
                "maxExceptionDifferences": k, "allowedExceptionDifferences": ["Class.method", ...]}
A difference is a test with another outcome; an exception difference is a test with the same outcome whose engine
commands raised other exception types (the "thrown" field of the runner).
"""
import json
import sys


def load(path):
    rows, thrown = {}, {}
    for line in open(path, encoding="utf-8"):
        if line.startswith('{"class"'):
            r = json.loads(line)
            rows[(r["class"].split(".")[-1], r["method"])] = r["status"]
            thrown[(r["class"].split(".")[-1], r["method"])] = r.get("thrown") or ""
    return rows, thrown


(jvm, jvm_thrown), (wasm, wasm_thrown) = load(sys.argv[1]), load(sys.argv[2])
baseline = json.load(open(sys.argv[3], encoding="utf-8"))
passed = sum(1 for s in wasm.values() if s == "passed")
differences = sorted(f"{c}.{m}" for (c, m), s in jvm.items() if wasm.get((c, m)) != s)
unexpected = [d for d in differences if d not in baseline.get("allowedDifferences", [])]
exception_differences = sorted(f"{c}.{m}" for (c, m), s in jvm.items()
                               if wasm.get((c, m)) == s and jvm_thrown[(c, m)] != wasm_thrown.get((c, m), ""))
max_exception_differences = baseline.get("maxExceptionDifferences", 0)
print(f"suite_check: {passed} passed in WebAssembly (minimum {baseline['minWasmPassed']}), "
      f"{len(differences)} differences from the JVM (maximum {baseline['maxDifferences']})")
print(f"suite_check: {len(exception_differences)} tests with the same outcome raise other exception types "
      f"(maximum {max_exception_differences})")
for d in unexpected:
    print(f"suite_check: unexpected difference {d}")
for d in exception_differences:
    print(f"suite_check: other exception types in {d}: JVM {jvm_thrown[tuple(d.split('.', 1))] or '-'}, "
          f"WebAssembly {wasm_thrown.get(tuple(d.split('.', 1)), '') or '-'}")
unexpected_exceptions = [d for d in exception_differences if d not in baseline.get("allowedExceptionDifferences", [])]
for d in unexpected_exceptions:
    print(f"suite_check: unexpected exception difference {d}")
ok = (passed >= baseline["minWasmPassed"] and len(differences) <= baseline["maxDifferences"] and not unexpected
      and len(exception_differences) <= max_exception_differences and not unexpected_exceptions)
sys.exit(0 if ok else 1)
