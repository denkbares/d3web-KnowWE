#!/bin/bash
# Runs StoreBench (and optionally StressBench) for repository configs of the SemanticCore, each in its own JVM without
# assertions, on an exported ontology and the queries of the scaled wiki.
#   ./run-store-bench.sh <work dir> <war lib dir> <config class simple name>...
# <work dir> needs ontology.nt and queries/*.rq (see export-ontology.sh and run-bench.sh).
# Writes <work dir>/out-<config name>/{store.tsv,summary.tsv,*.rows}; compare with cmp-stores.py.
# STRESS=30 additionally runs the load test for that many seconds and appends its line to <work dir>/stress.txt.
set -uo pipefail
WORK=${1:?work dir}; LIB=${2:?WEB-INF/lib of a war with the jars to measure}; shift 2
HERE=$(cd "$(dirname "$0")" && pwd)
C=$WORK/storebench-classes; mkdir -p "$C"
javac -nowarn -d "$C" -cp "$LIB/*" "$HERE/StoreBench.java" "$HERE/StressBench.java" || exit 1
for CONFIG in "$@"; do
  rm -rf "$WORK/out-tmp"
  java -Xmx${BENCH_XMX:-6g} ${JAVA_OPTS:-} -Dlogback.configurationFile="$HERE/../review-difftest/logback.xml" -cp "$C:$LIB/*" \
    StoreBench "$CONFIG" "$WORK/ontology.nt" "$WORK/out-tmp" "$WORK"/queries/*.rq 2>"$WORK/storebench-$CONFIG.err" | tail -1
  NAME=$(grep '^config' "$WORK/out-tmp/store.tsv" 2>/dev/null | cut -f2)
  if [ -n "$NAME" ]; then rm -rf "$WORK/out-$NAME"; rm -rf "$WORK/out-tmp/repository"; mv "$WORK/out-tmp" "$WORK/out-$NAME"; else echo "$CONFIG failed, see $WORK/storebench-$CONFIG.err"; fi
  if [ -n "${STRESS:-}" ]; then
    java -Xmx${BENCH_XMX:-6g} -Dseconds="$STRESS" -Dlogback.configurationFile="$HERE/../review-difftest/logback.xml" -cp "$C:$LIB/*" \
      StressBench "$CONFIG" "$WORK/ontology.nt" "$WORK"/queries/*.rq 2>>"$WORK/storebench-$CONFIG.err" | tee -a "$WORK/stress.txt"
  fi
done
