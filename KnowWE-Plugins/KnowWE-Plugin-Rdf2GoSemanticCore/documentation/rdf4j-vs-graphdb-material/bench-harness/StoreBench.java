import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.vocabulary.XSD;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.manager.LocalRepositoryManager;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;

import com.denkbares.semanticcore.config.RepositoryConfig;

/**
 * Measures one repository config (rule set) of the SemanticCore, RDF4J or GraphDB, outside of the wiki: loading the
 * explicit statements of an exported ontology (with inference), size, heap after GC, every query (warm-up runs, then
 * the median of the measured runs, plus the sorted rows for a comparison by value) and incremental changes (removing
 * and re-adding a few statements and the statements of one page).
 * Usage: java StoreBench <config class simple name> ontology.nt outDir query.rq...
 * (-Dwarmup=2 -Druns=5 -Dtimeout=120 -Dpage=P9001032). Run without -ea: assertions slow down RDF4J only.
 */
public class StoreBench {

	public static void main(String[] args) throws Exception {
		String configName = args[0];
		Path out = Path.of(args[2]);
		Files.createDirectories(out);
		int warmup = Integer.getInteger("warmup", 2);
		int runs = Integer.getInteger("runs", 5);
		int timeout = Integer.getInteger("timeout", 120);
		String page = System.getProperty("page", "P9001032");
		boolean assertions = false;
		assert assertions = true;

		RepositoryConfig config = instantiate(configName);
		LocalRepositoryManager manager = new LocalRepositoryManager(out.resolve("repository").toFile());
		manager.init();
		manager.addRepositoryConfig(config.createRepositoryConfig("bench", "bench", new HashMap<>()));
		Repository repository = manager.getRepository("bench");
		List<String> store = new ArrayList<>();
		store.add("config\t" + config.getName());
		store.add("assertions\t" + assertions);
		List<String> summary = new ArrayList<>();
		long total = 0;
		try (RepositoryConnection connection = repository.getConnection()) {
			Model model;
			try (FileInputStream in = new FileInputStream(args[1])) {
				model = Rio.parse(in, "", RDFFormat.NTRIPLES);
			}
			long start = System.nanoTime();
			connection.begin();
			connection.add(model);
			connection.commit();
			store.add("load_ms\t" + ms(start));
			store.add("explicit\t" + model.size());
			long all = count(connection);
			store.add("statements\t" + all);
			System.gc();
			Thread.sleep(300);
			System.gc();
			store.add("heap_mb\t" + (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024));
			System.out.println(config.getName() + ": " + store.subList(2, store.size()));

			for (int i = 3; i < args.length; i++) {
				String name = Path.of(args[i]).getFileName().toString().replace(".rq", "");
				String query = Files.readString(Path.of(args[i]));
				String line;
				try {
					for (int w = 0; w < warmup; w++) run(connection, query, timeout);
					long[] times = new long[runs];
					List<String> rows = null;
					for (int r = 0; r < runs; r++) {
						long t = System.nanoTime();
						rows = run(connection, query, timeout);
						times[r] = (System.nanoTime() - t) / 100_000;
					}
					Arrays.sort(times);
					total += times[runs / 2];
					Files.write(out.resolve(name + ".rows"), rows);
					line = String.format("%s\t%.1f\t%.1f\t%d\t%s", name, times[runs / 2] / 10.0, times[0] / 10.0, rows.size(), hash(rows));
				}
				catch (Throwable e) {
					line = name + "\tERROR " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
				}
				summary.add(line);
			}
			store.add("queries_ms\t" + total / 10);

			// incremental changes: a few statements of the page, and everything that mentions the page
			List<Statement> pageStatements = new ArrayList<>();
			for (Statement statement : model) {
				if (statement.getSubject() instanceof BNode || statement.getObject() instanceof BNode) continue;
				if (statement.getSubject().stringValue().endsWith("page=" + page)
						|| (statement.getObject() instanceof IRI && statement.getObject().stringValue().endsWith("page=" + page))) {
					pageStatements.add(statement);
				}
			}
			store.add("page_statements\t" + pageStatements.size());
			measureChange(connection, pageStatements.subList(0, Math.min(8, pageStatements.size())), "few", store);
			measureChange(connection, pageStatements, "page", store);
			store.add("statements_after_changes\t" + count(connection));
		}
		Files.write(out.resolve("summary.tsv"), summary);
		Files.write(out.resolve("store.tsv"), store);
		System.out.println(config.getName() + ": " + summary.size() + " queries, sum of medians " + total / 10 + " ms; "
				+ store.subList(store.size() - 6, store.size()));
		repository.shutDown();
		manager.shutDown();
		System.exit(0);
	}

	private static void measureChange(RepositoryConnection connection, List<Statement> statements, String label, List<String> store) {
		int repetitions = 6; // the first one is the warm-up
		long[] remove = new long[repetitions - 1];
		long[] add = new long[repetitions - 1];
		for (int i = 0; i < repetitions; i++) {
			long start = System.nanoTime();
			connection.begin();
			connection.remove(statements);
			connection.commit();
			long removed = System.nanoTime();
			connection.begin();
			connection.add(statements);
			connection.commit();
			long added = System.nanoTime();
			if (i > 0) {
				remove[i - 1] = (removed - start) / 10_000;
				add[i - 1] = (added - removed) / 10_000;
			}
		}
		Arrays.sort(remove);
		Arrays.sort(add);
		store.add(String.format("remove_%s_ms\t%.2f", label, remove[remove.length / 2] / 100.0));
		store.add(String.format("add_%s_ms\t%.2f", label, add[add.length / 2] / 100.0));
	}

	private static RepositoryConfig instantiate(String simpleName) throws Exception {
		for (String pkg : List.of("com.denkbares.semanticcore.config.", "com.denkbares.semanticcore.graphdb.")) {
			try {
				return (RepositoryConfig) Class.forName(pkg + simpleName).getDeclaredConstructor().newInstance();
			}
			catch (ClassNotFoundException ignore) {
			}
		}
		throw new IllegalArgumentException("no repository config class " + simpleName);
	}

	private static long count(RepositoryConnection connection) {
		try (TupleQueryResult result = connection.prepareTupleQuery(QueryLanguage.SPARQL,
				"SELECT (COUNT(*) AS ?count) WHERE { ?s ?p ?o }").evaluate()) {
			return ((Literal) result.next().getValue("count")).longValue();
		}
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
					row.append(name).append('=').append(format(bindings.getValue(name))).append('\t');
				}
				rows.add(row.toString());
			}
		}
		Collections.sort(rows);
		return rows;
	}

	private static String format(Value value) {
		if (value == null) return "";
		if (value instanceof BNode) return "_:b";
		if (value instanceof Literal literal && literal.getLanguage().isEmpty() && XSD.STRING.equals(literal.getDatatype())) {
			return '"' + literal.getLabel() + '"';
		}
		return value.toString();
	}

	private static String hash(List<String> rows) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-1");
		for (String row : rows) digest.update((row + "\n").getBytes());
		return HexFormat.of().formatHex(digest.digest()).substring(0, 12);
	}

	private static long ms(long start) {
		return (System.nanoTime() - start) / 1_000_000;
	}
}
