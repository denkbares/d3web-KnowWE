import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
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
 * Load test of one repository config outside of the wiki: reader threads run all queries in a loop, each on its own
 * connection, while a writer removes and re-adds the statements of one page. Reports the throughput, the slowest
 * query, the commit times, errors, and whether everything came to an end (no thread stuck).
 * Usage: java StressBench <config class simple name> ontology.nt query.rq...
 * (-Dseconds=30 -Dreaders=7 -Dpause=100 -Dpage=P9001032)
 */
public class StressBench {

	public static void main(String[] args) throws Exception {
		int seconds = Integer.getInteger("seconds", 30);
		int readers = Integer.getInteger("readers", 7);
		int pause = Integer.getInteger("pause", 100);
		String page = System.getProperty("page", "P9001032");
		RepositoryConfig config = instantiate(args[0]);
		Path dir = Files.createTempDirectory("stressbench");
		LocalRepositoryManager manager = new LocalRepositoryManager(dir.toFile());
		manager.init();
		manager.addRepositoryConfig(config.createRepositoryConfig("bench", "bench", new HashMap<>()));
		Repository repository = manager.getRepository("bench");
		Model model;
		try (FileInputStream in = new FileInputStream(args[1])) {
			model = Rio.parse(in, "", RDFFormat.NTRIPLES);
		}
		List<String> queries = new ArrayList<>();
		for (int i = 2; i < args.length; i++) queries.add(Files.readString(Path.of(args[i])));
		List<Statement> pageStatements = new ArrayList<>();
		for (Statement statement : model) {
			if (statement.getSubject() instanceof BNode || statement.getObject() instanceof BNode) continue;
			if (statement.getSubject().stringValue().endsWith("page=" + page)
					|| (statement.getObject() instanceof IRI && statement.getObject().stringValue().endsWith("page=" + page))) {
				pageStatements.add(statement);
			}
		}
		long before;
		try (RepositoryConnection connection = repository.getConnection()) {
			connection.begin();
			connection.add(model);
			connection.commit();
			before = connection.size();
			// queries that do not parse (an example on a documentation page) are left out, the others are warmed up
			queries.removeIf(query -> !runs(connection, query));
		}

		long deadline = System.nanoTime() + seconds * 1_000_000_000L;
		AtomicLong done = new AtomicLong();
		AtomicLong slowest = new AtomicLong();
		ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
		List<Thread> threads = new ArrayList<>();
		for (int r = 0; r < readers; r++) {
			int offset = r * queries.size() / readers;
			Thread reader = new Thread(() -> {
				try (RepositoryConnection connection = repository.getConnection()) {
					for (int i = offset; System.nanoTime() < deadline; i++) {
						long start = System.nanoTime();
						try {
							TupleQuery query = connection.prepareTupleQuery(QueryLanguage.SPARQL, queries.get(i % queries.size()));
							query.setMaxExecutionTime(120);
							try (TupleQueryResult result = query.evaluate()) {
								while (result.hasNext()) result.next();
							}
							done.incrementAndGet();
						}
						catch (Throwable e) {
							errors.add("reader: " + e);
						}
						slowest.accumulateAndGet((System.nanoTime() - start) / 1_000_000, Math::max);
					}
				}
			}, "reader-" + r);
			threads.add(reader);
		}
		List<Long> commits = Collections.synchronizedList(new ArrayList<>());
		Thread writer = new Thread(() -> {
			try (RepositoryConnection connection = repository.getConnection()) {
				while (System.nanoTime() < deadline) {
					try {
						long start = System.nanoTime();
						connection.begin();
						connection.remove(pageStatements);
						connection.commit();
						connection.begin();
						connection.add(pageStatements);
						connection.commit();
						commits.add((System.nanoTime() - start) / 1_000_000);
						Thread.sleep(pause);
					}
					catch (Throwable e) {
						errors.add("writer: " + e);
						if (connection.isActive()) connection.rollback();
					}
				}
			}
		}, "writer");
		threads.add(writer);
		threads.forEach(Thread::start);
		boolean stuck = false;
		for (Thread thread : threads) {
			thread.join((seconds + 120) * 1000L);
			if (thread.isAlive()) {
				stuck = true;
				System.out.println("STUCK " + thread.getName() + " at " + (thread.getStackTrace().length > 0 ? thread.getStackTrace()[0] : "?"));
			}
		}
		long after = -1;
		if (!stuck) {
			try (RepositoryConnection connection = repository.getConnection()) {
				after = connection.size();
			}
		}
		List<Long> sorted = new ArrayList<>(commits);
		Collections.sort(sorted);
		System.out.printf("%s: %d s, %d readers, %d queries; done %d (%.0f/s), slowest query %d ms; writer cycles %d "
						+ "(%d statements), cycle median %d ms, max %d ms; errors %d; explicit statements %d -> %d%s%n",
				config.getName(), seconds, readers, queries.size(), done.get(), done.get() / (double) seconds, slowest.get(),
				sorted.size(), pageStatements.size(), sorted.isEmpty() ? -1 : sorted.get(sorted.size() / 2),
				sorted.isEmpty() ? -1 : sorted.get(sorted.size() - 1), errors.size(), before, after, stuck ? "; STUCK" : "");
		errors.stream().distinct().limit(5).forEach(error -> System.out.println("   " + error.substring(0, Math.min(300, error.length()))));
		System.exit(0);
	}

	private static boolean runs(RepositoryConnection connection, String query) {
		try (TupleQueryResult result = connection.prepareTupleQuery(QueryLanguage.SPARQL, query).evaluate()) {
			while (result.hasNext()) result.next();
			return true;
		}
		catch (Exception e) {
			return false;
		}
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
}
