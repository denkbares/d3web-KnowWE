#!/bin/bash
# Runs all %%Sparql queries of the scaled wiki (plus the benchmark page) against an RDF4J memory store holding the
# exported ontology, with the optimizers of the current checkout, and compares with an earlier run if given.
#   ./run-bench.sh <work dir with ontology.nt and run/wikicontent> <label> [label of the run to compare with]
# Each run writes <work dir>/out-<label>/summary.tsv: query, median ms, min ms, rows, hash of the sorted rows.
# To measure another state of the optimizers, check it out (or stash) and run again with another label.
# JAVA_OPTS: -Dplain=true (RDF4J without the optimizers) -Dwarmup=2 -Druns=5 -Dexplain=<query name>|all
set -euo pipefail
WORK=${1:?work dir}; LABEL=${2:?label}; BASE=${3:-}
K=${KNOWSEC:-$HOME/denkbares/Projects/KnowSEC}
HERE=$(cd "$(dirname "$0")" && pwd)
W=$(ls -d "$K"/KnowWE/KnowWE-App/target/KnowWE-App-*/ | sort -V | tail -1)WEB-INF/lib
SRC=$K/denkbares-Commons/denkbares-SemanticCore/src/main/java/com/denkbares/semanticcore
C=$WORK/classes-$LABEL; rm -rf "$C" "$WORK/queries"; mkdir -p "$C" "$WORK/queries"
javac -nowarn -d "$C" -cp "$W/*" "$SRC"/optimizer/*.java
javac -nowarn -d "$C" -cp "$C:$W/*" "$HERE/Bench.java" "$HERE/PlanTime.java"
python3 "$HERE/../optimizer-prototyp/extract.py" "$WORK/run/wikicontent" "$HERE/../SPARQL+Benchmark.txt" "$WORK/queries"
# the overview pages as they are in the production wiki (before the EC rewrite of the fixture, KnowWE-DES 10bf62574)
for f in "$HERE"/prod-form-queries/*.rq; do cp "$f" "$WORK/queries/90-prod-$(basename "$f")"; done
java -Xmx4g ${JAVA_OPTS:-} -Dlogback.configurationFile="$HERE/../review-difftest/logback.xml" -cp "$C:$W/*" \
  Bench "$WORK/ontology.nt" "$WORK/out-$LABEL" "$WORK"/queries/*.rq 2>"$WORK/bench-$LABEL.err"
[ -n "$BASE" ] && python3 "$HERE/cmp.py" "$WORK/out-$BASE" "$WORK/out-$LABEL"
