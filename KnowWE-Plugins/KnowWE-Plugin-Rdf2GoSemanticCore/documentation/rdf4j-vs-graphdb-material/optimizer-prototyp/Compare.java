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
			case "stats": {
				MemoryStore store = new MemoryStore();
				store.setEvaluationStrategyFactory(new StatsStrategyFactory());
				return new SailRepository(store);
			}
			case "compat": {
				MemoryStore store = new MemoryStore();
				store.setEvaluationStrategyFactory(new CompatStrategyFactory());
				return new SailRepository(store);
			}
			case "lift": {
				MemoryStore store = new MemoryStore();
				store.setEvaluationStrategyFactory(new LiftingStrategyFactory());
				return new SailRepository(store);
			}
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

	/** Scope remover of the SemanticCore, then {@link ExtensionLifter}, then the standard pipeline. */
	public static class LiftingStrategyFactory extends DefaultEvaluationStrategyFactory {
		@Override
		public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource, EvaluationStatistics statistics) {
			EvaluationStrategy strategy = super.createEvaluationStrategy(dataset, tripleSource, statistics);
			List<QueryOptimizer> optimizers = new ArrayList<>();
			optimizers.add(new com.denkbares.semanticcore.optimizer.ScopeChangeRemover());
			optimizers.add(new ExtensionLifter());
			new org.eclipse.rdf4j.query.algebra.evaluation.optimizer.StandardQueryOptimizerPipeline(strategy, tripleSource, statistics).getOptimizers().forEach(optimizers::add);
			strategy.setOptimizerPipeline(() -> optimizers);
			return strategy;
		}
	}

	/**
	 * Join(Extension(X, binds), Y) -> Extension(Join(X, Y), binds), if the binds only use variables of X and Y does
	 * not bind their targets. Afterwards the join optimizer can order the patterns of X and Y together.
	 */
	public static class ExtensionLifter implements QueryOptimizer {
		static int lifted = 0;

		@Override
		public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
			boolean changed = true;
			while (changed) {
				changed = false;
				List<org.eclipse.rdf4j.query.algebra.Join> joins = new ArrayList<>();
				tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
					@Override
					public void meet(org.eclipse.rdf4j.query.algebra.Join node) {
						super.meet(node);
						joins.add(node);
					}
				});
				outer:
				for (org.eclipse.rdf4j.query.algebra.Join join : joins) {
					for (boolean left : new boolean[] { true, false }) {
						TupleExpr arg = left ? join.getLeftArg() : join.getRightArg();
						TupleExpr other = left ? join.getRightArg() : join.getLeftArg();
						if (!(arg instanceof org.eclipse.rdf4j.query.algebra.Extension ext) || ext.isVariableScopeChange()) continue;
						if (!liftable(ext, other)) continue;
						TupleExpr inner = ext.getArg().clone();
						TupleExpr otherClone = other.clone();
						org.eclipse.rdf4j.query.algebra.Join newJoin = left
								? new org.eclipse.rdf4j.query.algebra.Join(inner, otherClone)
								: new org.eclipse.rdf4j.query.algebra.Join(otherClone, inner);
						List<org.eclipse.rdf4j.query.algebra.ExtensionElem> elems = new ArrayList<>();
						for (org.eclipse.rdf4j.query.algebra.ExtensionElem e : ext.getElements()) elems.add(e.clone());
						org.eclipse.rdf4j.query.algebra.Extension liftedExt = new org.eclipse.rdf4j.query.algebra.Extension(newJoin, elems);
						liftedExt.setVariableScopeChange(join.isVariableScopeChange());
						join.replaceWith(liftedExt);
						lifted++;
						changed = true;
						break outer;
					}
				}
			}
		}

		private static boolean liftable(org.eclipse.rdf4j.query.algebra.Extension ext, TupleExpr other) {
			java.util.Set<String> available = new java.util.HashSet<>(ext.getArg().getBindingNames());
			java.util.Set<String> otherNames = other.getBindingNames();
			for (org.eclipse.rdf4j.query.algebra.ExtensionElem elem : ext.getElements()) {
				boolean[] aggregate = { false };
				elem.getExpr().visit(new AbstractQueryModelVisitor<RuntimeException>() {
					@Override
					protected void meetNode(QueryModelNode node) {
						if (node instanceof org.eclipse.rdf4j.query.algebra.AggregateOperator
								|| node instanceof org.eclipse.rdf4j.query.algebra.Exists) aggregate[0] = true;
						super.meetNode(node);
					}
				});
				if (aggregate[0]) return false;
				if (!available.containsAll(org.eclipse.rdf4j.query.algebra.helpers.collectors.VarNameCollector.process(elem.getExpr()))) return false;
				if (otherNames.contains(elem.getName())) return false;
				available.add(elem.getName());
			}
			return true;
		}
	}

	/** {@link UnboundBindRelocator}, scope remover of the SemanticCore, then the standard pipeline. */
	public static class CompatStrategyFactory extends DefaultEvaluationStrategyFactory {
		@Override
		public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource, EvaluationStatistics statistics) {
			EvaluationStrategy strategy = super.createEvaluationStrategy(dataset, tripleSource, statistics);
			List<QueryOptimizer> optimizers = new ArrayList<>();
			optimizers.add(new UnboundBindRelocator());
			optimizers.add(new com.denkbares.semanticcore.optimizer.ScopeChangeRemover());
			new org.eclipse.rdf4j.query.algebra.evaluation.optimizer.StandardQueryOptimizerPipeline(strategy, tripleSource, statistics).getOptimizers().forEach(optimizers::add);
			strategy.setOptimizerPipeline(() -> optimizers);
			return strategy;
		}
	}

	/**
	 * A BIND whose input variables are not bound by the patterns before it (but later in the same group) is moved to
	 * the end of the group, like GraphDB does ("should be after ?x"). The original extension node stays in place.
	 */
	public static class UnboundBindRelocator implements QueryOptimizer {
		static int relocated = 0;

		@Override
		public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
			List<org.eclipse.rdf4j.query.algebra.Extension> extensions = new ArrayList<>();
			tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
				@Override
				public void meet(org.eclipse.rdf4j.query.algebra.Extension node) {
					super.meet(node);
					extensions.add(node);
				}
			});
			for (org.eclipse.rdf4j.query.algebra.Extension ext : extensions) {
				for (org.eclipse.rdf4j.query.algebra.ExtensionElem elem : new ArrayList<>(ext.getElements())) {
					java.util.Set<String> inputs = org.eclipse.rdf4j.query.algebra.helpers.collectors.VarNameCollector.process(elem.getExpr());
					if (inputs.isEmpty() || ext.getArg().getBindingNames().containsAll(inputs)) continue;
					if (containsAggregate(elem)) continue;
					// the group: the chain of joins/extensions/filters above the extension
					TupleExpr group = ext;
					while (group.getParentNode() instanceof org.eclipse.rdf4j.query.algebra.Join
							|| group.getParentNode() instanceof org.eclipse.rdf4j.query.algebra.Extension
							|| group.getParentNode() instanceof org.eclipse.rdf4j.query.algebra.Filter) {
						if (group.getParentNode() instanceof AbstractQueryModelNode n && n.isVariableScopeChange() && group != ext) break;
						group = (TupleExpr) group.getParentNode();
					}
					if (group == ext || !group.getBindingNames().containsAll(inputs)) continue;
					// the target must not be bound by anything else in the group
					java.util.Set<String> others = new java.util.HashSet<>();
					collectBindingNamesExcept(group, ext, elem, others);
					if (others.contains(elem.getName())) continue;
					List<org.eclipse.rdf4j.query.algebra.ExtensionElem> rest = new ArrayList<>(ext.getElements());
					rest.remove(elem);
					ext.setElements(rest);
					org.eclipse.rdf4j.query.algebra.Extension top = new org.eclipse.rdf4j.query.algebra.Extension();
					group.replaceWith(top);
					top.setArg(group);
					top.addElement(elem);
					relocated++;
				}
			}
		}

		private static boolean containsAggregate(org.eclipse.rdf4j.query.algebra.ExtensionElem elem) {
			boolean[] found = { false };
			elem.getExpr().visit(new AbstractQueryModelVisitor<RuntimeException>() {
				@Override
				protected void meetNode(QueryModelNode node) {
					if (node instanceof org.eclipse.rdf4j.query.algebra.AggregateOperator
							|| node instanceof org.eclipse.rdf4j.query.algebra.Exists) found[0] = true;
					super.meetNode(node);
				}
			});
			return found[0];
		}

		private static void collectBindingNamesExcept(TupleExpr group, org.eclipse.rdf4j.query.algebra.Extension ext, org.eclipse.rdf4j.query.algebra.ExtensionElem elem, java.util.Set<String> names) {
			group.visit(new AbstractQueryModelVisitor<RuntimeException>() {
				@Override
				public void meet(org.eclipse.rdf4j.query.algebra.ExtensionElem node) {
					if (node != elem) names.add(node.getName());
				}

				@Override
				public void meet(org.eclipse.rdf4j.query.algebra.StatementPattern node) {
					names.addAll(node.getBindingNames());
				}

				@Override
				public void meet(Projection node) {
					names.addAll(node.getBindingNames());
				}
			});
		}
	}

	/** Optimized profile of the SemanticCore, but the standard pipeline gets {@link PathAwareStatistics}. */
	public static class StatsStrategyFactory extends DefaultEvaluationStrategyFactory {
		@Override
		public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource, EvaluationStatistics statistics) {
			EvaluationStrategy strategy = super.createEvaluationStrategy(dataset, tripleSource, statistics);
			List<QueryOptimizer> optimizers = new ArrayList<>();
			optimizers.add(new com.denkbares.semanticcore.optimizer.UnboundBindRelocator());
			optimizers.add(new com.denkbares.semanticcore.optimizer.ScopeChangeRemover());
			new org.eclipse.rdf4j.query.algebra.evaluation.optimizer.StandardQueryOptimizerPipeline(strategy, tripleSource, new PathAwareStatistics(statistics)).getOptimizers().forEach(optimizers::add);
			strategy.setOptimizerPipeline(() -> optimizers);
			return strategy;
		}
	}

	/** Estimates an arbitrary length path by its actual path expression instead of a pattern over any predicate. */
	public static class PathAwareStatistics extends EvaluationStatistics {
		private final EvaluationStatistics delegate;

		public PathAwareStatistics(EvaluationStatistics delegate) {
			this.delegate = delegate;
		}

		@Override
		public double getCardinality(TupleExpr expr) {
			if (expr instanceof org.eclipse.rdf4j.query.algebra.ArbitraryLengthPath path) {
				return 2 * delegate.getCardinality(path.getPathExpression());
			}
			return delegate.getCardinality(expr);
		}
	}
}
