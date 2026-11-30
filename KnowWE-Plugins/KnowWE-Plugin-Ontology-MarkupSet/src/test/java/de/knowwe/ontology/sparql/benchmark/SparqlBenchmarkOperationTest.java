/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 *
 * This is free software; you can redistribute it and/or modify it under the
 * terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option) any
 * later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this software; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA, or see the FSF
 * site: http://www.fsf.org.
 */

package de.knowwe.ontology.sparql.benchmark;

import java.util.List;

import connector.DummyConnector;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import utils.TestUserContext;
import utils.TestUtils;

import com.denkbares.plugin.test.InitPluginManager;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.Environment;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.utils.progress.LongOperationUtils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SparqlBenchmarkOperationTest {

	private static final String QUERY = "SELECT ?c WHERE { ?c rdf:type owl:Class }";

	private static Environment environment;

	@BeforeClass
	public static void initialize() throws Exception {
		InitPluginManager.init();
		DummyConnector connector = new DummyConnector();
		connector.setKnowWEExtensionPath(TestUtils.createKnowWEExtensionPath());
		environment = Environment.create(connector);
		ArticleManager manager = environment.getArticleManager();
		manager.registerArticle("BenchmarkOntology", "%%Package benchmarkTest\n\n"
				+ "%%Ontology\n@uses: benchmarkTest\n%\n\n"
				+ "%%Turtle\nlns:First rdf:type owl:Class .\nlns:Second rdf:type owl:Class .\n%\n\n"
				+ "%%Sparql\n" + QUERY + "\n%\n\n"
				+ "%%Sparql\nSELECT ?c WHERE { ?c rdf:type \n%\n");
		manager.registerArticle("BenchmarkOther", "%%Sparql\n" + QUERY + "\n@package: benchmarkTest\n%\n");
		manager.registerArticle("Benchmark", "%%SparqlBenchmark\n@warmup: 1\n@runs: 2\n%\n");
		assertTrue("compilation did not finish", manager.getCompilerManager().awaitTermination(60000));
	}

	@AfterClass
	public static void shutdown() {
		if (environment != null) environment.close();
	}

	@Test(timeout = 120000)
	public void measuresEachQueryOnceAndRecordsFailures() {
		Article article = environment.getArticleManager().getArticle("Benchmark");
		assertNotNull(article);
		Section<SparqlBenchmarkMarkup> markup = Sections.successor(article, SparqlBenchmarkMarkup.class);
		assertNotNull(markup);

		SparqlBenchmarkOperation operation = new SparqlBenchmarkOperation(markup);
		LongOperationUtils.startLongOperation(new TestUserContext(article), operation);
		assertNull("operation failed: " + operation.getProgressListener().getError(), operation.getProgressListener().getError());

		List<QueryMeasurement> measurements = operation.getMeasurements();
		assertEquals("the duplicate query has to be merged: " + measurements, 2, measurements.size());

		QueryMeasurement valid = measurements.stream().filter(m -> !m.hasError()).findFirst().orElseThrow();
		assertTrue(valid.getQuery().contains("?c rdf:type owl:Class"));
		assertEquals(2, valid.getOccurrences());
		assertEquals("only the measured runs count", 2, valid.getDurations().size());
		assertEquals(2, valid.getRows());

		QueryMeasurement broken = measurements.stream().filter(QueryMeasurement::hasError).findFirst().orElseThrow();
		assertTrue("a failing query is not run again", broken.getDurations().isEmpty());
		assertEquals(-1, broken.getRows());

		assertTrue("failed queries are reported first", SparqlBenchmarkOperation.sortByMedian(measurements).get(0).hasError());
	}

	@Test
	public void medianOfMeasuredRuns() {
		QueryMeasurement measurement = new QueryMeasurement("Page", "id", "core", QUERY, 1);
		assertEquals(-1, measurement.getMedian());
		measurement.addDuration(30);
		measurement.addDuration(10);
		measurement.addDuration(20);
		assertEquals(20, measurement.getMedian());
		measurement.addDuration(41);
		assertEquals(25, measurement.getMedian());
		assertEquals(10, measurement.getMin());
		assertEquals(41, measurement.getMax());
		assertFalse(measurement.hasError());
	}
}
