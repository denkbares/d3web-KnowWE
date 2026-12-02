#!/bin/bash
# Measures rule sets in the running wiki: for each rule set a fresh copy of the scaled KnowSEC test wiki is started in
# Tomcat (test-wiki-runner, own war, own port, no assertions as in production), the page "SPARQL Benchmark" runs
# %%SparqlBenchmark (sequential and parallel), the heap is taken after a GC, the wiki is stopped.
#   BENCH_USER=<fixture admin> BENCH_PASSWORD=<...> ./wiki-bench.sh <work dir> <rule set>...
# <work dir> needs  war/          exploded KnowWE-App war with the jars to measure
#                   wiki-scaled/  scaled wiki content including SPARQL+Benchmark.txt (see export-ontology.sh)
# Writes <work dir>/logs/<rule set>.log (input of ../parse_bench.py) and appends to <work dir>/heap.txt.
# Environment: BENCH_PORT (8096), BENCH_XMX (6g), BENCH_THREADS (7, SPARQL threads per ontology as in production)
set -uo pipefail
WORK=${1:?work dir}; shift
PORT=${BENCH_PORT:-8096}
K=${KNOWSEC:-$HOME/denkbares/Projects/KnowSEC}
RUNNER=$K/KnowWE-DES/KnowWE-Plugins-DES/KnowWE-Plugin-KnowSEC/test-wiki-runner/run.sh
U=http://localhost:$PORT/KnowWE
mkdir -p "$WORK/logs"

stop_wiki() {
  pkill -f "TestWikiServer $WORK/war $PORT" 2>/dev/null
  for _ in $(seq 60); do ss -ltn | grep -q ":$PORT " || return 0; sleep 1; done
}
trap stop_wiki EXIT

for RULESET in "$@"; do
  LOG=$WORK/logs/$RULESET.log
  RUN=$WORK/run
  rm -rf "$RUN"; mkdir -p "$RUN"
  cp -r "$WORK/wiki-scaled" "$RUN/wikicontent"
  export JAVA_TOOL_OPTIONS="-Dsemanticcore.sparql.threads.count=${BENCH_THREADS:-7} -Dknowwe.ontology.ruleset.override=$RULESET"
  export KNOWSEC_TEST_WIKI_PORT=$PORT KNOWSEC_WAR_DIR=$WORK/war KNOWSEC_TEST_WIKI_RUN_DIR=$RUN KNOWSEC_TEST_WIKI_XMX=${BENCH_XMX:-6g}
  export KNOWSEC_TEST_WIKI_PURPOSE="SPARQL benchmark of rule set $RULESET on the scaled test wiki (own war copy, stops itself)"
  echo "bench start $(date '+%F %T.%3N') ruleset=$RULESET" | tee "$LOG"
  (bash "$RUNNER" --keep 2>&1 | while IFS= read -r line; do printf '%s %s\n' "$(date '+%T.%3N')" "$line"; done >> "$LOG") &
  # up, compiled (the session tasks of KnowSEC are the last step), then the benchmark
  for _ in $(seq 300); do curl -s -o /dev/null -m 3 -w '%{http_code}' "$U/Login.jsp" | grep -q 200 && break; sleep 2; done
  for _ in $(seq 600); do grep -q "Compiled [0-9]* articles" "$LOG" && break; sleep 1; done
  if ! grep -q "Compiled [0-9]* articles" "$LOG"; then echo "$RULESET: wiki did not come up, see $LOG"; stop_wiki; continue; fi
  cd "$RUN"; rm -f cj
  curl -s -c cj -b cj "$U/Login.jsp" -o login.html
  T=$(grep -o 'name="X-XSRF-TOKEN"[^>]*value="[^"]*"' login.html | head -1 | sed 's/.*value="//;s/"$//')
  curl -s -c cj -b cj -o /dev/null --data-urlencode "j_username=${BENCH_USER:?set BENCH_USER}" \
    --data-urlencode "j_password=${BENCH_PASSWORD:?set BENCH_PASSWORD}" --data-urlencode "X-XSRF-TOKEN=$T" \
    --data-urlencode "submitlogin=Anmeldung" --data-urlencode "action=login" "$U/Login.jsp"
  curl -s -b cj -c cj "$U/Wiki.jsp?page=SPARQL%20Benchmark" -o page.html
  read -r SID OID < <(grep -o "startLongOperation('[^']*', '[^']*'" page.html | head -1 | sed "s/startLongOperation('\([^']*\)', '\([^']*\)'/\1 \2/")
  TOK=$(grep -o "id='knowWEInfoXSRF' value='[^']*'" page.html | sed "s/.*value='//;s/'$//")
  curl -s -b cj -c cj -m 3600 -o start.out -w "$RULESET StartOperationAction: %{http_code}\n" \
    --data-urlencode "SectionID=$SID" --data-urlencode "OperationID=$OID" --data-urlencode "ProgressID=1" \
    "$U/action/StartOperationAction?X-XSRF-TOKEN=$TOK"
  # the operation may return before the last pass is logged
  for _ in $(seq 1800); do grep -q "SPARQL benchmark parallel finished" "$LOG" && break; sleep 1; done
  PID=$(pgrep -f "TestWikiServer $WORK/war $PORT" | head -1)
  if [ -n "$PID" ]; then
    jcmd "$PID" GC.run > /dev/null 2>&1; sleep 2
    USED=$(jcmd "$PID" GC.heap_info 2>/dev/null | grep -o 'used [0-9]*K' | head -1)
    echo "$RULESET heap_after_gc=$USED rss_kb=$(awk '/VmRSS/{print $2}' /proc/$PID/status)" | tee -a "$WORK/heap.txt"
  fi
  grep -o "SPARQL benchmark \(sequential\|parallel\) finished.*" "$LOG" | cut -c1-200
  stop_wiki
done
