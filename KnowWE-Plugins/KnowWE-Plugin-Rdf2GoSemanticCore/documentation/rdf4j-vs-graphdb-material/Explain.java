import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import org.eclipse.rdf4j.query.Query;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.query.explanation.Explanation;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.sail.memory.MemoryStore;

/** Loads an N-Triples file into an RDF4J MemoryStore and prints the timed plan of each given query. */
public class Explain {
	public static void main(String[] args) throws Exception {
		SailRepository repo = new SailRepository(new MemoryStore());
		try (RepositoryConnection c = repo.getConnection()) {
			long t = System.nanoTime();
			c.add(new File(args[0]), RDFFormat.NTRIPLES);
			System.out.println("loaded " + c.size() + " statements in " + (System.nanoTime() - t) / 1_000_000 + " ms");
			for (int i = 1; i < args.length; i++) {
				String q = Files.readString(Path.of(args[i]));
				TupleQuery query = c.prepareTupleQuery(QueryLanguage.SPARQL, q);
				query.setMaxExecutionTime(300);
				t = System.nanoTime();
				int rows = 0;
				try (TupleQueryResult r = query.evaluate()) {
					while (r.hasNext()) { r.next(); rows++; }
				}
				System.out.println("== " + args[i] + ": " + rows + " rows in " + (System.nanoTime() - t) / 1_000_000 + " ms");
				String plan = query.explain(Explanation.Level.Timed).toString();
				Files.writeString(Path.of(args[i] + ".plan.txt"), plan);
			}
		}
		repo.shutDown();
	}
}
