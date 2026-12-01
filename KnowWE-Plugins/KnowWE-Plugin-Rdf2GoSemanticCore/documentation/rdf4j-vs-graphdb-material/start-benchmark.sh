#!/bin/bash
# Logs in to the benchmark wiki (fixture admin user, given as BENCH_USER/BENCH_PASSWORD) and starts the SPARQL benchmark of the page "SPARQL Benchmark".
set -euo pipefail
S=/tmp/claude-1000/-home-cody-denkbares-Projects-KnowSEC/41e34993-522d-42a0-954d-e2815622fac4/scratchpad
cd "$S/explain"
B=http://localhost:8095/KnowWE
rm -f cj
curl -s -c cj -b cj "$B/Login.jsp" -o login.html
T=$(grep -o 'name="X-XSRF-TOKEN"[^>]*value="[^"]*"' login.html | head -1 | sed 's/.*value="//;s/"$//')
curl -s -c cj -b cj -o /dev/null --data-urlencode "j_username=${BENCH_USER:?set BENCH_USER}" --data-urlencode "j_password=${BENCH_PASSWORD:?set BENCH_PASSWORD}" \
  --data-urlencode "X-XSRF-TOKEN=$T" --data-urlencode "submitlogin=Anmeldung" --data-urlencode "action=login" "$B/Login.jsp"
curl -s -b cj -c cj "$B/Wiki.jsp?page=SPARQL%20Benchmark" -o page.html
read -r SID OID < <(grep -o "startLongOperation('[^']*', '[^']*'" page.html | head -1 | sed "s/startLongOperation('\([^']*\)', '\([^']*\)'/\1 \2/")
TOK=$(grep -o "id='knowWEInfoXSRF' value='[^']*'" page.html | sed "s/.*value='//;s/'$//")
curl -s -b cj -c cj -o start.out -w "StartOperationAction: %{http_code}\n" \
  --data-urlencode "SectionID=$SID" --data-urlencode "OperationID=$OID" --data-urlencode "ProgressID=1" \
  "$B/action/StartOperationAction?X-XSRF-TOKEN=$TOK"
head -c 300 start.out; echo
