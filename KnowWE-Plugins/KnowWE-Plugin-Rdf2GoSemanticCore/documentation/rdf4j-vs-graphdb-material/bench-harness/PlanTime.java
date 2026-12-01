import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.explanation.Explanation;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.sail.memory.MemoryStore;

/** Time to parse and optimize each query (no evaluation): median of the runs, with the factory on the class path. */
public class PlanTime {
	public static void main(String[] args) throws Exception {
		MemoryStore store = new MemoryStore();
		store.setEvaluationStrategyFactory(new com.denkbares.semanticcore.optimizer.ScopeOptimizingEvaluationStrategyFactory());
		Repository repository = new SailRepository(store);
		int warmup = Integer.getInteger("warmup", 30), runs = Integer.getInteger("runs", 60);
		double total = 0;
		try (RepositoryConnection connection = repository.getConnection()) {
			connection.begin();
			connection.add(new File(args[0]), RDFFormat.NTRIPLES);
			connection.commit();
			for (int i = 1; i < args.length; i++) {
				String query = Files.readString(Path.of(args[i]));
				try {
					for (int w = 0; w < warmup; w++) connection.prepareTupleQuery(QueryLanguage.SPARQL, query).explain(Explanation.Level.Unoptimized);
					long[] parse = new long[runs];
					for (int r = 0; r < runs; r++) {
						long start = System.nanoTime();
						connection.prepareTupleQuery(QueryLanguage.SPARQL, query).explain(Explanation.Level.Unoptimized);
						parse[r] = System.nanoTime() - start;
					}
					for (int w = 0; w < warmup; w++) connection.prepareTupleQuery(QueryLanguage.SPARQL, query).explain(Explanation.Level.Optimized);
					long[] plan = new long[runs];
					for (int r = 0; r < runs; r++) {
						long start = System.nanoTime();
						connection.prepareTupleQuery(QueryLanguage.SPARQL, query).explain(Explanation.Level.Optimized);
						plan[r] = System.nanoTime() - start;
					}
					Arrays.sort(parse);
					Arrays.sort(plan);
					double ms = (plan[runs / 2] - parse[runs / 2]) / 1e6;
					total += ms;
					System.out.printf("%s\t%.2f%n", Path.of(args[i]).getFileName().toString().replace(".rq", ""), ms);
				}
				catch (Exception e) {
					System.out.println(Path.of(args[i]).getFileName() + "\tERROR");
				}
			}
		}
		System.out.printf("TOTAL\t%.1f%n", total);
		System.exit(0);
	}
}
