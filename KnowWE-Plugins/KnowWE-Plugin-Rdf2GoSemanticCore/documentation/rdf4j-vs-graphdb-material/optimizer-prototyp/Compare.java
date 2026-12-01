import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.query.algebra.Projection;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.AbstractQueryModelNode;
import org.eclipse.rdf4j.query.algebra.evaluation.EvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizerPipeline;
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategyFactory;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.StandardQueryOptimizerPipeline;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.explanation.Explanation;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.manager.LocalRepositoryManager;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.sail.memory.MemoryStore;

/**
 * Runs all given queries against one store and writes, per query, time, row count and a hash of the sorted result
 * rows (plus the rows themselves) so that stores can be compared value by value.
 * <p>
 * Usage: java Compare.java (std|opt|graphdb) ontology.nt outDir query.rq...
 */
public class Compare {

	public static void main(String[] args) throws Exception {
		String mode = args[0];
		Path out = Path.of(args[2]);
		Files.createDirectories(out);
		Repository repo = createRepository(mode, out);
		int timeout = Integer.getInteger("timeout", 120);
		boolean explain = Boolean.getBoolean("explain");
		List<String> summary = new ArrayList<>();
		try (RepositoryConnection c = repo.getConnection()) {
			long t = System.nanoTime();
			c.begin();
			c.add(new File(args[1]), RDFFormat.NTRIPLES);
			c.commit();
			System.out.println(mode + ": loaded " + c.size() + " statements in " + ms(t) + " ms");
			for (int i = 3; i < args.length; i++) {
				String name = Path.of(args[i]).getFileName().toString();
				String q = Files.readString(Path.of(args[i]));
				String line;
				try {
					// one warm-up, then the measured run
					run(c, q, timeout);
					t = System.nanoTime();
					List<String> rows = run(c, q, timeout);
					long time = ms(t);
					Files.write(out.resolve(name + ".rows"), rows);
					line = String.format("%s\t%d ms\t%d rows\t%s", name, time, rows.size(), hash(rows));
					if (explain) {
						TupleQuery query = c.prepareTupleQuery(QueryLanguage.SPARQL, q);
						query.setMaxExecutionTime(timeout);
						Files.writeString(out.resolve(name + ".plan.txt"), query.explain(Explanation.Level.Timed).toString());
					}
				}
				catch (Exception e) {
					line = name + "\tERROR " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
				}
				System.out.println(line);
				summary.add(line);
			}
		}
		Files.write(out.resolve("summary.tsv"), summary);
		repo.shutDown();
		System.exit(0);
	}

	private static Repository createRepository(String mode, Path out) throws Exception {
		switch (mode) {
			case "std":
				return new SailRepository(new MemoryStore());
			case "opt": {
				MemoryStore store = new MemoryStore();
				store.setEvaluationStrategyFactory(Boolean.getBoolean("prototype") ? new ScopeOptimizingStrategyFactory() : new com.denkbares.semanticcore.optimizer.ScopeOptimizingEvaluationStrategyFactory());
				return new SailRepository(store);
			}
			case "graphdb": {
				File dir = out.resolve("graphdb-repos").toFile();
				LocalRepositoryManager manager = new LocalRepositoryManager(dir);
				manager.init();
				org.eclipse.rdf4j.repository.config.RepositoryConfig config =
						new com.denkbares.semanticcore.graphdb.RdfGraphDBConfig().createRepositoryConfig("bench", "bench", new HashMap<>());
				manager.addRepositoryConfig(config);
				return manager.getRepository("bench");
			}
			default:
				throw new IllegalArgumentException(mode);
		}
	}

	private static List<String> run(RepositoryConnection c, String q, int timeout) {
		TupleQuery query = c.prepareTupleQuery(QueryLanguage.SPARQL, q);
		query.setMaxExecutionTime(timeout);
		List<String> rows = new ArrayList<>();
		try (TupleQueryResult r = query.evaluate()) {
			List<String> names = new ArrayList<>(r.getBindingNames());
			Collections.sort(names);
			while (r.hasNext()) {
				BindingSet b = r.next();
				StringBuilder sb = new StringBuilder();
				for (String n : names) {
					Value v = b.getValue(n);
					sb.append(n).append('=').append(v == null ? "" : v instanceof BNode ? "_:b" : v.toString()).append('\t');
				}
				rows.add(sb.toString());
			}
		}
		Collections.sort(rows);
		return rows;
	}

	private static String hash(List<String> rows) throws Exception {
		MessageDigest md = MessageDigest.getInstance("SHA-1");
		for (String row : rows) md.update((row + "\n").getBytes());
		return HexFormat.of().formatHex(md.digest()).substring(0, 12);
	}

	private static long ms(long start) {
		return (System.nanoTime() - start) / 1_000_000;
	}

	/**
	 * Uses the standard RDF4J optimizer pipeline, but runs {@link ScopeChangeRemover} first.
	 */
	public static class ScopeOptimizingStrategyFactory extends DefaultEvaluationStrategyFactory {
		@Override
		public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource, EvaluationStatistics statistics) {
			EvaluationStrategy strategy = super.createEvaluationStrategy(dataset, tripleSource, statistics);
			List<QueryOptimizer> optimizers = new ArrayList<>();
			optimizers.add(new ScopeChangeRemover());
			new StandardQueryOptimizerPipeline(strategy, tripleSource, statistics).getOptimizers().forEach(optimizers::add);
			QueryOptimizerPipeline pipeline = () -> optimizers;
			strategy.setOptimizerPipeline(pipeline);
			return strategy;
		}
	}

	/**
	 * Removes the "new scope" marker that the SPARQL parser puts on groups containing BIND/FILTER etc., except for
	 * sub-selects. Without the marker, RDF4J passes the bindings of the outer join into the group (like GraphDB
	 * does), instead of evaluating the group on its own and joining afterward.
	 */
	public static class ScopeChangeRemover implements QueryOptimizer {
		static final boolean DEBUG = Boolean.getBoolean("scope.debug");

		@Override
		public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
			int[] removed = { 0 };
			tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
				@Override
				protected void meetNode(QueryModelNode node) {
					if (node instanceof AbstractQueryModelNode n && n.isVariableScopeChange() && !(node instanceof Projection)) {
						n.setVariableScopeChange(false);
						removed[0]++;
					}
					super.meetNode(node);
				}
			});
			if (DEBUG) System.out.println("  scope changes removed: " + removed[0]);
		}
	}
}
