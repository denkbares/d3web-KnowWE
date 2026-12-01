#!/bin/bash
# Starts the scaled KnowSEC test wiki for the SPARQL benchmark on port 8095 with the rule set named in
# $BENCH/ruleset (empty: rule set of the markup, i.e. the default RDF_SESAME of the fixture).
# Each start begins with a pristine copy of the scaled wiki content and an empty jspwiki-work.
set -euo pipefail
S=/tmp/claude-1000/-home-cody-denkbares-Projects-KnowSEC/41e34993-522d-42a0-954d-e2815622fac4/scratchpad
BENCH=$S/bench
RUN=$BENCH/run
RULESET=$(cat "$BENCH/ruleset" 2>/dev/null || true)
LABEL=${RULESET:-markup-default}
mkdir -p "$BENCH/logs" "$RUN"
rm -rf "$RUN/wikicontent" "$RUN/jspwiki-work" "$RUN/tmp" "$RUN/tomcat"
cp -r "$BENCH/wiki-scaled" "$RUN/wikicontent"
cp "$S/bench-scripts/SPARQL+Benchmark.txt" "$RUN/wikicontent/"
OPTS="-Dsemanticcore.sparql.threads.count=7"
[ -n "$RULESET" ] && OPTS="$OPTS -Dknowwe.ontology.ruleset.override=$RULESET"
export JAVA_TOOL_OPTIONS="$OPTS"
export KNOWSEC_TEST_WIKI_PORT=8095 KNOWSEC_WAR_DIR=$BENCH/war KNOWSEC_TEST_WIKI_RUN_DIR=$RUN KNOWSEC_TEST_WIKI_XMX=6g
export KNOWSEC_TEST_WIKI_PURPOSE="SPARQL-Benchmark GraphDB vs RDF4J, Ruleset $LABEL (skaliertes Test-Wiki, eigene War-Kopie)"
LOG=$BENCH/logs/$LABEL-$(date +%H%M%S).log
ln -sf "$LOG" "$BENCH/logs/current.log"
echo "bench start $(date '+%F %T.%3N') ruleset=$LABEL" | tee "$LOG"
exec bash /home/cody/denkbares/Projects/KnowSEC/KnowWE-DES/KnowWE-Plugins-DES/KnowWE-Plugin-KnowSEC/test-wiki-runner/run.sh --keep 2>&1 \
  | while IFS= read -r line; do printf '%s %s\n' "$(date '+%T.%3N')" "$line"; done | tee -a "$LOG"
