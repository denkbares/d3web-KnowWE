import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.vocabulary.XSD;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.query.explanation.Explanation;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.manager.LocalRepositoryManager;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.sail.memory.MemoryStore;

/**
 * Runs every *.rq of the given scenario directories (each with a data.ttl) against plain RDF4J, the optimized RDF4J
 * config and GraphDB, and prints the sorted rows per store with a verdict.
 * Flags: -Dwork=dir -Dnographdb=true -Dexplain=name1,name2|all -Donly=substring -Drows=false
 */
public class DiffTest {

	public static void main(String[] args) throws Exception {
		Path work = Path.of(System.getProperty("work", "work")).resolve("run-" + System.currentTimeMillis());
		boolean withGraphDB = !Boolean.getBoolean("nographdb");
		String explain = System.getProperty("explain", "");
		String only = System.getProperty("only", "");
		boolean printRows = !"false".equals(System.getProperty("rows"));
		LocalRepositoryManager manager = new LocalRepositoryManager(work.toFile());
		manager.init();
		int diffs = 0;
		for (String arg : args) {
			Path scenario = Path.of(arg);
			String id = scenario.getFileName().toString().replaceAll("[^A-Za-z0-9]", "");
			Map<String, Repository> repos = new LinkedHashMap<>();
			Repository std = new SailRepository(new MemoryStore());
			std.init();
			repos.put("std", std);
			manager.addRepositoryConfig(new com.denkbares.semanticcore.config.RdfRdf4jOptimizedConfig()
					.createRepositoryConfig("opt" + id, "opt" + id, new HashMap<>()));
			repos.put("opt", manager.getRepository("opt" + id));
			if (withGraphDB) {
				manager.addRepositoryConfig(new com.denkbares.semanticcore.graphdb.RdfGraphDBConfig()
						.createRepositoryConfig("gdb" + id, "gdb" + id, new HashMap<>()));
				repos.put("gdb", manager.getRepository("gdb" + id));
			}
			for (Repository repo : repos.values()) {
				try (RepositoryConnection c = repo.getConnection()) {
					c.begin();
					c.add(scenario.resolve("data.ttl").toFile(), RDFFormat.TURTLE);
					c.commit();
				}
			}
			List<Path> queries;
			try (Stream<Path> files = Files.list(scenario)) {
				queries = files.filter(p -> p.toString().endsWith(".rq")).sorted().toList();
			}
			System.out.println("######## scenario " + scenario.getFileName());
			for (Path file : queries) {
				String name = file.getFileName().toString().replace(".rq", "");
				if (!only.isEmpty() && !name.contains(only)) continue;
				String query = Files.readString(file);
				Map<String, List<String>> results = new LinkedHashMap<>();
				Map<String, Long> times = new LinkedHashMap<>();
				for (Map.Entry<String, Repository> entry : repos.entrySet()) {
					long t = System.nanoTime();
					results.put(entry.getKey(), run(entry.getValue(), query));
					times.put(entry.getKey(), (System.nanoTime() - t) / 1_000_000);
				}
				List<String> verdict = new ArrayList<>();
				if (!results.get("std").equals(results.get("opt"))) verdict.add("opt!=std");
				if (withGraphDB) {
					if (!results.get("gdb").equals(results.get("opt"))) verdict.add("opt!=gdb");
					if (!results.get("gdb").equals(results.get("std"))) verdict.add("std!=gdb");
				}
				if (!verdict.isEmpty()) diffs++;
				System.out.println("=== " + name + "  " + (verdict.isEmpty() ? "SAME" : "DIFF " + verdict) + "  " + times);
				if (printRows) {
					results.forEach((store, rows) -> System.out.println("   " + store + " (" + rows.size() + "): "
							+ (rows.size() > 12 ? rows.subList(0, 12) + " ..." : rows)));
				}
				else {
					results.forEach((store, rows) -> System.out.println("   " + store + ": " + rows.size() + " rows"));
				}
				if (explain.equals("all") || List.of(explain.split(",")).contains(name)) {
					for (String store : List.of("std", "opt")) {
						try (RepositoryConnection c = repos.get(store).getConnection()) {
							System.out.println("--- plan " + store + "\n"
									+ c.prepareTupleQuery(QueryLanguage.SPARQL, query).explain(Explanation.Level.Optimized));
						}
					}
				}
			}
		}
		System.out.println("######## " + diffs + " queries differ");
		System.exit(0);
	}

	private static List<String> run(Repository repo, String query) {
		List<String> rows = new ArrayList<>();
		try (RepositoryConnection c = repo.getConnection()) {
			TupleQuery tupleQuery = c.prepareTupleQuery(QueryLanguage.SPARQL, query);
			tupleQuery.setMaxExecutionTime(120);
			try (TupleQueryResult result = tupleQuery.evaluate()) {
				List<String> names = new ArrayList<>(result.getBindingNames());
				Collections.sort(names);
				while (result.hasNext()) {
					BindingSet bindings = result.next();
					StringBuilder row = new StringBuilder("(");
					for (String name : names) {
						if (!bindings.hasBinding(name)) continue;
						if (row.length() > 1) row.append(' ');
						row.append(name).append('=').append(format(bindings.getValue(name)));
					}
					rows.add(row.append(')').toString());
				}
			}
		}
		catch (Exception e) {
			rows.add("ERROR " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' '));
		}
		Collections.sort(rows);
		return rows;
	}

	private static String format(Value value) {
		if (value instanceof IRI iri) return iri.stringValue().replace("http://example.org/", "ex:");
		if (value instanceof Literal literal) {
			if (literal.getLanguage().isPresent()) return '"' + literal.getLabel() + "\"@" + literal.getLanguage().get();
			if (XSD.STRING.equals(literal.getDatatype())) return '"' + literal.getLabel() + '"';
			return literal.getLabel();
		}
		return value.stringValue();
	}
}
