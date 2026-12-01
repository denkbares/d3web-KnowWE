# RDF4J statt GraphDB – Vorevaluation (30.11.2026)

Anlass: GraphDB 10.8.x verliert unter Last Query-Permits (Prod-Hänger 30.11.); GraphDB 11 (Fix) ist wegen der
Lizenz vorerst keine Option. Frage: Taugt das eingebaute RDF4J (ohne GraphDB) für KnowSEC – Abfragen, Start, Kompilieren?
Verglichen werden nur RDF und RDFS (mehr Reasoning braucht KnowSEC nicht).

## Aufbau

- Wiki: KnowSEC-Test-Wiki-Fixture, mit `rdf4j-vs-graphdb-material/scale_wiki.py <dir> 150 15` auf Prod-Größe
  geklont: 3.976 Seiten (1.963 Stoffe, 755 CC, 1.232 Prozesse, 192 Stoffgruppen, 160 Forschungsvorhaben, Memos,
  2.972 Dialog-Protokolle), 227.000 Statements nach dem Kompilieren. Zum Vergleich: Prod-Dump 2023 ≈ 3.800 Seiten.
- Code: KnowWE master `b53cd5392` (sauberer Worktree, ohne die uncommitteten Sweep-Änderungen), War von master
  (26.11.) mit neu gebautem Rdf2GoSemanticCore + Ontology-MarkupSet. GraphDB 10.8.12, RDF4J 4.3.15, Heap 6g,
  `semanticcore.sparql.threads.count=7` (wie Prod: 8 Kerne − 1).
- Store-Wechsel per `-Dknowwe.ontology.ruleset.override=<Name>`, je Store ein frischer Start mit frischer Wiki-Kopie.
- Messung: `%%SparqlBenchmark` (warmup 1, runs 3, mode both) auf der Seite `SPARQL Benchmark`
  (`rdf4j-vs-graphdb-material/SPARQL+Benchmark.txt`). Sie enthält zusätzlich nachgebaute interne Abfragen
  (Dubletten-Prüfung der Identifier Administration, Suche, Seitentitel, Gantt-Termine, Stoffübersicht) und vier
  Diagnose-Varianten der Prozessübersicht. Insgesamt 84 Abfragen (+3 Diagnose).
- Wichtig: Das Fixture-Wiki hat kein `@ruleset` und lief deshalb schon immer auf `RDF_SESAME` (RDF4J, kein Reasoning),
  ebenso alle Headless-Tests. Welches GraphDB-Ruleset Prod konfiguriert hat, ist hier nicht bekannt (die
  Ontology-Seite im Prod-Dump 2023 hat auch keins – Prod läuft aber nachweislich auf GraphDB).

## Ergebnisse

| Store | Start bis Port offen | Session-Tasks (2.972) | 84 Abfragen nacheinander¹ | alle parallel¹ | Heap nach GC |
|---|---|---|---|---|---|
| RDF4J Memory `RDF_SESAME` | **20 s** | **6–8 s** | 107 s / 115 s² | 20 s / 38 s² | 357 MB |
| RDF4J Memory + RDFS `RDFS_SESAME` | 26 s | 12 s | 168 s | 33 s | 493 MB |
| RDF4J Native `RDF_FS_SESAME` | 59 s | 45 s | abgebrochen³ | – | 385 MB |
| GraphDB `RDF_GRAPHDB` | 35 s | 20 s | **1,5 s** | **0,8 s** | 488 MB (+ off-heap) |
| GraphDB `RDFS_OPTIMIZED` | 38 s | 20 s | 1,6 s | 0,9 s | 506 MB (+ off-heap) |

¹ Zeit pro Durchgang: Summe der Mediane bzw. Median der parallelen Durchgänge.
² Zwei Läufe; der zweite (38 s parallel) enthielt die drei langsamen Diagnose-Varianten zusätzlich.
³ Die erste Gantt-Übersicht lief nach 9,5 min noch (Timeout 5 min pro Lauf).
Nebenbei gemessen (nicht mehr relevant): GraphDB `RDFSPLUS_OPTIMIZED`/`OWL_HORST_OPTIMIZED` wie GraphDB-RDFS;
RDF4J-RDFS+-Inferencer 26–31 s je Gantt-Übersicht.

- **Ergebnisse fast identisch:** Alle 84 Abfragen liefern in allen Stores dieselbe Zeilenzahl; RDFS-Reasoning ändert
  bei KnowSEC nichts (die Abfragen arbeiten mit expliziten Typen und `lns:subIdentifiable`). Der wertgenaue Vergleich
  (Nachtrag 01.12., siehe unten) zeigt aber eine Abweichung: In Prozessübersicht und Gantt-Übersicht Gesamt bleibt
  unter RDF4J die Spalte `EC` leer.
- **Kompilieren/Start:** RDF4J ist rund doppelt so schnell (Commit von 222.000 Statements 0,24 s statt 2,5–3,0 s,
  Session-Tasks 6–8 s statt 20 s).
- **Abfragen:** Fast alle Abfragen liegen in beiden Stores im ms-Bereich. Die Gesamtzeit von RDF4J entsteht durch
  wenige Abfragen:

| Abfrage | RDF4J | GraphDB |
|---|---|---|
| Prozessübersicht | 17,8 s | 0,19 s |
| Gantt-Übersichten CLH/ED/PBT/PMT/Gesamt (je eine Statusliste) | 15,8–18,5 s | 0,15–0,26 s |
| Suche (nachgebaut, KnowSECSearchProvider) | 4–5 s | 0,02 s |
| Stoffgruppen (GMT/Hauptstoffgruppe) | 2,4 s | 0,04 s |

  Parallel ist es unter RDF4J noch schlimmer: Sechs 17-s-Abfragen belegen sechs der sieben SPARQL-Threads, eine
  Seite mit Gantt-Übersicht blockiert damit praktisch den Pool.

## Warum so unterschiedlich

Nachgestellt außerhalb des Wikis (`Explain.java`: Ontologie als N-Triples in einen RDF4J-MemoryStore laden,
`query.explain(Explanation.Level.Timed)`): Gantt CLH 16,4 s, Prozessübersicht 17,0 s – also kein Wiki-Effekt.

1. **`BIND` innerhalb einer Gruppe macht in RDF4J 4.3 einen neuen Scope.** Die Übersichten bestehen aus großen
   `UNION`s, deren Zweige `BIND(CONCAT(...) AS ?Prozess)` bzw. je Status `{ … ?F lns:hasValue "Läuft" .
   BIND("Läuft" AS ?Status) } UNION { … }` enthalten. RDF4J wertet solche Gruppen *ohne* die außen schon gebundenen
   `?Process`/`?Session` aus und joint erst hinterher. Jeder Status-Zweig läuft dadurch über alle ~1 Mio.
   `lns:hasFact`-Tripel (Plan: `StatementPattern resultSizeActual=1.0M` je Zweig, ~1 s), bei Dutzenden Zweigen
   ergibt das 16–18 s. Mini-Test (`micro-queries/`): dieselbe Status-Abfrage 239 ms mit `BIND` in der Gruppe,
   **4 ms** mit `BIND` hinter der Gruppe.
2. **Property Paths mit Literal am Ende** (`?F lns:hasTerminologyObject/rdfs:label "RMOA_…"`): Der Optimizer
   beginnt mit `?F lns:hasTerminologyObject ?x` (958.000 Tripel) statt beim selektiven Label. Ausgeschrieben
   (`?F lns:hasTerminologyObject ?TO . ?TO rdfs:label "…"`) ist es im Mini-Test ~3× schneller (85 statt 239 ms).
3. Nicht die Ursache: Stoff-Join über EC zuerst (17,6 s statt 17,4 s) oder Weglassen der Memo-Unterabfragen
   (16,3 s).

GraphDB plant die Abfrage mit eigenem Optimizer und Statistiken über diese Scope-Grenzen hinweg und beginnt bei den
selektiven Mustern; deshalb merkt man dort nichts von der Schreibweise.

## Einschätzung

- RDF4J (Memory, ohne Reasoning) ist funktional gleichwertig und beim Start/Kompilieren schneller, aber **mit den
  heutigen Abfragen nicht einsetzbar**: Die Prozess- und Gantt-Übersichten würden von <0,3 s auf ~17 s steigen
  (Prod-Daten vermutlich ähnlich oder schlechter) und unter Last den SPARQL-Pool blockieren.
- Native Store und RDFS-Inferenz unter RDF4J sind jeweils noch langsamer – keine Alternative.
- Ein Wechsel ginge nur zusammen mit dem **Umschreiben der Abfragen** (BIND aus den UNION-Zweigen herausziehen bzw.
  `VALUES` statt Status-UNION, Property Paths ausschreiben). Das betrifft die im Wiki gepflegten Übersichten
  (Prozessübersicht, Gantt-Übersichten, Stoffgruppen) und die Suche im KnowSECSearchProvider; Anwender-Abfragen
  bleiben ein Risiko.
- Offen/nicht geprüft: RDF4J 5.x (neuerer Join-Optimizer, LMDB-Store) – könnte Punkt 1/2 entschärfen;
  echte Prod-Daten und das Prod-Ruleset; inkrementelles Kompilieren (Seite speichern) wurde nicht gemessen.

## Nachtrag 01.12.: Optimizer-Prototyp

Frage: Lässt sich RDF4J so einstellen, dass die heutigen Abfragen ohne Umschreiben schnell laufen?

**Fertige Optimizer:** Keine gefunden, die das Problem lösen.
- RDF4J 4.3 hat `UnionScopeChangeOptimizer`, der greift aber bei unseren Gruppen nicht.
- RDF4J 5.x bringt laut Release Notes keine Änderungen an der Join-Planung.
- RDF4J 6.0 (Juli 2026) bringt neue, experimentelle Planer (Sketch/Cascades, GH-5720), aber standardmäßig aus und nur
  für LMDB dokumentiert. 6.0 setzt Java 25 voraus und ist inkompatibel zu GraphDB 10.8, das RDF4J 4.3 mitbringt.
- Offene RDF4J-Issues zum Thema: #6189 (Filter-Pushdown in UNIONs), #6403 (Scope-Fehler bei UNION unter OPTIONAL).

**Eigener Optimizer:** `ScopeChangeRemover` in `rdf4j-vs-graphdb-material/optimizer-prototyp/Compare.java`.
- Läuft als erster Schritt vor der Standard-Pipeline und entfernt die „new scope“-Markierung von allen Knoten außer
  Unterabfragen (`Projection`). Danach gibt RDF4J die äußeren Bindungen in die Gruppen weiter, wie GraphDB.
- Eingehängt über eine eigene `EvaluationStrategyFactory`. In KnowWE wäre das eine Zeile in `RdfConfig`:
  `MemoryStoreConfig.setEvaluationStrategyFactoryClassName(...)`.
- Gemessen außerhalb des Wikis: Ontologie als N-Triples (265.000 Statements) in den Store geladen, alle 85
  `%%Sparql`-Abfragen des Bench-Wikis (+ Benchmark-Seite) je einmal warm, dann gemessen. Ergebniszeilen wertgenau
  verglichen (normalisiert: `xsd:string`-Suffix, Reihenfolge in `GROUP_CONCAT`).

| Abfrage | RDF4J | RDF4J + Optimizer | GraphDB (Wiki-Benchmark) |
|---|---|---|---|
| Prozessübersicht | 17,5 s | 0,76 s | 0,19 s |
| Gantt-Übersichten CLH/ED/PBT/PMT/Gesamt | 14,7–17,5 s | 0,70–0,73 s | 0,15–0,26 s |
| Stoffgruppen (GMT/Hauptstoffgruppe) | 3,4 s | 3,4 s | 0,04 s |
| Suche (KnowSECSearchProvider) | 4,7 s | 5,3 s | 0,02 s |
| alle 85 Abfragen | 105 s | 13,5 s | (1,5 s) |

- **Ergebnisse:** Mit und ohne Optimizer liefert RDF4J wertgenau dieselben Zeilen für alle 85 Abfragen. Der Optimizer
  ändert also keine Ergebnisse, jedenfalls nicht bei diesen Abfragen. Gegenüber GraphDB weichen weiterhin nur
  Prozessübersicht und Gantt-Gesamt ab (s. u.).
- **Stoffgruppen:** Andere Ursache. In der Unterabfrage joint RDF4J `?Process a ?x . ?x lns:subIdentifiable
  lns:Process` (73.700 Zwischenzeilen) vor der UNION, die `?Process` an die Stoffgruppe bindet. Braucht Umschreiben.
- **Suche:** Andere Ursache. Nach den UNION-Zweigen mit `BIND` plant RDF4J `?Type rdfs:label ?TypeLabel`, als wäre
  `?Page` noch ungebunden (7,5 Mio. Zwischenzeilen). Umgeschrieben mit `VALUES (?Property ?Score ?Prefix)` statt
  UNION (`optimizer-prototyp/81c-search-values.rq`): **20 ms** in RDF4J, gleiche Ergebnisse in allen Stores.
- **`EC` leer (Prozessübersicht, Gantt-Gesamt):** `BIND(?EC_tmp AS ?EC)` steht vor dem Muster, das `?EC_tmp` bindet.
  Nach SPARQL-Standard ist `?EC` dort ungebunden; RDF4J hält sich daran, GraphDB nicht. Mit dem `BIND` hinter der
  Stoff-UNION wäre die Abfrage in beiden Stores korrekt.
- Die GraphDB-Zeiten aus diesem Harness (`summary-graphdb.tsv`) sind nicht repräsentativ (Debug-Logging aktiv,
  Gantt 2 s statt 0,2 s im Wiki); maßgeblich sind die Wiki-Benchmark-Werte oben.

**Einschätzung:** Mit dem Optimizer liegt RDF4J bei Prozess- und Gantt-Übersichten im Bereich unter einer Sekunde,
etwa 3–4× langsamer als GraphDB, aber ohne Pool-Blockade. Für einen Wechsel blieben zwei Abfragen (Stoffgruppen,
Suche) umzuschreiben und das `EC`-BIND zu korrigieren. Risiko: Der Optimizer weicht bewusst vom SPARQL-Standard ab
(Gruppen sehen äußere Bindungen), wie GraphDB; Abfragen, die sich auf strikte Scope-Semantik verlassen, könnten
andere Ergebnisse liefern. Bei den 85 vorhandenen Abfragen war das nicht der Fall.

## Nachtrag 01.12. (2): Profile `RDF_RDF4J_OPTIMIZED` / `RDFS_RDF4J_OPTIMIZED`

Der Optimizer ist als eigenes Ruleset eingebaut (uncommittet, denkbares-Commons + KnowWE-DES):
- `denkbares-SemanticCore`: `optimizer/ScopeChangeRemover`, `optimizer/ScopeOptimizingEvaluationStrategyFactory`,
  `config/RdfRdf4jOptimizedConfig` (`RDF_RDF4J_OPTIMIZED`), `config/RdfsRdf4jOptimizedConfig`
  (`RDFS_RDF4J_OPTIMIZED`), registriert in `denkbares-SemanticCore-Plugin-ExtensionPoints/plugin.xml`. Nutzung:
  `@ruleset: RDF_RDF4J_OPTIMIZED` an der Ontologie oder `-Dknowwe.ontology.ruleset.override=RDF_RDF4J_OPTIMIZED`.
- Die bisherigen RDF4J-Profile gibt es zusätzlich unter RDF4J-Namen (Unterklassen, gleicher Store): `RDF_RDF4J`,
  `RDF_FS_RDF4J`, `RDFS_RDF4J`, `RDFS_PLUS_RDF4J`. Die `*_SESAME`-Namen bleiben für bestehende Wikis.
- Gegenüber dem Prototyp mit Schutz: Eine Gruppe behält ihren Scope, wenn ein `BIND` darin eine Variable setzt, die
  außen schon gebunden sein kann (RDF4J würde sie sonst überschreiben statt zu joinen).
- `TupleQuery`/`RepositoryConnection` der SemanticCore reichen `explain()` jetzt an RDF4J durch (Grundlage für ein
  späteres Explain-Tool).
- Tests `ScopeOptimizedConfigTest` und `Rdf4jConfigNamesTest` (RDF4J-Namen erzeugen denselben Store wie die
  SESAME-Namen); `KnowSECHeadlessTest` läuft mit `RDF_RDF4J_OPTIMIZED` als Override komplett grün (76 Tests).
  `ScopeOptimizedConfigTest`: Optimizer aktiv, Schutzfall, gleiche Ergebnisse wie ohne Optimizer für
  UNION/OPTIONAL/MINUS/EXISTS/Sub-Select mit BIND, RDFS-Inferenz.

Bench-Wiki mit dem Optimizer (damals noch unter dem Namen `RDF_SESAME_OPTIMIZED`, gleiches skaliertes Wiki, Logs
`bench/logs/RDF_SESAME_OPTIMIZED-*.log`):

| Store | Start bis Port offen | Session-Tasks | 84 Abfragen nacheinander | parallel |
|---|---|---|---|---|
| RDF4J `RDF_SESAME` | 20 s | 8 s | 166 s¹ | 38 s¹ |
| RDF4J `RDF_RDF4J_OPTIMIZED` | 28 s² | 14 s² | **13,2 s** | **6,0 s** |
| GraphDB `RDF_GRAPHDB` | 35 s | 20 s | 1,5 s | 0,8 s |

¹ Lauf mit den drei Diagnose-Varianten. ² Streuung der VM, der Optimizer betrifft nur Abfragen.

- Prozess- und Gantt-Übersichten 0,70–0,81 s (statt 17–18 s, GraphDB 0,15–0,26 s).
- Langsam bleiben Stoffgruppen (2,5 s) und die nachgebaute Suche auf der Benchmark-Seite (5,5 s, alte Form).
- Die echte Suche (`Search.jsp`) mit dem umgeschriebenen KnowSECSearchProvider: 0,03–0,26 s.
- Seiten (Stoff, Prozess, CC, Stoffgruppe) rendern kalt in 0,3–0,6 s; keine langsamen Abfragen im Log außer zwei
  während des Kompilierens beim Start.

**Suche (KnowSECSearchProvider):** `VALUES (?Property ?Score ?Prefix)` statt UNION-Zweigen mit BIND. Test
`KnowSECHeadlessTest.searchQueryFindsTheSameAsTheFormerUnionQuery` vergleicht für 8 Suchen (mit/ohne Typ, Regex,
Limit, ohne Treffer) Zeile für Zeile mit der alten UNION-Abfrage.

**EC-Spalte (Prozessübersicht + 5 Gantt-Übersichten, Wiki-Seiten):** `BIND(?EC_tmp AS ?EC)` stand vor der Bindung
von `?EC_tmp`. Korrektur: `?EC` im SELECT als `(?EC_tmp AS ?EC)`. Das alte BIND war zugleich eine Optimierungsgrenze,
ohne die RDF4J die Stoffe vor den Prozessen auswertet (5 s statt 0,7 s); deshalb steht an seiner Stelle
`BIND(?Process AS ?ProcessFirst)` mit Kommentar. Ergebnis im Harness: RDF4J (mit/ohne Optimizer) und GraphDB liefern
wertgenau die bisherigen GraphDB-Ergebnisse; RDF4J optimiert 0,6–0,74 s. Im Fixture-Wiki umgesetzt
(`KnowSECHeadlessTest.processOverviewsShowTheEcNumber`), **im Prod-Wiki müssen die sechs Seiten von Hand angepasst
werden** (gleiche zwei Änderungen je Seite).

**Gantt:** Die langsamen „Gantt-Übersichten“ sind `%%Sparql`-Abfragen auf Wiki-Seiten. Das Gantt-Diagramm selbst
(`KnowSECGanttAugmenter`) war schon unter RDF4J schnell. Die Übersichten so umzuschreiben, dass sie auch mit plain
RDF4J schnell sind, hieße die Status-UNIONs und die BINDs in den Prozess-Blöcken auflösen (je Seite 300–800 Zeilen);
mit dem Profil ist das nicht nötig.

## Nebenbefunde

- `com.denkbares.utils.Stopwatch` misst mit `System.currentTimeMillis()`. In der VM springt die Uhr etwa alle 30 s
  (syslog „Clock change detected“), dadurch negative Dauern im Log (`-655 ms`, `in -582ms`). Mit `System.nanoTime()`
  wäre das behoben; betrifft alle Dauer-Logs, die Stopwatch nutzen.
- Der Benchmark läuft im HTTP-Request-Thread von `StartOperationAction` (der Request kehrt erst nach dem Lauf zurück).

## Nachfahren

Material in `rdf4j-vs-graphdb-material/` (Skripte mit Pfaden aus der Session, ggf. anpassen):
`scale_wiki.py` (Wiki skalieren), `SPARQL+Benchmark.txt` (Benchmark-Seite inkl. Diagnose-Varianten),
`start-bench-wiki.sh` (Start mit Ruleset aus Datei, Port 8095), `start-benchmark.sh` (Login + Start per curl),
`parse_bench.py`/`compare.py` (Auswertung der Logs), `results.json.gz`/`compare-output.txt` (Rohdaten dieser Läufe; Lauf mit Optimizer: `results-with-optimized.json.gz`/`compare-output-optimized.txt`),
`Explain.java` + `micro-queries/` (Plan-Analyse mit RDF4J, Ontologie per
`action/OntologyDownloadAction?ontology=Ontology&syntax=application/n-triples`).

Optimizer-Prototyp (`optimizer-prototyp/`): `extract.py <wiki> <benchmark-seite> <ziel>` zieht alle `%%Sparql`-Abfragen
als `.rq` (mit Prefixen, `<lns:…>` expandiert); `javac -cp "<war>/WEB-INF/lib/*" Compare.java`, dann je Store
`java -cp ".:<war>/WEB-INF/lib/*" Compare std|opt|graphdb ontology.nt out-<store> q/*.rq` (`-Dexplain=true` schreibt
die Pläne mit); `cmp.py` vergleicht `out-std`, `out-opt`, `out-graphdb`.
