#!/usr/bin/env python3
"""Parses the logs of the benchmark wiki runs into one JSON with startup, compile and per-query numbers.

usage: parse_bench.py <out.json> <log>...
"""
import json
import re
import sys
from datetime import datetime

ANSI = re.compile(r"\x1b\[[0-9;]*m")
TS = re.compile(r"^(\d\d:\d\d:\d\d\.\d{3}) ")
Q = re.compile(r"SPARQL benchmark (sequential|parallel) \[(\d+)/(\d+)\] (.*) \((\w+), (\d+)x\): (?:median (\d+) ms, min (\d+) ms, max (\d+) ms, rows (-?\d+), runs \[([^\]]*)\]|FAILED after (\d+) measured runs: (.*)) \| (.*)$")
SUMMARY = re.compile(r"SPARQL benchmark (sequential|parallel) finished: \w+: (\d+) queries, (\d+) failed, time per pass ([^(]+)\(")
STMTS = re.compile(r"Removed \d+ statements from and added (\d+) statements to Rdf2GoCore .* in (\d+)ms")
SESSIONS = re.compile(r"Completed (\d+) session tasks in (.*)$")
REASONING = re.compile(r"Semantic core with reasoning '([^']+)' initialized")


def secs(t):
    return datetime.strptime(t, "%H:%M:%S.%f")


def duration(text):
    """'1:47 min' / '6.212s' / '641ms' -> seconds"""
    text = text.strip()
    m = re.match(r"(\d+):(\d+) min", text)
    if m:
        return int(m.group(1)) * 60 + int(m.group(2))
    m = re.match(r"([\d.]+)s$", text)
    if m:
        return float(m.group(1))
    m = re.match(r"(\d+)ms$", text)
    if m:
        return int(m.group(1)) / 1000
    m = re.match(r"(\d+)min (\d+)s", text)
    if m:
        return int(m.group(1)) * 60 + int(m.group(2))
    return None


runs = []
for path in sys.argv[2:]:
    run = {"log": path, "queries": {}, "summary": {}, "first_commit": None}
    start = first_ts = None
    for raw in open(path, encoding="utf-8", errors="replace"):
        line = ANSI.sub("", raw.rstrip("\n"))
        tm = TS.match(line)
        if line.startswith("bench start"):
            run["ruleset_label"] = line.split("ruleset=")[1]
            start = secs(line.split()[3])
            continue
        if not tm:
            continue
        t = secs(tm.group(1))
        if (m := REASONING.search(line)):
            run["reasoning"] = m.group(1)
        if (m := STMTS.search(line)) and run["first_commit"] is None:
            run["first_commit"] = {"statements": int(m.group(1)), "ms": int(m.group(2))}
        if (m := SESSIONS.search(line)) and "session_tasks" not in run:
            run["session_tasks"] = {"count": int(m.group(1)), "s": duration(m.group(2))}
            run["compiled_s"] = (t - start).total_seconds()
        if "test wiki is running" in line and "running_s" not in run:
            run["running_s"] = (t - start).total_seconds()
        if (m := Q.search(line)):
            mode, idx, n, title, sid, occ = m.group(1, 2, 3, 4, 5, 6)
            q = run["queries"].setdefault(sid, {"title": title, "occurrences": int(occ), "query": m.group(14)})
            if m.group(7) is not None:
                q[mode] = {"median": int(m.group(7)), "min": int(m.group(8)), "max": int(m.group(9)),
                           "rows": int(m.group(10)), "runs": [int(x) for x in m.group(11).split(",") if x.strip()]}
            else:
                q[mode] = {"error": m.group(13)}
        if (m := SUMMARY.search(line)):
            run["summary"][m.group(1)] = {"queries": int(m.group(2)), "failed": int(m.group(3)),
                                          "pass_s": duration(m.group(4)), "text": line.split("finished: ", 1)[1][:300]}
    runs.append(run)
json.dump(runs, open(sys.argv[1], "w"), indent=1, ensure_ascii=False)
for r in runs:
    print(r.get("ruleset_label"), r.get("reasoning"), "running", r.get("running_s"), "compiled", r.get("compiled_s"),
          "commit", r["first_commit"], "sessions", r.get("session_tasks"),
          {k: (v["pass_s"], v["failed"]) for k, v in r["summary"].items()}, len(r["queries"]), "queries")
