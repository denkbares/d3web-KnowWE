#!/usr/bin/env python3
"""Compares the parsed runs per query (matched by page title + query text, section ids differ per run).

usage: compare.py <results.json> [top]
"""
import json
import sys

runs = json.load(open(sys.argv[1]))
top = int(sys.argv[2]) if len(sys.argv) > 2 else 25
labels = [r["ruleset_label"] for r in runs]


def key(q):
    return q["title"] + "|" + q["query"]


table = {}
for i, r in enumerate(runs):
    for q in r["queries"].values():
        table.setdefault(key(q), [None] * len(runs))[i] = q

print("== startup / compile")
for r in runs:
    print(f"{r['ruleset_label']:22} running {r.get('running_s')!s:>7}s  sessions {r.get('session_tasks', {}).get('s')!s:>7}s  "
          f"seq pass {r['summary'].get('sequential', {}).get('pass_s')!s:>8}s  par pass {r['summary'].get('parallel', {}).get('pass_s')!s:>8}s  "
          f"failed {[v['failed'] for v in r['summary'].values()]}")

print("\n== row differences (sequential rows)")
diffs = 0
for k, qs in table.items():
    rows = [q.get("sequential", {}).get("rows", q.get("sequential", {}).get("error", "ERR")[:30]) if q else "-" for q in qs]
    if len(set(map(str, rows))) > 1:
        diffs += 1
        print(f"  {rows}  {k[:150]}")
print(f"  {diffs} of {len(table)} queries differ")

print(f"\n== slowest {top} (sequential median ms per run)")
order = sorted(table.items(), key=lambda kv: -max((q or {}).get("sequential", {}).get("median", 0) for q in kv[1]))
print("  " + " | ".join(f"{l[:14]:>14}" for l in labels))
for k, qs in order[:top]:
    cells = []
    for q in qs:
        s = (q or {}).get("sequential", {})
        cells.append(f"{s.get('median', 'ERR' if q else '-')!s:>14}")
    print("  " + " | ".join(cells) + "  " + k[:110])
