#!/bin/bash
# page-bench.sh <label> (BENCH_USER, BENCH_PASSWORD = fixture admin): logs in to the wiki on port 8097 and renders every %%Sparql section of every page once
# (the request the browser sends for the asynchronous rendering), with the time of each request.
LABEL=$1; D=$(cd "$(dirname "$0")" && pwd); U=http://localhost:8097/KnowWE; OUT=$D/pages-$LABEL.tsv
cd "$D"; rm -f cj; : > "$OUT"
curl -s -c cj -b cj "$U/Login.jsp" -o login.html
T=$(grep -o 'name="X-XSRF-TOKEN"[^>]*value="[^"]*"' login.html | head -1 | sed 's/.*value="//;s/"$//')
curl -s -c cj -b cj -o /dev/null --data-urlencode "j_username=${BENCH_USER:?set BENCH_USER}" --data-urlencode "j_password=${BENCH_PASSWORD:?set BENCH_PASSWORD}" --data-urlencode "X-XSRF-TOKEN=$T" \
  --data-urlencode "submitlogin=Anmeldung" --data-urlencode "action=login" "$U/Login.jsp"
for f in $(grep -l -i '^%%sparql' "$D"/wiki-scaled/*.txt | sort); do
  page=$(basename "$f" .txt)
  curl -s -b cj -c cj -o p.html -m 120 "$U/Wiki.jsp?page=$page"
  for id in $(grep -o 'class="asynchronRenderer" sectionId="[0-9a-f]*"' p.html | sed 's/.*sectionId="//;s/"//'); do
    t=$(curl -s -b cj -c cj -o r.json -m 300 -w '%{time_total}' "$U/action/ReRenderContentPartAction?SectionID=$id&ajaxToHTML=render&KWikiWeb=default_web&reason=asynchronRenderer&inPre=false")
    rows=$(grep -o '<tr' r.json | wc -l)
    err=$(grep -c -i -E "class=.?.?error|Exception|timed out" r.json)
    printf '%s\t%s\t%s\t%s\t%s\n' "$page" "$id" "$t" "$rows" "$err" >> "$OUT"
  done
done
python3 - "$OUT" "$LABEL" <<'PY'
import sys
rows = [l.rstrip('\n').split('\t') for l in open(sys.argv[1], encoding='utf-8')]
total = sum(float(r[2]) for r in rows)
print(f"{sys.argv[2]}: {len(rows)} sections on {len({r[0] for r in rows})} pages, sum {total:.2f} s, sections with error marker {sum(1 for r in rows if r[4] != '0')}, without rows {sum(1 for r in rows if r[3] == '0')}")
for r in sorted(rows, key=lambda r: -float(r[2]))[:6]:
    print(f"   {float(r[2]):6.2f} s  {r[3]:>4} rows  {r[0]}")
PY
