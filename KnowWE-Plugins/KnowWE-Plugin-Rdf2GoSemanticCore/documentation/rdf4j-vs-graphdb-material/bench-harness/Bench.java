import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.query.explanation.Explanation;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.sail.memory.MemoryStore;

/**
 * Loads the ontology into an RDF4J memory store with the ScopeOptimizingEvaluationStrategyFactory found on the class
 * path (or plain RDF4J with -Dplain=true) and runs every query: warm-up runs, then measured runs; writes the median,
 * the row count and a hash of the sorted rows, so that two versions of the optimizers can be compared.
 * Usage: java Bench ontology.nt outDir query.rq...   (-Dwarmup=2 -Druns=5 -Dtimeout=120 -Dexplain=name,name)
 */
public class Bench {

	public static void main(String[] args) throws Exception {
		Path out = Path.of(args[1]);
		Files.createDirectories(out);
		int warmup = Integer.getInteger("warmup", 2);
		int runs = Integer.getInteger("runs", 5);
		int timeout = Integer.getInteger("timeout", 120);
		List<String> explain = Arrays.asList(System.getProperty("explain", "").split(","));
		MemoryStore store = new MemoryStore();
		if (!Boolean.getBoolean("plain")) {
			store.setEvaluationStrategyFactory(new com.denkbares.semanticcore.optimizer.ScopeOptimizingEvaluationStrategyFactory());
		}
		Repository repository = new SailRepository(store);
		List<String> summary = new ArrayList<>();
		long total = 0;
		try (RepositoryConnection connection = repository.getConnection()) {
			connection.begin();
			connection.add(new File(args[0]), RDFFormat.NTRIPLES);
			connection.commit();
			System.out.println("loaded " + connection.size() + " statements");
			for (int i = 2; i < args.length; i++) {
				String name = Path.of(args[i]).getFileName().toString().replace(".rq", "");
				String query = Files.readString(Path.of(args[i]));
				String line;
				try {
					for (int w = 0; w < warmup; w++) run(connection, query, timeout);
					long[] times = new long[runs];
					List<String> rows = null;
					for (int r = 0; r < runs; r++) {
						long start = System.nanoTime();
						rows = run(connection, query, timeout);
						times[r] = (System.nanoTime() - start) / 100_000;
					}
					Arrays.sort(times);
					long median = times[runs / 2];
					total += median;
					Files.write(out.resolve(name + ".rows"), rows);
					line = String.format("%s\t%.1f\t%.1f\t%d\t%s", name, median / 10.0, times[0] / 10.0, rows.size(), hash(rows));
					if (explain.contains(name) || explain.contains("all")) {
						TupleQuery tupleQuery = connection.prepareTupleQuery(QueryLanguage.SPARQL, query);
						tupleQuery.setMaxExecutionTime(timeout);
						Files.writeString(out.resolve(name + ".plan.txt"), tupleQuery.explain(Explanation.Level.Timed).toString());
					}
				}
				catch (Throwable e) {
					line = name + "\tERROR " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
				}
				summary.add(line);
			}
		}
		Files.write(out.resolve("summary.tsv"), summary);
		System.out.println(summary.size() + " queries, sum of medians " + total / 10 + " ms -> " + out);
		repository.shutDown();
		System.exit(0);
	}

	private static List<String> run(RepositoryConnection connection, String query, int timeout) {
		TupleQuery tupleQuery = connection.prepareTupleQuery(QueryLanguage.SPARQL, query);
		tupleQuery.setMaxExecutionTime(timeout);
		List<String> rows = new ArrayList<>();
		try (TupleQueryResult result = tupleQuery.evaluate()) {
			List<String> names = new ArrayList<>(result.getBindingNames());
			Collections.sort(names);
			while (result.hasNext()) {
				BindingSet bindings = result.next();
				StringBuilder row = new StringBuilder();
				for (String name : names) {
					Value value = bindings.getValue(name);
					row.append(name).append('=').append(value == null ? "" : value instanceof BNode ? "_:b" : value.toString()).append('\t');
				}
				rows.add(row.toString());
			}
		}
		Collections.sort(rows);
		return rows;
	}

	private static String hash(List<String> rows) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-1");
		for (String row : rows) digest.update((row + "\n").getBytes());
		return HexFormat.of().formatHex(digest.digest()).substring(0, 12);
	}
}
