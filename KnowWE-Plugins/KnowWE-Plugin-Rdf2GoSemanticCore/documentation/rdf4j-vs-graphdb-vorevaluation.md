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

## Nachtrag 01.12. (3): Wie GraphDB plant, was bei RDF4J noch fehlt

GraphDB gibt seinen Plan mit `FROM <http://www.ontotext.com/explain>` vor dem `WHERE` als Text zurück (Pläne in
`rdf4j-vs-graphdb-material/graphdb-plans/`). Die Unterschiede zu RDF4J:

1. **UNIONs werden verteilt:** Muster vor einer UNION kopiert GraphDB in jeden Zweig. Jeder Zweig wird als eigene
   „optimization group“ geplant. Ein Beispiel ist die Suche: `?Page rdf:type ?Type . ?Type rdfs:label ?TypeLabel`
   steht im Plan in jedem der fünf Zweige hinter `?Page lns:hasSubstance_Name ?Content`. In der Prozessübersicht steht
   die Prozess-UNION in jedem Stoff-Zweig.
2. **BIND und FILTER sind keine Grenzen:** Sie werden direkt hinter die Muster gesetzt, die ihre Variablen binden
   (Kommentar „Should be after ?x“). Konstante BINDs werden zu `VALUES`.
3. **Statistik je Prädikat:** Zu jedem Muster stehen Collection size, Unique subjects/objects und die Kosten an der
   jeweiligen Stelle im Plan.
4. **Pfade** wie `includesReference+` beginnen beim schon gebundenen Ende (Stoffgruppen: erst `?Link_hsg`, dann der
   Pfad, dann EC/CAS).

Bei RDF4J mit `RDF_RDF4J_OPTIMIZED` bleiben (Harness, je eine Abfrage, GraphDB mit Logging auf WARN):

| Abfrage | RDF4J optimiert | GraphDB | Ursache in RDF4J |
|---|---|---|---|
| Prozess-/Gantt-Übersichten | 0,55–0,8 s | 0,18–0,25 s | Stoff-Zweig startet bei allen Stoffen (348.000 Zeilen) statt beim Prozess |
| Stoffgruppen | 2,3 s | 0,06 s | Pfad `includesReference+` für 193.000 Zwischenzeilen einzeln ausgewertet (`costEstimate=1` für den Pfad) |
| Suche, alte UNION-Form | 5 s | 0,02 s | erledigt durch die VALUES-Form im KnowSECSearchProvider (20 ms) |

Getestet und verworfen:
- **BIND in der Prozessübersicht hinter die EC-Muster schieben:** 0,7 → 0,6 s, die Reihenfolge über die UNIONs
  hinweg bleibt.
- **Generisches „BIND nach oben ziehen“ im Optimizer** (Join(Extension(X), Y) → Extension(Join(X, Y))): 20–30 s
  statt 0,7 s und in zwei Abfragen falsche Ergebnisse.
- **Stoffgruppen-Muster von Hand in beide UNION-Zweige verteilen:** unverändert 2,4 s, RDF4J wählt trotzdem die
  EC-Verknüpfung vor dem Pfad.

**Einschätzung:** Was zu GraphDB fehlt, liegt im Join-Planer von RDF4J 4.3. Gemeint sind das Verteilen von UNIONs,
„schwimmende“ BINDs und die Kostenschätzung von Pfaden. Mit Umschreiben der Abfragen ist es nur punktuell zu holen.
Weiter käme man mit eigenen Statistiken (`EvaluationStatistics`, über dieselbe Factory einhängbar, z. B. hohe Kosten
für Pfade mit ungebundenem Start) oder einem UNION-Verteiler nach GraphDB-Vorbild. Beides ist Arbeit an Interna des
Planers mit Risiko für falsche Ergebnisse und bräuchte den wertgenauen Vergleich über alle Abfragen als Absicherung
(`optimizer-prototyp/Compare.java`, `cmp.py`).

## Nachtrag 01.12. (4): BIND wie GraphDB, Pfad-Statistik

Zwei weitere Bausteine im Profil `*_RDF4J_OPTIMIZED` (denkbares-SemanticCore, `optimizer/`):
- **`UnboundBindRelocator`:** Ein BIND, dessen Eingangsvariablen an seiner Stelle noch nicht gebunden sind, wird an
  das Ende seiner Gruppe verschoben, wie GraphDB es macht („Should be after ?x“). Der ursprüngliche Knoten bleibt
  ohne Elemente stehen, damit sich die Auswertungsreihenfolge nicht ändert. Damit liefern die **unveränderten**
  Prod-Seiten (Prozessübersicht, Gantt-Übersichten) unter RDF4J dieselbe EC-Spalte wie unter GraphDB. Die
  Seitenänderung aus Nachtrag (2) ist damit nicht mehr nötig, schadet aber nicht.
- **`PathAwareEvaluationStatistics`:** RDF4J 4.3 schätzt einen Pfad wie `?a lns:includesReference+ ?b` wie ein
  Muster über *alle* Prädikate (530.000 statt 4.100 Tripel). Der Join-Planer stellt ihn deshalb ans Ende, hinter
  Kreuzprodukte. Die Statistik schätzt den Pfad über sein eigenes Prädikat; alle übrigen Schätzungen kommen
  unverändert vom Store.

Harness (alle 85 unveränderten Abfragen): wertgenau gleich GraphDB, Summe 12,6 s (vorher 14,1 s). Stoffgruppen
3,1 s → 0,10 s, Page Type Definitions 38 → 3 ms, Identifier Definitions 56 → 5 ms; die Übersichten unverändert (in
zwei Wiederholungen beide Varianten 0,56–0,8 s). Bench-Wiki mit `RDF_RDF4J_OPTIMIZED`:

| Store | Start | Session-Tasks | Durchgang nacheinander | parallel | Stoffgruppen | Übersichten |
|---|---|---|---|---|---|---|
| RDF4J `RDF_SESAME` | 20 s | 8 s | 166 s | 38 s | 2,5 s | 17–18 s |
| RDF4J optimiert (Stand Nachtrag 2) | 28 s | 14 s | 13,2 s | 6,0 s | 2,5 s | 0,70–0,81 s |
| RDF4J `RDF_RDF4J_OPTIMIZED` (jetzt) | 19 s | 7 s | 12,0 s | 6,6 s | 0,09 s | 0,85–0,98 s |
| GraphDB | 35 s | 20 s | 1,5 s | 0,8 s | 0,04 s | 0,15–0,26 s |

Von den 12 s entfallen rund 4,5 s auf die sechs Übersichten und 6,4 s auf die nachgebaute Suche in alter UNION-Form
(die echte Suche nutzt seit Nachtrag 2 `VALUES`: 20 ms). Die Zeiten der Übersichten im Wiki streuen mit der VM.

### Risiko für unbekannte Abfragen

- **Ergebnisse:** Die Pfad-Statistik ändert nur die Join-Reihenfolge, nie Ergebnisse. Die beiden anderen Bausteine
  ändern Ergebnisse nur dort, wo strenges SPARQL und GraphDB auseinanderliegen: Ausdrücke in einer Gruppe sehen
  außen gebundene Variablen (gilt nur für einen Teil der BINDs und nicht für FILTER, siehe Nachtrag 5), und ein BIND
  vor seinen Eingaben wird hinter sie gesetzt. Sie nähern RDF4J also an
  GraphDB an, gegen das alle bestehenden Abfragen geschrieben und getestet sind. Schutzregeln: Eine Gruppe, deren BIND
  eine außen gebundene Variable setzt, behält ihren Scope; ein BIND, dessen Ziel in der Gruppe anderweitig gebunden
  wird, bleibt stehen. Geprüft wurden 85 Abfragen plus 3 Übersichts-Varianten wertgenau gegen GraphDB und die Tests
  `ScopeOptimizedConfigTest` (UNION/OPTIONAL/MINUS/EXISTS/Sub-Select/Pfade).
- **Laufzeit:** Ohne Scope wertet RDF4J eine Gruppe je äußerer Zeile mit deren Bindungen aus statt einmal per
  Hash-Join. Das ist meist viel schneller, kann aber bei großen äußeren Mengen und teuren, kaum korrelierten Gruppen
  langsamer sein. Gemessen: nur die alte Such-Abfrage, 4,7 → 5–6,6 s; alle anderen gleich oder schneller.
- **Absicherung:** Das Profil ist opt-in (`@ruleset`); `%%SparqlBenchmark` misst alle Abfragen eines Wikis, und der
  Harness `optimizer-prototyp/Compare.java` vergleicht Ergebnisse wertgenau gegen GraphDB.

## Nachtrag 01.12. (5): Review der Optimizer, Korrekturen, was zu GraphDB fehlt

Review der drei Bausteine mit einem Differenztest: `rdf4j-vs-graphdb-material/review-difftest/` (`run.sh`, Szenarien
unter `scen/`). 35 gezielt gebaute Abfragen laufen gegen RDF4J, `RDF_RDF4J_OPTIMIZED` und GraphDB. Neun davon laufen
auf zwei Datenformen (`flipA`: wenige äußere Zeilen, `flipB`: 1.500 äußere Zeilen), bei denen RDF4J die Joins
verschieden anordnet. Dazu kommt der Vergleich der Algebra-Bäume aller 89 Wiki-Abfragen vor und nach den Korrekturen.

**Korrigiert** (denkbares-SemanticCore, Tests in `ScopeOptimizedConfigTest`):

- **MINUS mit äußerer Variable.** `ScopeChangeRemover` nahm jeder Gruppe ohne BIND den Scope. Liest die rechte Seite
  eines MINUS eine Variable, die nur außerhalb gebunden ist, zieht RDF4J mit den äußeren Bindungen nur die Treffer zu
  diesem Wert ab, ohne sie alle. Welches von beiden passiert, entschied die Join-Reihenfolge, also die Datenmenge
  (`flipA`: p2, p3; `flipB`: p3). Jetzt behält die Gruppe ihren Scope und das MINUS bekommt einen eigenen leeren
  BIND-Knoten mit Scope, den RDF4J immer zuerst auswertet. Ergebnis ist für alle Datenformen das von striktem SPARQL.
  Ein MINUS, das nur Variablen seiner eigenen Gruppe nutzt, ist nicht betroffen und verliert den Scope wie bisher.
- **`UnboundBindRelocator` überschrieb gebundene Ziele.** Die Prüfung kannte nur Tripelmuster, BINDs und
  Unterabfragen. Bindet `VALUES` das Ziel in derselben Gruppe oder ein Muster außerhalb (z. B. die linke Seite eines
  OPTIONAL), bleibt das BIND jetzt stehen.
- **FILTER auf ein verschobenes BIND.** Das BIND landete oberhalb der FILTER seiner Gruppe, ein FILTER darauf sah die
  Variable ungebunden und lieferte nichts. Jetzt steht es unter den abschließenden FILTERn.

**Kein Einfluss auf die vorhandenen Abfragen:** 85 der 89 Wiki-Abfragen ergeben nach den beiden Optimizern denselben
Baum wie vorher. Bei den übrigen vier (Benchmark-Varianten der Prozessübersicht) und bei den sechs Übersichten in der
Prod-Form (vor `10bf62574`) tauschen nur FILTER und verschobenes BIND die Plätze; der fertige Plan nach der
Standard-Pipeline ist identisch. Die Laufzeiten wurden nicht neu gemessen (das skalierte Bench-Wiki lag in `/tmp`).

**Was zu GraphDB weiterhin fehlt** (jeweils gleiches Ergebnis wie RDF4J ohne Profil):

| Abfrageform | RDF4J, auch optimiert | GraphDB |
|---|---|---|
| FILTER, `bound()`, (NOT) EXISTS in einer Gruppe mit äußerer Variable | sieht sie nicht (RDF4J beschränkt die Bindungen eines FILTER auf seine Gruppe) | sieht sie |
| BIND mit äußerer Variable, die ein einfaches Muster außerhalb bindet (BIND am Ende seiner Gruppe oder seines UNION-Zweigs) | ungebunden | gebunden |
| dasselbe, BIND in einer Gruppe mit weiteren Mustern und FILTER | je nach Datenmenge gebunden oder nicht | gebunden |
| BIND vor einem OPTIONAL, das seine Eingabe bindet | ungebunden | uneinheitlich (fällt auf das RDF4J-Modell zurück, Werte in falschen Zeilen) |
| MINUS mit äußerer Variable | zieht alle Treffer ab | zieht nur die Treffer zum äußeren Wert ab |
| Unterabfrage mit LIMIT in einem UNION-Zweig | LIMIT gilt global | LIMIT gilt je äußerer Zeile |

Die dritte Zeile ist die einzige Form, in der das Profil im Test noch von der Datenmenge abhängt.

**Die Übersichten nutzen BINDs mit äußerer Variable, und zwar zuverlässig.** In der Prozessübersicht und den
Gantt-Übersichten lesen je fünf BINDs `?ProcessLabel` (`BIND(CONCAT("[RMOA|", STR(?ProcessLabel), "]") AS ?Prozess)`),
das nur die Prozess-UNION am Anfang bindet, außerhalb ihrer Gruppe (80 Stellen in 16 Abfragen). Das fällt nicht
unter die Tabelle: RDF4J wertet Join-Argumente mit BIND zuerst aus, in der Reihenfolge der Abfrage, und gibt jedem
die Bindungen der vorigen mit. Die Prozess-UNION steht durch das BIND direkt hinter ihr (`BIND(?EC_tmp AS ?EC)` bzw.
`BIND(?Process AS ?ProcessFirst)`) selbst vorn. Gegenprobe ohne dieses BIND (skaliertes Wiki, 224 Zeilen):

| Prozessübersicht | RDF4J ohne Profil | Profil, Stand `4861166` | Profil mit Nachtrag 6 |
|---|---|---|---|
| wie im Wiki | `?Prozess` gefüllt | gefüllt, 0,6–0,8 s | gefüllt, 0,16–0,25 s |
| ohne das BIND hinter der Prozess-UNION | `?Prozess` in allen Zeilen leer | gefüllt, 5,9 s | gefüllt, 0,30–0,37 s |

Die Aussage aus Nachtrag 5 in der Fassung von `2ac799df0`, die vorhandenen Abfragen nutzten keine dieser Formen,
war falsch; sie war aus den gleichen Ergebnissen geschlossen statt an den Abfragen geprüft.

**RDF4J ohne Profil ist an mehr Stellen datenabhängig.** Ein OPTIONAL in einer Gruppe, das eine auch außen gebundene
Variable bindet, verliert im Hash-Join die Zeilen ohne Treffer, je nach Join-Reihenfolge; das Profil liefert stabil
das SPARQL-Ergebnis. MINUS mit Mustern dahinter ist ohne Profil ebenfalls datenabhängig. Ursache: RDF4J isoliert eine
Gruppe mit Scope nur, wenn sie im Join zuerst oder zuletzt steht, und der Scope einer Gruppe, die ein reiner Join ist
oder deren FILTER verschoben wird, geht verloren.

**Potenzial für die Übersichten:** umgesetzt als Prototyp, siehe Nachtrag 6. Kleiner und offen:
`PathAwareEvaluationStatistics` greift nur, wenn der Pfad direkt Join-Argument ist, nicht in einem UNION-Zweig oder
OPTIONAL.

## Nachtrag 01.12. (6): Planung mit den Bindungen der BIND-Gruppen (Prototyp)

Im Plan der Prozessübersicht entfielen rund 1,0 von 1,6 s (mit Zeitmessung) auf den Stoff-Block: Er begann je
Prozess bei allen 1.963 Stoffen (347.900 Zeilen) statt bei `?Process lns:hasFirstEC_Number ?EC_tmp`. Zwei Ursachen,
beide im Join-Planer von RDF4J 4.3, und je ein Baustein im Profil `*_RDF4J_OPTIMIZED` (denkbares-SemanticCore,
`optimizer/`):

- **`BoundJoinReplanner`:** RDF4J stellt Join-Argumente mit BIND und Unterabfragen an den Anfang und plant ihr
  Inneres sowie die Reihenfolge der übrigen Argumente mit den Bindungen vom Eingang des Joins
  (`QueryJoinOptimizer.optimizePriorityJoin`), als bänden die vorderen Argumente nichts. Zur Laufzeit bekommt jedes
  Argument aber die Bindungen aller Argumente vor ihm. Der Baustein läuft direkt nach dem `QueryJoinOptimizer`, geht
  den Plan mit den tatsächlich gebundenen Variablen durch und lässt RDF4J die Teile hinter solchen Argumenten neu
  planen. Dazu hängt er den Teil als rechte Seite eines OPTIONAL ein, dessen linke Seite genau diese Variablen
  bindet; das ist die Stelle, an der der `QueryJoinOptimizer` gebundene Variablen übernimmt.
- **`InnerBindRelocator`:** RDF4J wertet alles, was vor einem BIND steht, immer zuerst aus. In der Stoff-Gruppe steht
  `BIND(CONCAT(...) AS ?Name)` zwischen den Stoff-Mustern und den EC-Mustern, also kamen immer erst alle Stoffe. Der
  Baustein setzt ein BIND zwischen den Mustern seiner Gruppe an deren Ende, wenn nichts dahinter seine Variable
  nutzt. Es bleibt stehen, wenn ein anderer Teil der Gruppe ein BIND enthält oder eine Unterabfrage ist (sonst
  änderte sich, was RDF4J zuerst auswertet), wenn eine Eingabe erst dahinter sicher gebunden wird, und es verlässt
  seine Gruppe nicht. Die leeren BIND-Knoten des `UnboundBindRelocator` bleiben als Grenze stehen.

Beide ändern nur die Reihenfolge innerhalb von Joins. Gemessen im Harness `rdf4j-vs-graphdb-material/bench-harness/`
auf dem neu exportierten skalierten Wiki (265.339 Statements; alle 89 `%%Sparql`-Abfragen plus die sechs Übersichten
in der Prod-Form; je 2 Aufwärmläufe, Median aus 5):

| Abfrage | Stand `4861166` | nur `BoundJoinReplanner` | beide Bausteine | GraphDB (Wiki-Benchmark) |
|---|---|---|---|---|
| Prozessübersicht (Fixture-Form) | 735 ms | 814 ms | 172–220 ms | 190 ms |
| Prozessübersicht (Prod-Form) | 755 ms | 763 ms | 175 ms | – |
| Gantt-Übersichten, 5 Seiten (Fixture-Form) | 604–679 ms | 643–844 ms | 134–228 ms | 150–260 ms |
| Gantt-Übersichten, 5 Seiten (Prod-Form) | 679–712 ms | 649–743 ms | 137–150 ms | – |
| Suche, alte UNION-Form | 4.995 ms | 6 ms | 5–7 ms | 20 ms |
| Stoffgruppen | 84 ms | 92 ms | 87–89 ms | 40 ms |
| alle 95 Abfragen | 15,6 s | 10,9 s | 2,7–2,9 s | (1,5 s für 84) |

- **Ergebnisse:** Für alle 94 auswertbaren Abfragen wertgleich zum Stand vorher (Hash der sortierten Zeilen). Im
  `review-difftest` ist die Spalte des Profils in allen 44 Läufen unverändert.
- **Planungsaufwand:** Summe über die 95 Abfragen 219 → 271 ms, bei den großen Übersichten +2,5 ms je Abfrage.
- **Tests:** `JoinPlanningOptimizersTest` (8 Tests auf der Algebra, der Planer mit festen Kardinalitäten),
  `ScopeOptimizedConfigTest` um das Muster der Übersichten ergänzt; 32 Tests des Moduls grün.
- **Suche nach solchen BINDs:** Ein kleines Programm hat alle 95 Abfragen nach BINDs durchsucht, die eine Variable
  lesen, die vor ihnen in ihrer Gruppe nicht gebunden ist: 10 werden später in der Gruppe gebunden (`?EC_tmp`, Fall
  des `UnboundBindRelocator`), 80 nur außerhalb (`?ProcessLabel`, siehe Nachtrag 5), 12 nirgends.
- **Nicht gemessen:** im laufenden Wiki mit `%%SparqlBenchmark`, GraphDB im selben Harness, `KnowSECHeadlessTest`.
- **Korrektheit, Maßstab GraphDB:** Kein Ergebnis wird verlässlich schlechter. Ob ein BIND eine äußere Variable
  sieht, hängt davon ab, was vor ihm ausgewertet wird. Die Reihenfolge der Argumente mit BIND (Reihenfolge der
  Abfrage) bleibt unverändert, also auch alles, was sich darauf stützt, etwa `?Prozess` in den Übersichten. Der
  `InnerBindRelocator` lässt ein BIND stehen, sobald ein anderer Teil der Gruppe in beliebiger Tiefe ein BIND oder
  eine Unterabfrage enthält; wo er verschiebt, sehen spätere BINDs höchstens mehr Variablen als vorher. Anders
  ausfallen kann nur, was schon bisher von der Join-Reihenfolge abhing (Nachtrag 5, dritte Zeile der Tabelle), und
  zwar in beide Richtungen.
- **Laufzeit:** Wo eine BIND-Grenze zufällig geholfen hat, kann ein Plan schlechter werden; unter den 95 Abfragen
  kam das nicht vor. Umgekehrt sind die Übersichten nicht mehr auf das BIND hinter der Prozess-UNION angewiesen
  (ohne es 0,3–0,4 s statt 5,9 s, siehe Nachtrag 5).
- **Nachfahren:** `bench-harness/export-ontology.sh <dir>` skaliert das Test-Wiki, startet es mit eigener War-Kopie,
  lädt die Ontologie und stoppt es; `run-bench.sh <dir> <label> [vergleich]` misst den Stand des Checkouts.
  `summary-*.tsv` sind die Rohdaten der Tabelle. Zwei Exporte desselben Wikis unterscheiden sich um ein Dutzend
  Statements, deshalb immer auf demselben Export vergleichen.

## Nachtrag 01.12. (7): CBX-Wikis, indizierter MINUS, fehlende Typen

Die Profile `*_RDF4J_OPTIMIZED` am Taurok-Wiki und an einem synthetischen CBX-Wiki (4 Varianten, 751.600 Statements)
gemessen, mit `RulesetDumpTest` (KnowWE-SSP, KnowWE-Plugin-CBX; Rulesets per
`-Dknowwe.ontology.ruleset.override`, siehe `KnowWE-Plugin-CBX/documentation/ruleset-vergleich.md`). Die
Seite „TSM Checks“ (Taurok-Wiki) bzw. „Terminology Checks“ (Dev-Wiki) hat 15 Prüfabfragen.

- **Warum der Optimizer dort kaum hilft:** Die Zeit steckt in MINUS, nicht in BIND-Gruppen. RDF4J 4.3 vergleicht in
  `SPARQLMinusIteration` jede linke Lösung mit jeder rechten. Die Abfrage `all-languages` (zwei MINUS) braucht
  2,7 s; 2,3 s davon sind die Eigenzeit eines Difference-Knotens (13.200 × 2.700 Lösungen). GraphDB: 0,38 s.
- **`IndexedMinusIteration`** (neu im Profil, `optimizer/`): indiziert die rechten Lösungen nach einer Variable, die
  in allen gebunden ist, und vergleicht eine linke Lösung nur mit den rechten gleichen Werts; bindet sie keine
  solche Variable, vergleicht sie wie bisher mit allen. Das Ergebnis ist dasselbe wie bei RDF4J
  (`IndexedMinusIterationTest`: Zufallsvergleich gegen `SPARQLMinusIteration`, schlägt bei einer absichtlich
  falschen Variante an). `all-languages`: 2,7 s → 0,08 s. Alle Wiki-Abfragen, Summe über die Varianten:

| Wiki | GraphDB `OWL_HORST_OPTIMIZED` | `RDFS_RDF4J_OPTIMIZED` vorher | mit indiziertem MINUS |
|---|---|---|---|
| Taurok (2 Varianten, 17 Abfragen je Variante) | 1,6 s | 3,9 s | 0,63 s |
| synthetisch (4 Varianten) | 4,0 s | 11–12 s | 1,7 s |

  Ergebnisse aller Abfragen unverändert. Die KnowSEC-Übersichten enthalten kein MINUS, dort ändert sich nichts.
  Gemessen mit Assertions, was nur RDF4J bremst (siehe Nachtrag 8).
- **Für CBX trotzdem nicht einsetzbar:** Die Ontologie definiert `ssc:type rdfs:subPropertyOf rdf:type` und
  `ssc:subClassOf rdfs:subPropertyOf rdfs:subClassOf`. GraphDB leitet daraus `?x rdf:type ssc:Concept` ab, die
  RDF4J-Inferenzer (`RDFS_RDF4J*`, `RDFS_PLUS_RDF4J`) nicht. Der ConceptStore (`SSMSparqlConceptStore`, Basisabfrage
  `?concept a ssc:Concept`) findet dann 0 statt 6.771 (Taurok) bzw. 8.507 Konzepte. CI-Tests, Wissensbasen und die
  meisten `%%Sparql`-Abfragen merken das nicht. Für CBX bleibt `RDFSPLUS_OPTIMIZED` (GraphDB) die Wahl.
- **Commits:** 0,1–0,8 s statt 3–5 s je Variante; der Full-Compile des synthetischen Wikis wird dadurch nur von
  14–15 s auf 11–13 s kürzer, weil danach der d3web-Compile die Dauer bestimmt.
- **ConceptStore-Abfragen** (89 je Ontologie): unter GraphDB und RDF4J gleich schnell (0,3–0,4 s); auf von GraphDB
  inferierten Daten in einem reinen RDF4J-Store 0,44 s ohne, 0,31 s mit den Optimizern.

## Nachtrag 01.12. (8): OWL-Horst ohne GraphDB, FILTER in EXISTS

**`OWL_HORST_RDF4J_OPTIMIZED`** (und `OWL_HORST_RDF4J_OPTIMIZED_WITH_PROPERTY_CHAINS`): ein MemoryStore mit dem
Profil der `*_RDF4J_OPTIMIZED`-Configs und einem eigenen Inferenzer in denkbares-SemanticCore,
`inference/rules/`. `PieRuleSet` liest Regeldateien im `.pie`-Format von GraphDB; die beiden Dateien unter
`src/main/resources/com/denkbares/semanticcore/inference/rules/` sind aus
`builtin_Rules-horst-optimized-with-property-chains.pie` (denkbares-SemanticCore-Plugin-GraphDB) übernommen, plus
Regel `rdf1` (jedes Prädikat ist `rdf:Property`), die GraphDB intern anwendet. `RuleEngine` wendet die Regeln
vorwärts an (semi-naiv, eigene Indizes je Prädikat und Hilfskontext), `RuleSetInferencer` hängt das als Sail-Schicht
vor den Store. Hinzufügen und Entfernen sind inkrementell, Entfernen per Delete and Rederive (Beschreibung, Fallen
und Tests: `denkbares-Commons/denkbares-SemanticCore/documentation/regel-engine.md`). Damit findet der ConceptStore auch
ohne GraphDB alle Konzepte (Nachtrag 7). Vergleich mit GraphDB an den CBX-Wikis:
`KnowWE-SSP/KnowWE-Plugin-CBX/documentation/ruleset-vergleich.md`. Tests: `RuleSetInferencerTest`.

**FILTER mit äußerer Variable in (NOT) EXISTS.** Einziger Ergebnisunterschied danach war TSM-Check #8 im
Taurok-Wiki: `FILTER NOT EXISTS { ?item ssc:subComponentOf/rdf:type ssc:Adapter . FILTER (?type = ssc:Wire) }`,
`?type` außen gebunden. Der `CompareOptimizer` von RDF4J macht aus `?type = ssc:Wire` ein `sameTerm`, der
`SameTermFilterOptimizer` ersetzt den Filter dann durch eine leere Menge, weil die Gruppe `?type` nicht bindet. SPARQL
setzt bei EXISTS aber die Werte der äußeren Lösung ein. Neu im Profil: `ExistsAwareSameTermFilterOptimizer` lässt
solche Filter innerhalb von EXISTS stehen, RDF4J wertet sie zur Laufzeit mit den äußeren Bindungen aus. Szenarien:
`rdf4j-vs-graphdb-material/review-difftest/scen/exists/`.

| Abfrageform | RDF4J | Profil | GraphDB |
|---|---|---|---|
| `FILTER (?x = <iri>)`, `sameTerm`, `IN` in (NOT) EXISTS, `?x` nur außen gebunden | Filter nie erfüllt | wie SPARQL | Filter ignoriert, also immer erfüllt |
| `!=`, `>`, `bound()` in (NOT) EXISTS, Variable nur außen gebunden | wie SPARQL | wie SPARQL | wie SPARQL |

TSM-Check #8: RDF4J 89 Zeilen, Profil und GraphDB 0. Alle 89 sind Wires unter Adaptern, deshalb stimmen Profil und
GraphDB hier überein. Fände die Abfrage auch andere Typen unter Adaptern, ließe GraphDB sie fälschlich weg (Szenario
`e01`: der Socket am Adapter). Test: `ScopeOptimizedConfigTest.notExistsSeesOuterVariableInFilter`.

Upstream: Der Fehler steckt auch noch in RDF4J 5.3.2 und ist mit Issue
[GH-6506](https://github.com/eclipse-rdf4j/rdf4j/issues/6506) / PR
[#6520](https://github.com/eclipse-rdf4j/rdf4j/pull/6520) behoben, am 30.11.2026 in `main` gemergt (Milestone 6.2.0,
noch in keinem Release; 6.2.0-M4 ist älter). Nach einem Update auf ein Release mit dem Fix kann
`ExistsAwareSameTermFilterOptimizer` entfallen.

**Assertions verfälschen Zeitvergleiche zulasten von RDF4J.** Sind Assertions an (Surefire schaltet sie ein, keine
unserer POMs schaltet sie ab), hängt RDF4J hinter jeden Optimierer einen `ParentReferenceChecker`, der den
Abfragebaum per Java-Serialisierung kopiert; unsere Factory übernimmt diese Liste. GraphDB merkt davon nichts.
Gemessen am Taurok-Wiki mit `OWL_HORST_RDF4J_OPTIMIZED`, mit / ohne Assertions: alle `%%Sparql` 0,91–0,97 / 0,76 s,
ConceptStore-Aufbau je Variante 9,6–10,8 / 1,1–1,6 s; GraphDB 1,64–1,71 / 1,68 s und 1,8–2,7 / 1,9–2,7 s.
- **Mit Assertions** liefen alle Messungen über `RulesetDumpTest`: die Zahlen von Nachtrag 7 (Taurok 0,63 s, synthetisch
  1,7 s) und die Zeiten in `KnowWE-Plugin-CBX/documentation/ruleset-vergleich.md` vom 23.11. RDF4J ist dort also eher
  zu langsam dargestellt; die Commit-Zeiten betrifft es kaum (kein Abfrage-Optimierer im Commit).
- **Ohne Assertions:** `bench-harness`, `review-difftest`, der Wiki-Benchmark über Tomcat (`start-bench-wiki.sh`) und
  Albrechts Turm-Aufzeichnungen (JVM-Argumente in der JFR: nur `-Xmx25g` und der Debugger `-agentlib:jdwp`).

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
