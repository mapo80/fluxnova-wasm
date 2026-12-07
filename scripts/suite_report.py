#!/usr/bin/env python3
# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Compares the Fluxnova test suite results on the JVM and inside WebAssembly.

Usage: suite_report.py <jvm.jsonl> <wasm.jsonl> <output.md> <output.svg>
Input lines: {"class","method","status","millis","message","thrown"} and a final {"summary": ...}; "thrown" lists the
exception types that left engine commands during the test.
"""
import collections
import html
import json
import re
import sys

REASONS = [
    ("operating-system processes (shell task: no process API in WebAssembly)", re.compile(r"ShellTask|shell", re.I)),
    ("concurrency between threads (WebAssembly has one thread)", re.compile(r"Concurrent|one thread", re.I)),
    ("script engine (Groovy, Python, JavaScript, Ruby) not on the class path", re.compile(r"scripting engine|ScriptEngine|scriptEngine|ScriptTaskTest|NullValueException", re.I)),
    ("Spring not on the class path", re.compile(r"springframework", re.I)),
    ("JavaMail not on the class path", re.compile(r"javax/mail|javax\.mail|MailActivityBehavior", re.I)),
    ("test helper library hamcrest-junit not on the class path", re.compile(r"hamcrest/junit", re.I)),
    ("threads / job executor", re.compile(r"Thread|JobExecutor|thread", re.I)),
    ("reflection or class loading not available in the image", re.compile(r"reflect|ClassNotFound|NoClassDefFound|MissingReflectionRegistration|MissingResource|Unsupported", re.I)),
]


def load(path):
    rows = {}
    summary = None
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line.startswith("{"):
                    continue
                try:
                    r = json.loads(line)
                except ValueError:
                    continue
                if "summary" in r:
                    summary = r
                elif "class" in r:
                    rows[(r["class"], r["method"])] = r
    except FileNotFoundError:
        pass
    return rows, summary


def reason(message, where=""):
    for label, pattern in REASONS:
        if pattern.search((message or "") + " " + where):
            return label
    return "other (see build/suite/*.jsonl)"


def package(cls):
    parts = cls.split(".")
    i = parts.index("bpmn", 6) if "bpmn" in parts[6:] else 5
    return ".".join(parts[i + 1:-1]) or "(root)"


def counts(rows):
    c = collections.Counter(r["status"] for r in rows.values())
    return {k: c.get(k, 0) for k in ("passed", "failed", "skipped", "error")}


def strict_differences(jvm, wasm):
    """Tests with the same outcome on both sides whose engine commands raised other exception types."""
    out = []
    for k, r in sorted(jvm.items()):
        w = wasm.get(k)
        if w and w["status"] == r["status"] and (r.get("thrown") or "") != (w.get("thrown") or ""):
            out.append((k, r.get("thrown"), w.get("thrown")))
    return out


def bar_svg(jvm, wasm, path):
    labels = ["passed", "failed", "skipped", "error"]
    colors = {"passed": "#2e7d32", "failed": "#c62828", "skipped": "#9e9e9e", "error": "#ef6c00"}
    total = max(sum(jvm.values()), sum(wasm.values()), 1)
    width, bar_h, left = 760, 34, 130
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="170" font-family="sans-serif" font-size="13">',
             # An opaque background: without it the dark text disappears on a dark page (GitHub's dark theme).
             '<rect width="100%" height="100%" fill="white"/>',
             '<text x="10" y="22" font-size="15" font-weight="bold">Fluxnova engine test suite (BPMN packages): JVM vs WebAssembly</text>']
    for row, (name, data) in enumerate([("JVM", jvm), ("WebAssembly", wasm)]):
        y = 45 + row * (bar_h + 18)
        parts.append(f'<text x="10" y="{y + 22}">{name}</text>')
        x = left
        for label in labels:
            w = (width - left - 20) * data[label] / total
            if w > 0:
                parts.append(f'<rect x="{x:.1f}" y="{y}" width="{w:.1f}" height="{bar_h}" fill="{colors[label]}"><title>{label}: {data[label]}</title></rect>')
                if w > 34:
                    parts.append(f'<text x="{x + 4:.1f}" y="{y + 22}" fill="white">{data[label]}</text>')
            x += w
    lx = left
    for label in labels:
        parts.append(f'<rect x="{lx}" y="150" width="12" height="12" fill="{colors[label]}"/><text x="{lx + 16}" y="161">{label}</text>')
        lx += 110
    parts.append("</svg>")
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(parts) + "\n")


def main(jvm_path, wasm_path, md_path, svg_path):
    jvm, jvm_summary = load(jvm_path)
    wasm, wasm_summary = load(wasm_path)
    cj, cw = counts(jvm), counts(wasm)
    same = sum(1 for k, r in jvm.items() if k in wasm and wasm[k]["status"] == r["status"])
    strict = strict_differences(jvm, wasm)
    same_strict = same - len(strict)
    with_exceptions = sum(1 for k, r in jvm.items() if r["status"] == "passed" and r.get("thrown"))
    regressions = [(k, wasm.get(k)) for k, r in jvm.items() if r["status"] == "passed" and (k not in wasm or wasm[k]["status"] != "passed")]
    improvements = [k for k, r in jvm.items() if r["status"] != "passed" and k in wasm and wasm[k]["status"] == "passed"]
    jvm_fail_reasons = collections.Counter(reason(r["message"], f"{r['class']}.{r['method']}") for r in jvm.values() if r["status"] in ("failed", "error"))
    regression_reasons = collections.Counter(reason((w or {}).get("message") or "not run", f"{k[0]}.{k[1]}") for k, w in regressions)
    by_pkg = collections.defaultdict(lambda: [0, 0, 0])
    for k, r in jvm.items():
        p = package(k[0])
        by_pkg[p][0] += 1
        by_pkg[p][1] += r["status"] == "passed"
        by_pkg[p][2] += k in wasm and wasm[k]["status"] == "passed"
    out = []
    out.append("# Fluxnova test suite on WebAssembly\n")
    out.append("Generated by `scripts/build-suite.sh` (`scripts/suite_report.py`). Source of the tests: the published "
               "`fluxnova-engine-3.1.1-tests.jar`, every test class of the package `org.finos.fluxnova.bpm.engine.test.bpmn`, "
               "run unmodified by `suite/SuiteRunner` with the same class path on both sides.\n")
    out.append("WebAssembly has a single thread. In the WebAssembly image the suite helper "
               "`ProcessEngineTestRule.waitForJobExecutorToProcessAllJobs` runs the due jobs on the calling thread "
               "(the engine's own `ManagementService.executeJob`, with the same failure handling), and starting the real "
               "job executor fails fast; see `suite/src/substitutions`. The engine itself is not modified.\n")
    out.append("![results](img/suite-results.svg)\n")
    out.append("| | JVM | WebAssembly (Node) |")
    out.append("|---|---:|---:|")
    out.append(f"| tests | {sum(cj.values())} | {sum(cw.values())} |")
    for k in ("passed", "failed", "skipped", "error"):
        out.append(f"| {k} | {cj[k]} | {cw[k]} |")
    if jvm_summary and wasm_summary:
        out.append(f"| run time | {jvm_summary.get('elapsedMs', 0) / 1000:.0f} s | {wasm_summary.get('elapsedMs', 0) / 1000:.0f} s |")
    out.append("")
    out.append(f"- Same outcome on both: **{same} of {len(jvm)}** tests.")
    out.append(f"- Same outcome and the same exception types raised by the engine: **{same_strict} of {len(jvm)}** "
               f"({len(strict)} tests with the same outcome raise other exception types in WebAssembly; "
               f"{with_exceptions} tests passing on the JVM see at least one engine exception).")
    out.append(f"- Passing on the JVM but not in WebAssembly: **{len(regressions)}**.")
    out.append(f"- Passing in WebAssembly but not on the JVM: {len(improvements)}.\n")
    out.append("## Why tests fail on the JVM too (environment of this runner)\n")
    out.append("The runner uses the engine's own run-time class path, without optional integrations. These failures are "
               "identical on both sides and are not WebAssembly limitations:\n")
    out.append("| reason | tests |")
    out.append("|---|---:|")
    for k, v in jvm_fail_reasons.most_common():
        out.append(f"| {k} | {v} |")
    out.append("")
    out.append("## Passing on the JVM, not in WebAssembly\n")
    if regressions:
        out.append("| reason | tests |")
        out.append("|---|---:|")
        for k, v in regression_reasons.most_common():
            out.append(f"| {k} | {v} |")
        out.append("")
        out.append("<details><summary>List</summary>\n")
        for (cls, method), w in sorted(regressions):
            msg = ((w or {}).get("message") or "not run").replace("|", "\\|")[:160]
            out.append(f"- `{cls.split('.')[-1]}.{method}`: {html.escape(msg)}")
        out.append("\n</details>\n")
    else:
        out.append("None.\n")
    out.append("## Same outcome, other exception types\n")
    out.append("A command interceptor records the type of every exception that leaves an engine command during a test "
               "(what a test expecting an exception receives). Tests with the same outcome on both sides are compared "
               "on that sequence too.\n")
    if strict:
        for (cls, method), a, b in strict:
            out.append(f"- `{cls.split('.')[-1]}.{method}`: JVM `{a or '-'}`, WebAssembly `{b or '-'}`")
        out.append("")
    else:
        out.append("None.\n")
    out.append("## By package\n")
    out.append("| package | tests | passed on JVM | passed in WebAssembly |")
    out.append("|---|---:|---:|---:|")
    for p in sorted(by_pkg):
        t, a, b = by_pkg[p]
        out.append(f"| `{p}` | {t} | {a} | {b} |")
    with open(md_path, "w", encoding="utf-8") as f:
        f.write("\n".join(out) + "\n")
    bar_svg(cj, cw, svg_path)
    print(f"suite_report: JVM {cj}, WebAssembly {cw}, same outcome {same}/{len(jvm)}, "
          f"same outcome and exception types {same_strict}/{len(jvm)}", file=sys.stderr)


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit("usage: suite_report.py <jvm.jsonl> <wasm.jsonl> <output.md> <output.svg>")
    main(*sys.argv[1:])
