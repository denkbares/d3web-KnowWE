import java.lang.reflect.Field;
import java.util.*;
import org.eclipse.rdf4j.model.*;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.query.*;
import org.eclipse.rdf4j.query.algebra.*;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.algebra.evaluation.*;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.*;
import org.eclipse.rdf4j.repository.sail.*;
import org.eclipse.rdf4j.sail.memory.MemoryStore;

/**
 * Measures variants of a query with a UNION whose branches use a variable bound before the UNION, on generated data
 * (200,000 items with two literal properties, 20 items in each of two small classes), with the optimizers of the
 * optimized RDF4J configs. With an argument it also prints, per optimizer of the pipeline that changes it, the order
 * of the triple patterns. Compile and run with the class path of denkbares-SemanticCore; to compare with another
 * state of the optimizers, put its classes first on the class path.
 */
public class UnionJoinOrder {
	static final String NS = "http://example.org/";
	static boolean trace = false;

	/** order of the statement patterns as planned: predicate (or ?var) of each pattern, depth first */
	static String order(TupleExpr expr) {
		StringBuilder sb = new StringBuilder();
		expr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override public void meet(StatementPattern sp) {
				Var p = sp.getPredicateVar(), o = sp.getObjectVar();
				sb.append(p.hasValue() ? (p.getValue().stringValue().endsWith("type") ? "type:" + ((IRI) o.getValue()).getLocalName() : ((IRI) p.getValue()).getLocalName()) : "?" + p.getName()).append(' ');
			}
			@Override public void meet(Union u) { sb.append("U( "); u.getLeftArg().visit(this); sb.append("| "); u.getRightArg().visit(this); sb.append(") "); }
			@Override public void meet(BindingSetAssignment b) { sb.append("VALUES "); }
			@Override public void meet(Extension e) { sb.append("BIND[ "); e.getArg().visit(this); sb.append("] "); }
			@Override public void meet(Filter f) { sb.append("F[ "); f.getArg().visit(this); sb.append("] "); }
		});
		return sb.toString();
	}

	public static class Factory extends com.denkbares.semanticcore.optimizer.ScopeOptimizingEvaluationStrategyFactory {
		@Override
		public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource, EvaluationStatistics statistics) {
			EvaluationStrategy strategy = super.createEvaluationStrategy(dataset, tripleSource, statistics);
			try {
				Field f = null;
				for (Class<?> c = strategy.getClass(); c != null && f == null; c = c.getSuperclass()) {
					for (Field x : c.getDeclaredFields()) if (QueryOptimizerPipeline.class.isAssignableFrom(x.getType())) f = x;
				}
				f.setAccessible(true);
				QueryOptimizerPipeline pipeline = (QueryOptimizerPipeline) f.get(strategy);
				List<QueryOptimizer> wrapped = new ArrayList<>();
				for (QueryOptimizer o : pipeline.getOptimizers()) {
					wrapped.add((expr, ds, bindings) -> {
						String before = order(expr);
						o.optimize(expr, ds, bindings);
						String after = order(expr);
						if (trace && !before.equals(after)) System.out.printf("      %-38s %s%n", o.getClass().getSimpleName(), after);
					});
				}
				strategy.setOptimizerPipeline(() -> wrapped);
			}
			catch (Exception e) { throw new RuntimeException(e); }
			return strategy;
		}
	}

	public static void main(String[] args) throws Exception {
		int n = 200000;
		MemoryStore store = new MemoryStore();
		store.setEvaluationStrategyFactory(new Factory());
		SailRepository repo = new SailRepository(store);
		ValueFactory vf = SimpleValueFactory.getInstance();
		IRI a = vf.createIRI(NS, "a"), b = vf.createIRI(NS, "b"), nn = vf.createIRI(NS, "n");
		IRI sel = vf.createIRI(NS, "Sel"), item = vf.createIRI(NS, "Item"), other = vf.createIRI(NS, "Other");
		String F = "FILTER(STRLEN(?y) > 1)";
		String[][] queries = {
			{"A Q5: VALUES, UNION, FILTER", "{ VALUES ?p { :a :b } { ?x a :Sel ; ?p ?y " + F + " } UNION { ?x a :Other ; ?p ?y " + F + " } }"},
			{"B wie A ohne FILTER", "{ VALUES ?p { :a :b } { ?x a :Sel ; ?p ?y } UNION { ?x a :Other ; ?p ?y } }"},
			{"C wie A ohne VALUES", "{ ?x a :Sel ; ?p ?y " + F + " } UNION { ?x a :Other ; ?p ?y " + F + " }"},
			{"D ohne UNION", "VALUES ?p { :a :b } ?x a :Sel ; ?p ?y " + F},
			{"E ohne UNION, ohne FILTER", "VALUES ?p { :a :b } ?x a :Sel ; ?p ?y"},
			{"F VALUES in jedem Zweig", "{ VALUES ?p { :a :b } ?x a :Sel ; ?p ?y " + F + " } UNION { VALUES ?p { :a :b } ?x a :Other ; ?p ?y " + F + " }"},
			{"G VALUES hinter der UNION", "{ ?x a :Sel ; ?p ?y " + F + " } UNION { ?x a :Other ; ?p ?y " + F + " } VALUES ?p { :a :b }"},
			{"H FILTER hinter der UNION", "VALUES ?p { :a :b } { ?x a :Sel ; ?p ?y } UNION { ?x a :Other ; ?p ?y } " + F},
			{"I Muster vor UNION, ?p gebunden", "?q :n 5 ; ?p 'va5' . { ?x a :Sel ; ?p ?y " + F + " } UNION { ?x a :Other ; ?p ?y " + F + " }"},
			{"J wie A ohne Zusatzklammern", "VALUES ?p { :a :b } { ?x a :Sel ; ?p ?y " + F + " } UNION { ?x a :Other ; ?p ?y " + F + " }"},
			{"K Muster vor UNION bindet ?p", "?q :n '5'^^<http://www.w3.org/2001/XMLSchema#int> ; ?p 'va5' . { ?x a :Sel ; ?p ?y " + F + " } UNION { ?x a :Other ; ?p ?y " + F + " }"},
			{"L FILTER nur auf Typ-Muster", "VALUES ?p { :a :b } { ?x a :Sel ; ?p ?y FILTER(?x != :i0) } UNION { ?x a :Other ; ?p ?y FILTER(?x != :i0) }"},
			{"M OPTIONAL statt UNION", "VALUES ?p { :a :b } ?x a :Sel . OPTIONAL { ?x ?p ?y " + F + " }"},
		};
		try (SailRepositoryConnection con = repo.getConnection()) {
			con.begin();
			for (int i = 0; i < n; i++) {
				IRI x = vf.createIRI(NS, "i" + i);
				con.add(x, RDF.TYPE, item);
				con.add(x, a, vf.createLiteral("va" + i));
				con.add(x, b, vf.createLiteral("vb" + i));
				con.add(x, nn, vf.createLiteral(i));
				if (i % (n / 20) == 0) con.add(x, RDF.TYPE, sel);
				if (i % (n / 20) == 1) con.add(x, RDF.TYPE, other);
			}
			con.commit();
			for (String[] q : queries) {
				String sparql = "PREFIX : <" + NS + "> SELECT * WHERE { " + q[1] + " }";
				long[] times = new long[5];
				int rows = 0;
				for (int r = -2; r < 5; r++) {
					long t = System.nanoTime();
					rows = 0;
					try (TupleQueryResult result = con.prepareTupleQuery(sparql).evaluate()) {
						while (result.hasNext()) { result.next(); rows++; }
					}
					if (r >= 0) times[r] = System.nanoTime() - t;
				}
				Arrays.sort(times);
				System.out.printf("%-34s %8.1f ms %4d Zeilen%n", q[0], times[2] / 1e6, rows);
				if (args.length > 0) {
					trace = true;
					try (TupleQueryResult result = con.prepareTupleQuery(sparql).evaluate()) { result.hasNext(); }
					trace = false;
				}
			}
		}
		repo.shutDown();
	}
}
