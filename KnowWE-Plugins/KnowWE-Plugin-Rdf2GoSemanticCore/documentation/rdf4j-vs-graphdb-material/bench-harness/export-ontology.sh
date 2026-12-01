#!/bin/bash
# Builds the measurement data of the harness: scales the KnowSEC test wiki to production size, starts it once with an
# own copy of the war on its own port, downloads the compiled ontology as N-Triples and stops the wiki again.
#   BENCH_USER=<fixture admin> BENCH_PASSWORD=<...> ./export-ontology.sh <work dir> [port, default 8096]
# Result: <work dir>/ontology.nt (about 265,000 statements, 36 MB), namespace rewritten to port 8095, which is the
# one optimizer-prototyp/extract.py puts into the queries.
set -euo pipefail
WORK=${1:?work dir}; PORT=${2:-8096}
K=${KNOWSEC:-$HOME/denkbares/Projects/KnowSEC}
HERE=$(cd "$(dirname "$0")" && pwd)
PLUGIN=$K/KnowWE-DES/KnowWE-Plugins-DES/KnowWE-Plugin-KnowSEC
WAR=$(ls -d "$K"/KnowWE/KnowWE-App/target/KnowWE-App-*/ | sort -V | tail -1)
rm -rf "$WORK/war" "$WORK/run"; mkdir -p "$WORK/run"
cp -r "${WAR%/}" "$WORK/war"
cp -r "$PLUGIN/src/test/resources/knowsecTestWiki" "$WORK/run/wikicontent"
rm -f "$WORK/run/wikicontent"/*.py "$WORK/run/wikicontent"/README.md "$WORK/run/wikicontent"/.gitattributes
python3 "$HERE/../scale_wiki.py" "$WORK/run/wikicontent" 150 15
export KNOWSEC_TEST_WIKI_PORT=$PORT KNOWSEC_WAR_DIR=$WORK/war KNOWSEC_TEST_WIKI_RUN_DIR=$WORK/run KNOWSEC_TEST_WIKI_XMX=5g
export KNOWSEC_TEST_WIKI_PURPOSE="export of the scaled test wiki's ontology for the RDF4J bench harness (own war copy, stops itself)"
bash "$PLUGIN/test-wiki-runner/run.sh" --keep --no-jars > "$WORK/wiki.log" 2>&1 &
trap 'pkill -f "TestWikiServer $WORK/war $PORT" || true' EXIT
U=http://localhost:$PORT/KnowWE
until curl -s -o /dev/null -m 3 -w '%{http_code}' "$U/Login.jsp" | grep -q 200; do sleep 3; done
until grep -q "Compiled [0-9]* articles" "$WORK/wiki.log"; do sleep 2; done
cd "$WORK"; rm -f cj
curl -s -c cj -b cj "$U/Login.jsp" -o login.html
T=$(grep -o 'name="X-XSRF-TOKEN"[^>]*value="[^"]*"' login.html | head -1 | sed 's/.*value="//;s/"$//')
curl -s -c cj -b cj -o /dev/null --data-urlencode "j_username=${BENCH_USER:?set BENCH_USER}" \
  --data-urlencode "j_password=${BENCH_PASSWORD:?set BENCH_PASSWORD}" --data-urlencode "X-XSRF-TOKEN=$T" \
  --data-urlencode "submitlogin=Anmeldung" --data-urlencode "action=login" "$U/Login.jsp"
curl -s -b cj -c cj -m 300 -o ontology.nt "$U/action/OntologyDownloadAction?ontology=Ontology&syntax=application/n-triples"
sed -i "s|http://localhost:$PORT/KnowWE/Wiki.jsp|http://localhost:8095/KnowWE/Wiki.jsp|g" ontology.nt
rm -f cj login.html
echo "$(wc -l < ontology.nt) statements in $WORK/ontology.nt"
