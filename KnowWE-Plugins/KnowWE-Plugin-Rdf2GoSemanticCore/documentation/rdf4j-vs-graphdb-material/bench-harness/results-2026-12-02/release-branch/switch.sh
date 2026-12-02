#!/bin/bash
# switch.sh <log> <new ruleset>: changes @ruleset of the %%Ontology markup in the running wiki through the wiki's own
# save action (as an edit of the section in the browser does) and shows what the wiki does.
D=$(cd "$(dirname "$0")" && pwd); L=$1; R=$2; U=http://localhost:8097/KnowWE; cd "$D"
curl -s -b cj -c cj -o o.html "$U/Wiki.jsp?page=Ontology"
ID=$(grep -o -E '<div id="[0-9a-f]{8}" class="defaultMarkupFrame toolMenuParent type_Ontology"' o.html | head -1 | sed -E 's/<div id="([0-9a-f]{8})".*/\1/')
python3 - "$D/run/wikicontent/Ontology.txt" "$R" > newtext.txt <<'PY'
import sys, re, urllib.parse
text = open(sys.argv[1], encoding='utf-8').read()
block = re.search(r'^%%Ontology.*?^%$', text, re.S | re.M).group(0)
block = re.sub(r'^@ruleset:.*$', '@ruleset: ' + sys.argv[2], block, flags=re.M)
sys.stdout.write(urllib.parse.quote(block))
PY
TOK=$(grep -o "id='knowWEInfoXSRF' value='[^']*'" o.html | head -1 | sed "s/.*value='//;s/'$//")
MARK=$(wc -l < "$L"); PID=$(pgrep -f 'TestWikiServer .*8097' | head -1)
echo "== -> $R (Section $ID), vorher: Threads Rdf2Go $(jcmd $PID Thread.print 2>/dev/null | grep -c 'Rdf2Go-Thread'), Repositories $(ls "$D"/run/tmp/repositories 2>/dev/null | wc -l)"
T0=$(date +%s.%N)
curl -s -b cj -c cj -o save.out -w "   Speichern: HTTP %{http_code} in %{time_total}s, Antwort: " -m 300 --data-urlencode "KWiki_Topic=Ontology" --data-urlencode "TargetNamespace=$ID" --data-urlencode "KWikitext@newtext.txt" "$U/action/ReplaceKDOMNodeAction?X-XSRF-TOKEN=$TOK"; head -c 80 save.out; echo
for i in $(seq 150); do tail -n +$((MARK+1)) "$L" | grep -q -E "Compiled [0-9]+ articles" && break; sleep 1; done
sleep 2
tail -n +$((MARK+1)) "$L" | sed -E 's/\x1b\[[0-9;]*m//g' | grep -E "reasoning '|Compiled [0-9]+ articles|session tasks in|Unable to create|already exists| ERROR |Exception|[Cc]los(ed|ing) |shut ?down|Destroy|destroy" | grep -v StatusLogger | sed -E 's/^[0-9:.]+ [0-9-]+ [0-9:.]+ \[[^]]*\] *//' | cut -c1-170 | head -14
grep -n "@ruleset" "$D/run/wikicontent/Ontology.txt"
curl -s -b cj -c cj -o p.html "$U/Wiki.jsp?page=Prozess%C3%BCbersicht"
SID=$(grep -o 'class="asynchronRenderer" sectionId="[0-9a-f]*"' p.html | head -1 | sed 's/.*sectionId="//;s/"//')
curl -s -b cj -c cj -o r.json -m 120 -w "   Prozessübersicht danach: HTTP %{http_code} in %{time_total}s, " "$U/action/ReRenderContentPartAction?SectionID=$SID&ajaxToHTML=render&KWikiWeb=default_web&reason=asynchronRenderer&inPre=false"
echo "Zeilen auf der Seite $(grep -o '<tr' r.json | wc -l), '$(grep -o 'of [0-9]* rows' r.json | head -1)'"
echo "   nachher: Threads Rdf2Go $(jcmd $PID Thread.print 2>/dev/null | grep -c 'Rdf2Go-Thread'), Heap nach GC $(jcmd $PID GC.run >/dev/null 2>&1; sleep 1; jcmd $PID GC.heap_info 2>/dev/null | grep -o 'used [0-9]*K' | head -1)"
