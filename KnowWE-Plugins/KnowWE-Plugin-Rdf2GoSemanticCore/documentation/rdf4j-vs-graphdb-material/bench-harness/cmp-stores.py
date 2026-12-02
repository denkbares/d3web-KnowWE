#!/usr/bin/env python3
"""Compares StoreBench runs: one table of the store figures, and per pair of runs the queries whose rows differ.

usage: cmp-stores.py <dir with out-<label> folders> <label>... [--pairs a:b,c:d]

Rows are compared by value. Inside a cell the parts are sorted first, because the order inside GROUP_CONCAT is
unspecified and differs between the engines.
"""
import os
import re
import sys

base = sys.argv[1]
args = sys.argv[2:]
pairs = []
if "--pairs" in args:
    i = args.index("--pairs")
    pairs = [p.split(":") for p in args[i + 1].split(",")]
    args = args[:i]
labels = args


def store(label):
    d = {}
    for line in open(os.path.join(base, "out-" + label, "store.tsv"), encoding="utf-8"):
        k, v = line.rstrip("\n").split("\t")
        d[k] = v
    return d


def summary(label):
    d = {}
    for line in open(os.path.join(base, "out-" + label, "summary.tsv"), encoding="utf-8"):
        p = line.rstrip("\n").split("\t")
        d[p[0]] = p[1:]
    return d


def rows(label, query):
    def cell(v):
        return " ".join(sorted(re.split(r'[ ,()="|\[\]]+', v)))
    with open(os.path.join(base, "out-" + label, query + ".rows"), encoding="utf-8") as f:
        return sorted("\t".join(cell(c) for c in line.rstrip("\n").split("\t")) for line in f)


stores = {label: store(label) for label in labels}
keys = ["config", "assertions", "load_ms", "explicit", "statements", "heap_mb", "queries_ms", "page_statements",
        "remove_few_ms", "add_few_ms", "remove_page_ms", "add_page_ms", "statements_after_changes"]
print("\t".join(["figure"] + labels))
for key in keys:
    print("\t".join([key] + [stores[label].get(key, "-") for label in labels]))

for a, b in pairs:
    sa, sb = summary(a), summary(b)
    differing, errors, slower = [], [], []
    for query in sorted(sa):
        if len(sa[query]) != 4 or len(sb.get(query, [])) != 4:
            errors.append(query + ": " + (sa[query][0] if len(sa[query]) != 4 else sb.get(query, ["missing"])[0])[:90])
            continue
        if sa[query][3] != sb[query][3] and rows(a, query) != rows(b, query):
            differing.append(f"{query}: {sa[query][2]} / {sb[query][2]} rows")
        ta, tb = float(sa[query][0].replace(",", ".")), float(sb[query][0].replace(",", "."))
        slower.append((ta - tb, query, ta, tb))
    slower.sort(reverse=True)
    print(f"\n== {a} vs {b}: {len(sa) - len(errors)} queries compared, rows differ in {len(differing)}")
    for d in differing:
        print("   differs:", d)
    for e in errors:
        print("   not compared:", e)
    print("   largest time differences (ms, first minus second):")
    for diff, query, ta, tb in slower[:5] + slower[-3:]:
        print(f"     {ta:9.1f} {tb:9.1f}  {query}")
