#!/bin/sh
# Differential test of the *_RDF4J_OPTIMIZED configs: every scen/*/*.rq against plain RDF4J, the optimized config
# and GraphDB. Usage: ./run.sh [scenario dirs...]   (flags: JAVA_OPTS="-Dexplain=all -Dnographdb=true -Donly=minus")
K=${KNOWSEC:-$HOME/denkbares/Projects/KnowSEC}
W=$K/KnowWE/KnowWE-App/target/KnowWE-App-2026.9-SNAPSHOT/WEB-INF/lib
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${OUT:-/tmp/review-difftest}
mkdir -p "$OUT/classes" "$OUT/work"
SRC=$K/denkbares-Commons/denkbares-SemanticCore/src/main/java/com/denkbares/semanticcore
javac -nowarn -d "$OUT/classes" -cp "$W/*" "$SRC"/optimizer/*.java "$SRC"/config/Rdf*Rdf4jOptimizedConfig.java || exit 1
javac -nowarn -d "$OUT/classes" -cp "$OUT/classes:$W/*" "$HERE/DiffTest.java" || exit 1
[ $# -eq 0 ] && set -- "$HERE"/scen/*
java -Xmx2g $JAVA_OPTS -Dlogback.configurationFile="$HERE/logback.xml" -Dwork="$OUT/work" -cp "$OUT/classes:$W/*" DiffTest "$@" 2>"$OUT/err.log"
