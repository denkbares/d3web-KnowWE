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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.eclipse.rdf4j.query.TupleQueryResult;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.utils.Stopwatch;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.action.UserActionContext;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.kdom.rendering.RenderResult;
import de.knowwe.core.report.Messages;
import de.knowwe.core.utils.KnowWEUtils;
import de.knowwe.core.utils.progress.AbstractLongOperation;
import de.knowwe.core.utils.progress.LongOperationUtils;
import de.knowwe.ontology.sparql.SparqlType;
import de.knowwe.rdf2go.Rdf2GoCore;
import de.knowwe.rdf2go.sparql.utils.RenderOptions;

/**
 * Runs all SPARQL queries of the wiki one after another, first the warmup runs and then the measured runs, always
 * without the result cache, and logs the durations. A query used by several markups on the same ontology is run only
 * once.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class SparqlBenchmarkOperation extends AbstractLongOperation {

	private static final Logger LOGGER = LoggerFactory.getLogger(SparqlBenchmarkOperation.class);
	private static final int REPORTED_QUERIES = 50;

	private final Section<SparqlBenchmarkMarkup> section;
	private volatile List<QueryMeasurement> measurements = Collections.synchronizedList(new ArrayList<>());

	public SparqlBenchmarkOperation(@NotNull Section<SparqlBenchmarkMarkup> section) {
		this.section = section;
	}

	@Override
	public void execute(UserActionContext context) throws InterruptedException {
		int warmup = SparqlBenchmarkMarkup.getWarmup(section);
		int runs = SparqlBenchmarkMarkup.getRuns(section);
		long timeout = SparqlBenchmarkMarkup.getTimeout(section);
		ArticleManager articleManager = section.getArticleManager();

		getProgressListener().updateProgress(0, "Waiting for the compilation to finish...");
		articleManager.getCompilerManager().awaitTermination();

		List<BenchmarkQuery> queries = collectQueries(articleManager, context);
		Map<Rdf2GoCore, Void> cores = new LinkedHashMap<>();
		queries.forEach(query -> cores.put(query.core, null));
		String setup = "warmup " + warmup + ", runs " + runs + ", timeout " + Stopwatch.getDisplay(timeout)
					   + ", stores " + cores.keySet().stream().map(SparqlBenchmarkOperation::describe).collect(Collectors.joining(", "));
		LOGGER.info("SPARQL benchmark started: {} queries, {}", queries.size(), setup);

		List<QueryMeasurement> results = Collections.synchronizedList(new ArrayList<>());
		this.measurements = results;
		Stopwatch total = new Stopwatch().start();
		int index = 0;
		for (BenchmarkQuery query : queries) {
			LongOperationUtils.checkCancel();
			getProgressListener().updateProgress((float) index / queries.size(),
					"Query " + (index + 1) + " of " + queries.size() + " (" + query.measurement.getTitle() + ")");
			measure(query, warmup, runs, timeout);
			results.add(query.measurement);
			index++;
			log(index, queries.size(), query.measurement);
		}

		String summary = summarize(getMeasurements(), total.getTime(), setup);
		LOGGER.info("SPARQL benchmark finished: {}\nSlowest queries (median):\n{}", summary,
				sortByMedian(getMeasurements()).stream().limit(REPORTED_QUERIES)
						.map(m -> "  " + (m.hasError() ? "FAILED" : m.getMedian() + " ms") + "  " + m.getTitle()
								  + " (" + m.getSectionId() + ")" + (m.hasError() ? ": " + m.getError() : ""))
						.collect(Collectors.joining("\n")));
		addMessage(Messages.info("SPARQL benchmark finished: " + summary + ". Details are in the log."));
		getProgressListener().updateProgress(1f, "Done");
	}

	/**
	 * Runs the query the given number of times, measuring only the runs after the warmup. Stops after the first
	 * failure of the query.
	 */
	private static void measure(BenchmarkQuery query, int warmup, int runs, long timeout) throws InterruptedException {
		Rdf2GoCore.Options options = new Rdf2GoCore.Options().noCache().timeout(timeout);
		for (int run = 0; run < warmup + runs; run++) {
			LongOperationUtils.checkCancel();
			Stopwatch stopwatch = new Stopwatch().start();
			try {
				int rows = 0;
				try (TupleQueryResult result = query.core.sparqlSelect(query.query, options)) {
					while (result.hasNext()) {
						result.next();
						rows++;
					}
				}
				if (run >= warmup) query.measurement.addDuration(stopwatch.getTime());
				query.measurement.setRows(rows);
			}
			catch (RuntimeException e) {
				if (Thread.currentThread().isInterrupted() || e.getCause() instanceof InterruptedException) {
					throw new InterruptedException();
				}
				query.measurement.setError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
				return;
			}
		}
	}

	/**
	 * Collects the queries of all SPARQL markups of the wiki, ordered by article title and position in the article.
	 * Identical queries on the same ontology are merged.
	 */
	private static List<BenchmarkQuery> collectQueries(ArticleManager articleManager, UserActionContext context) {
		Map<QueryKey, List<Section<SparqlType>>> byQuery = new LinkedHashMap<>();
		List<Article> articles = new ArrayList<>(articleManager.getArticles());
		articles.sort(Comparator.comparing(Article::getTitle, String.CASE_INSENSITIVE_ORDER));
		for (Article article : articles) {
			for (Section<SparqlType> sparql : Sections.successors(article, SparqlType.class)) {
				String query;
				Rdf2GoCore core;
				try {
					query = sparql.get().getSparqlQuery(sparql, context);
					RenderOptions options = sparql.get().getRenderOptions(sparql, context);
					core = options == null ? null : options.getRdf2GoCore();
				}
				catch (RuntimeException e) {
					LOGGER.warn("SPARQL benchmark skips the query of section {} in {}: {}", sparql.getID(), article.getTitle(), e.getMessage());
					continue;
				}
				if (query == null || query.isBlank() || core == null) continue;
				byQuery.computeIfAbsent(new QueryKey(core, query), k -> new ArrayList<>()).add(sparql);
			}
		}
		List<BenchmarkQuery> result = new ArrayList<>();
		byQuery.forEach((key, sections) -> {
			Section<SparqlType> first = sections.get(0);
			QueryMeasurement measurement = new QueryMeasurement(first.getTitle(), first.getID(), key.core().getName(),
					key.query(), sections.size());
			result.add(new BenchmarkQuery(key.core(), key.query(), measurement));
		});
		return result;
	}

	private static void log(int index, int count, QueryMeasurement m) {
		String query = m.getQuery().replaceAll("\\s+", " ").trim();
		if (m.hasError()) {
			LOGGER.info("SPARQL benchmark [{}/{}] {} ({}, {}x): FAILED after {} measured runs: {} | {}",
					index, count, m.getTitle(), m.getSectionId(), m.getOccurrences(), m.getDurations().size(), m.getError(), query);
		}
		else {
			LOGGER.info("SPARQL benchmark [{}/{}] {} ({}, {}x): median {} ms, min {} ms, max {} ms, rows {}, runs {} | {}",
					index, count, m.getTitle(), m.getSectionId(), m.getOccurrences(), m.getMedian(), m.getMin(), m.getMax(),
					m.getRows(), m.getDurations(), query);
		}
	}

	private static String summarize(List<QueryMeasurement> results, long totalMillis, String setup) {
		long failed = results.stream().filter(QueryMeasurement::hasError).count();
		long sumOfMedians = results.stream().filter(m -> !m.hasError()).mapToLong(QueryMeasurement::getMedian).sum();
		return results.size() + " queries, " + failed + " failed, sum of medians " + Stopwatch.getDisplay(sumOfMedians)
			   + ", total time " + Stopwatch.getDisplay(totalMillis) + " (" + setup + ")";
	}

	private static String describe(Rdf2GoCore core) {
		return core.getName() + " [" + (core.getRuleSet() == null ? "?" : core.getRuleSet().getName()) + "]";
	}

	/**
	 * Failed queries first, then by descending median.
	 */
	static List<QueryMeasurement> sortByMedian(List<QueryMeasurement> measurements) {
		List<QueryMeasurement> sorted = new ArrayList<>(measurements);
		sorted.sort(Comparator.comparing(QueryMeasurement::hasError).reversed()
				.thenComparing(Comparator.comparingLong(QueryMeasurement::getMedian).reversed()));
		return sorted;
	}

	/**
	 * Returns the measurements of the current or last run, in the order the queries were run.
	 */
	public List<QueryMeasurement> getMeasurements() {
		List<QueryMeasurement> current = measurements;
		synchronized (current) {
			return new ArrayList<>(current);
		}
	}

	@Override
	public void renderReport(UserActionContext context, RenderResult result) {
		super.renderReport(context, result);
		List<QueryMeasurement> current = getMeasurements();
		if (current.isEmpty()) return;
		result.appendHtml("<table class='sparql-benchmark'><tr><th>Median</th><th>Min</th><th>Max</th><th>Rows</th>"
						  + "<th>Markups</th><th>Query</th></tr>");
		for (QueryMeasurement m : sortByMedian(current).stream().limit(REPORTED_QUERIES).toList()) {
			result.appendHtml("<tr><td>").append(format(m.getMedian())).appendHtml("</td><td>")
					.append(format(m.getMin())).appendHtml("</td><td>")
					.append(format(m.getMax())).appendHtml("</td><td>")
					.append(m.getRows() < 0 ? "" : String.valueOf(m.getRows())).appendHtml("</td><td>")
					.append(String.valueOf(m.getOccurrences())).appendHtml("</td><td>");
			Section<?> markup = Sections.get(context, m.getSectionId());
			if (markup == null) {
				result.append(m.getTitle());
			}
			else {
				result.appendHtmlTag("a", "href", KnowWEUtils.getURLLink(markup)).append(m.getTitle()).appendHtml("</a>");
			}
			if (m.hasError()) {
				result.appendHtml(" <span class='error'>").append(m.getError()).appendHtml("</span>");
			}
			result.appendHtml("</td></tr>");
		}
		result.appendHtml("</table>");
		if (current.size() > REPORTED_QUERIES) {
			result.append("Only the " + REPORTED_QUERIES + " slowest of " + current.size() + " queries are shown.");
		}
	}

	private static String format(long millis) {
		return millis < 0 ? "" : millis + " ms";
	}

	@Override
	public boolean equals(Object other) {
		if (this == other) return true;
		if (!(other instanceof SparqlBenchmarkOperation operation)) return false;
		return Objects.equals(section.getID(), operation.section.getID());
	}

	@Override
	public int hashCode() {
		return Objects.hash(SparqlBenchmarkOperation.class, section.getID());
	}

	private record BenchmarkQuery(Rdf2GoCore core, String query, QueryMeasurement measurement) {
	}

	/**
	 * Identifies a query by the core it runs on (by identity) and its text.
	 */
	private record QueryKey(Rdf2GoCore core, String query) {
	}
}
