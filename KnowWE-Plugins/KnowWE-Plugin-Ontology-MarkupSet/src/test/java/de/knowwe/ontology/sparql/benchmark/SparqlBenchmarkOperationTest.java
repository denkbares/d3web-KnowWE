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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.List;

import connector.DummyConnector;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import utils.TestUserContext;
import utils.TestUtils;

import com.denkbares.plugin.test.InitPluginManager;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.Attributes;
import de.knowwe.core.Environment;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.utils.progress.LongOperationUtils;
import de.knowwe.ontology.sparql.benchmark.SparqlBenchmarkMarkup.Mode;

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
		manager.registerArticle("Benchmark", "%%SparqlBenchmark\n@warmup: 1\n@runs: 2\n@mode: both\n%\n");
		assertTrue("compilation did not finish", manager.getCompilerManager().awaitTermination(60000));
	}

	@AfterClass
	public static void shutdown() {
		if (environment != null) environment.close();
	}

	@Test(timeout = 120000)
	public void measuresEachQueryOnceAndRecordsFailures() throws Exception {
		Article article = environment.getArticleManager().getArticle("Benchmark");
		assertNotNull(article);
		Section<SparqlBenchmarkMarkup> markup = Sections.successor(article, SparqlBenchmarkMarkup.class);
		assertNotNull(markup);

		SparqlBenchmarkOperation operation = new SparqlBenchmarkOperation(markup);
		LongOperationUtils.registerLongOperation(markup, operation);
		assertEquals("no results before the first run", "404: There are no results yet, run the SPARQL benchmark first.",
				download(article, markup, new ByteArrayOutputStream()).getResponseText());

		LongOperationUtils.startLongOperation(new TestUserContext(article), operation);
		assertNull("operation failed: " + operation.getProgressListener().getError(), operation.getProgressListener().getError());

		List<BenchmarkRun> runs = operation.getRuns();
		assertEquals(List.of(Mode.sequential, Mode.parallel), runs.stream().map(BenchmarkRun::getMode).toList());
		for (BenchmarkRun run : runs) {
			assertMeasurements(run.getMeasurements());
			assertTrue(run.getTotalMillis() >= 0);
			assertTrue(run.getPassMillis() >= 0);
		}
		assertEquals("one pass per measured run", 2, runs.get(1).getPassDurations().size());
		assertTrue(runs.get(0).getPassDurations().isEmpty());

		ByteArrayOutputStream excel = new ByteArrayOutputStream();
		download(article, markup, excel);
		try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(excel.toByteArray()))) {
			Sheet summary = workbook.getSheet("Summary");
			assertTrue(summary.getRow(0).getCell(1).getStringCellValue().contains("mode both"));
			assertEquals("parallel", summary.getRow(4).getCell(0).getStringCellValue());
			assertEquals(runs.get(1).getPassMillis(), (long) summary.getRow(4).getCell(3).getNumericCellValue());

			Sheet queries = workbook.getSheet("Queries");
			assertEquals("header and one row per query", 2, queries.getLastRowNum());
			Row header = queries.getRow(0);
			assertEquals("Sequential median [ms]", header.getCell(4).getStringCellValue());
			assertEquals("Parallel median [ms]", header.getCell(8).getStringCellValue());
			assertEquals("Query", header.getCell(13).getStringCellValue());
			for (int i = 1; i <= 2; i++) {
				Row row = queries.getRow(i);
				QueryMeasurement sequential = runs.get(0).getMeasurements().get(i - 1);
				assertEquals(sequential.getSectionId(), row.getCell(1).getStringCellValue());
				if (sequential.hasError()) {
					assertTrue(row.getCell(12).getStringCellValue().startsWith("sequential: "));
				}
				else {
					assertEquals(2, (long) row.getCell(3).getNumericCellValue());
					assertEquals(sequential.getMedian(), (long) row.getCell(4).getNumericCellValue());
				}
			}
		}
	}

	/**
	 * Calls the download action for the benchmark markup, the file is written to the given stream.
	 */
	private static TestUserContext download(Article article, Section<SparqlBenchmarkMarkup> markup, OutputStream out) throws Exception {
		TestUserContext context = new TestUserContext(article) {
			@Override
			public OutputStream getOutputStream() {
				return out;
			}
		};
		context.addParameter(Attributes.SECTION_ID, markup.getID());
		new SparqlBenchmarkDownloadAction().execute(context);
		return context;
	}

	private static void assertMeasurements(List<QueryMeasurement> measurements) {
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
	public void passOfSequentialRunIsSumOfMedians() {
		QueryMeasurement first = new QueryMeasurement("Page", "a", "core", QUERY, 1);
		first.addDuration(10);
		first.addDuration(30);
		QueryMeasurement second = new QueryMeasurement("Page", "b", "core", QUERY, 1);
		second.addDuration(5);
		QueryMeasurement failed = new QueryMeasurement("Page", "c", "core", QUERY, 1);
		failed.addDuration(1000);
		failed.setError("timeout");
		BenchmarkRun sequential = new BenchmarkRun(Mode.sequential, List.of(first, second, failed));
		assertEquals(25, sequential.getPassMillis());
		assertEquals(1, sequential.getFailedCount());

		BenchmarkRun parallel = new BenchmarkRun(Mode.parallel, List.of(first, second));
		assertEquals(-1, parallel.getPassMillis());
		parallel.addPassDuration(40);
		parallel.addPassDuration(20);
		parallel.addPassDuration(60);
		assertEquals(40, parallel.getPassMillis());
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
