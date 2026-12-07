#!/usr/bin/env python3
# Copyright 2026 The fluxnova-wasm authors. Licensed under the Apache License, Version 2.0.
"""Merges reachability metadata recorded by the tracing agent with the hand-written additions.

Usage: merge_metadata.py <recorded.json> <additions.json> [<more additions.json> ...] <output.json>

The additions cover what the agent cannot see on the JVM but the WebAssembly image needs:
  - fields read by AtomicXFieldUpdater.newUpdater (on HotSpot these are found by the JIT, not by reflection);
  - H2 resources that prepare_h2.py moves out of data.zip.
Entries are merged by type; lists are unioned; the output is sorted so diffs stay readable.
"""
import json
import sys


def key(entry):
    t = entry.get("type")
    return t if isinstance(t, str) else json.dumps(t, sort_keys=True)


def main(recorded_path, *rest):
    *addition_paths, output_path = rest
    recorded = json.load(open(recorded_path, encoding="utf-8"))
    additions = {"reflection": [], "resources": []}
    for path in addition_paths:
        a = json.load(open(path, encoding="utf-8"))
        additions["reflection"] += a.get("reflection", [])
        additions["resources"] += a.get("resources", [])
    by_type = {key(e): e for e in recorded.get("reflection", [])}
    for extra in additions["reflection"]:
        k = key(extra)
        if k not in by_type:
            by_type[k] = extra
            continue
        entry = by_type[k]
        for name, value in extra.items():
            if name == "type":
                continue
            if isinstance(value, list):
                have = entry.setdefault(name, [])
                for item in value:
                    if item not in have:
                        have.append(item)
            else:
                entry[name] = value
    resources = list(recorded.get("resources", []))
    for r in additions.get("resources", []):
        if r not in resources:
            resources.append(r)
    out = dict(recorded)
    out["reflection"] = sorted(by_type.values(), key=key)
    out["resources"] = sorted(resources, key=lambda r: json.dumps(r, sort_keys=True))
    with open(output_path, "w", encoding="utf-8") as f:
        json.dump(out, f, indent=2, sort_keys=False)
        f.write("\n")
    print(f"merge_metadata: {len(out['reflection'])} reflection entries, {len(out['resources'])} resource entries", file=sys.stderr)


if __name__ == "__main__":
    if len(sys.argv) < 4:
        sys.exit("usage: merge_metadata.py <recorded.json> <additions.json> [...] <output.json>")
    main(*sys.argv[1:])
