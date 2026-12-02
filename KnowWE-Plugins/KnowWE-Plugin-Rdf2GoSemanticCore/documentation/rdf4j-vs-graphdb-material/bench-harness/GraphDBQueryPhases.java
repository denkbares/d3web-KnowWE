import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.manager.LocalRepositoryManager;
import org.eclipse.rdf4j.rio.RDFFormat;

/**
 * Where the time of a GraphDB query goes (prepare, evaluate(), iterating) and which of it holds the query permit: reads
 * the permits of GraphDB by reflection (read only) at each step of one query, then runs all queries with one and with
 * seven threads. Usage: java GraphDBQueryPhases ontology.nt query.rq...
 */
public class GraphDBQueryPhases {
	static Semaphore semaphore;

	public static void main(String[] args) throws Exception {
		LocalRepositoryManager manager = new LocalRepositoryManager(Files.createTempDirectory("phases").toFile());
		manager.init();
		manager.addRepositoryConfig(new com.denkbares.semanticcore.graphdb.RdfGraphDBConfig().createRepositoryConfig("p", "p", new HashMap<>()));
		Repository repository = manager.getRepository("p");
		List<String> queries = new ArrayList<>();
		try (RepositoryConnection connection = repository.getConnection()) {
			connection.begin();
			connection.add(new FileInputStream(args[0]), "", RDFFormat.NTRIPLES);
			connection.commit();
			for (int i = 1; i < args.length; i++) {
				String query = Files.readString(Path.of(args[i]));
				try (TupleQueryResult result = connection.prepareTupleQuery(QueryLanguage.SPARQL, query).evaluate()) {
					while (result.hasNext()) result.next();
					queries.add(query);
				}
				catch (Exception e) {
					// the malformed documentation example
				}
			}
		}
		Class<?> clazz = Class.forName("com.ontotext.trree.c");
		Field a = clazz.getDeclaredField("a");
		a.setAccessible(true);
		Object holder = a.get(null);
		Field d = holder.getClass().getDeclaredField("d");
		d.setAccessible(true);
		semaphore = (Semaphore) d.get(holder);

		// permits at each step of one query
		try (RepositoryConnection connection = repository.getConnection()) {
			String query = queries.stream().max((x, y) -> Integer.compare(x.length(), y.length())).get();
			System.out.println("permits before: " + semaphore.availablePermits());
			TupleQuery prepared = connection.prepareTupleQuery(QueryLanguage.SPARQL, query);
			System.out.println("permits after prepare: " + semaphore.availablePermits());
			TupleQueryResult result = prepared.evaluate();
			System.out.println("permits after evaluate() returned: " + semaphore.availablePermits());
			result.hasNext();
			System.out.println("permits after first hasNext: " + semaphore.availablePermits());
			while (result.hasNext()) result.next();
			System.out.println("permits after last row, result open: " + semaphore.availablePermits());
			result.close();
			System.out.println("permits after close: " + semaphore.availablePermits());
		}

		// phases, one thread, three passes (the last one counts)
		long[] phases = null;
		for (int pass = 0; pass < 3; pass++) phases = pass(repository, queries, 1);
		System.out.printf("1 thread:  wall %d ms; prepare %d ms, evaluate() %d ms, iterate %d ms%n", phases[3], phases[0], phases[1], phases[2]);
		for (int threads : new int[] { 7 }) {
			for (int pass = 0; pass < 3; pass++) phases = pass(repository, queries, threads);
			System.out.printf("%d threads: wall %d ms; prepare %d ms, evaluate() %d ms, iterate %d ms (summed over the threads, iterate includes waiting for the permit)%n",
					threads, phases[3], phases[0], phases[1], phases[2]);
		}
		System.exit(0);
	}

	static long[] pass(Repository repository, List<String> queries, int threads) throws Exception {
		AtomicLong prepare = new AtomicLong(), evaluate = new AtomicLong(), iterate = new AtomicLong();
		ExecutorService executor = Executors.newFixedThreadPool(threads);
		long start = System.nanoTime();
		List<Future<?>> futures = new ArrayList<>();
		for (String query : queries) {
			futures.add(executor.submit(() -> {
				try (RepositoryConnection connection = repository.getConnection()) {
					long t0 = System.nanoTime();
					TupleQuery prepared = connection.prepareTupleQuery(QueryLanguage.SPARQL, query);
					long t1 = System.nanoTime();
					try (TupleQueryResult result = prepared.evaluate()) {
						long t2 = System.nanoTime();
						while (result.hasNext()) result.next();
						long t3 = System.nanoTime();
						prepare.addAndGet(t1 - t0);
						evaluate.addAndGet(t2 - t1);
						iterate.addAndGet(t3 - t2);
					}
				}
			}));
		}
		for (Future<?> future : futures) future.get();
		long wall = (System.nanoTime() - start) / 1_000_000;
		executor.shutdown();
		return new long[] { prepare.get() / 1_000_000, evaluate.get() / 1_000_000, iterate.get() / 1_000_000, wall };
	}
}
