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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.eclipse.rdf4j.query.TupleQueryResult;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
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
import de.knowwe.ontology.sparql.benchmark.SparqlBenchmarkMarkup.Mode;
import de.knowwe.rdf2go.Rdf2GoCore;
import de.knowwe.rdf2go.sparql.utils.RenderOptions;

/**
 * Runs all SPARQL queries of the wiki, first the warmup runs and then the measured runs, always without the result
 * cache, and logs the durations. The queries run one after another (each query with all its runs), all at once (each
 * run starts all queries and waits for all of them), or both. A query used by several markups on the same ontology is
 * run only once.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class SparqlBenchmarkOperation extends AbstractLongOperation {

	private static final Logger LOGGER = LoggerFactory.getLogger(SparqlBenchmarkOperation.class);
	private static final int REPORTED_QUERIES = 50;

	private final Section<SparqlBenchmarkMarkup> section;
	private final List<BenchmarkRun> runs = Collections.synchronizedList(new ArrayList<>());
	private volatile String setup = "";
	private volatile long startTime = -1;

	public SparqlBenchmarkOperation(@NotNull Section<SparqlBenchmarkMarkup> section) {
		this.section = section;
	}

	@Override
	public void execute(UserActionContext context) throws InterruptedException {
		runs.clear();
		startTime = System.currentTimeMillis();
		int warmup = SparqlBenchmarkMarkup.getWarmup(section);
		int measured = SparqlBenchmarkMarkup.getRuns(section);
		long timeout = SparqlBenchmarkMarkup.getTimeout(section);
		Mode mode = SparqlBenchmarkMarkup.getMode(section);
		ArticleManager articleManager = section.getArticleManager();

		getProgressListener().updateProgress(0, "Waiting for the compilation to finish...");
		articleManager.getCompilerManager().awaitTermination();

		List<BenchmarkQuery> queries = collectQueries(articleManager, context);
		Set<Rdf2GoCore> cores = new LinkedHashSet<>();
		queries.forEach(query -> cores.add(query.core()));
		setup = "mode " + mode + ", warmup " + warmup + ", runs " + measured + ", timeout " + Stopwatch.getDisplay(timeout)
					   + ", SPARQL threads per ontology " + getSparqlThreadCount()
					   + ", stores " + cores.stream().map(SparqlBenchmarkOperation::describe).collect(Collectors.joining(", "));
		LOGGER.info("SPARQL benchmark started: {} queries, {}", queries.size(), setup);

		List<Mode> modes = mode == Mode.both ? List.of(Mode.sequential, Mode.parallel) : List.of(mode);
		for (int i = 0; i < modes.size(); i++) {
			BenchmarkRun run = new BenchmarkRun(modes.get(i), queries.stream().map(BenchmarkQuery::newMeasurement).toList());
			runs.add(run);
			Progress progress = new Progress(i, modes.size());
			Stopwatch total = new Stopwatch().start();
			if (run.getMode() == Mode.parallel) {
				runParallel(queries, run, warmup, measured, timeout, progress);
			}
			else {
				runSequential(queries, run, warmup, measured, timeout, progress);
			}
			run.setTotalMillis(total.getTime());
			logSummary(run, setup);
		}

		addMessage(Messages.info("SPARQL benchmark finished: " + runs.stream().map(SparqlBenchmarkOperation::summarize)
				.collect(Collectors.joining("; ")) + ". Details are in the log."));
		getProgressListener().updateProgress(1f, "Done");
	}

	/**
	 * Runs one query after another, each query with all its runs.
	 */
	private void runSequential(List<BenchmarkQuery> queries, BenchmarkRun run, int warmup, int measured, long timeout, Progress progress) throws InterruptedException {
		List<QueryMeasurement> measurements = run.getMeasurements();
		for (int i = 0; i < queries.size(); i++) {
			progress.update(this, (float) i / queries.size(), "sequential, query " + (i + 1) + " of " + queries.size()
															  + " (" + measurements.get(i).getTitle() + ")");
			for (int r = 0; r < warmup + measured && !measurements.get(i).hasError(); r++) {
				LongOperationUtils.checkCancel();
				runOnce(queries.get(i), measurements.get(i), timeout, r >= warmup);
				if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
			}
			log(run.getMode(), i + 1, queries.size(), measurements.get(i));
		}
	}

	/**
	 * Each run starts all queries (that did not fail yet) at once and waits until all of them are finished. The
	 * SPARQL thread pools of the ontologies decide how many of them really run in parallel.
	 */
	private void runParallel(List<BenchmarkQuery> queries, BenchmarkRun run, int warmup, int measured, long timeout, Progress progress) throws InterruptedException {
		List<QueryMeasurement> measurements = run.getMeasurements();
		AtomicInteger threadCount = new AtomicInteger();
		ExecutorService callers = Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "SparqlBenchmark-" + threadCount.incrementAndGet());
			thread.setDaemon(true);
			return thread;
		});
		try {
			for (int r = 0; r < warmup + measured; r++) {
				LongOperationUtils.checkCancel();
				boolean isMeasured = r >= warmup;
				progress.update(this, (float) r / (warmup + measured), "parallel, " + (isMeasured
						? "measured run " + (r - warmup + 1) + " of " + measured
						: "warmup run " + (r + 1) + " of " + warmup));
				List<Future<?>> futures = new ArrayList<>();
				Stopwatch pass = new Stopwatch().start();
				for (int i = 0; i < queries.size(); i++) {
					if (measurements.get(i).hasError()) continue;
					BenchmarkQuery query = queries.get(i);
					QueryMeasurement measurement = measurements.get(i);
					futures.add(callers.submit(() -> runOnce(query, measurement, timeout, isMeasured)));
				}
				for (Future<?> future : futures) {
					try {
						future.get();
					}
					catch (ExecutionException e) {
						LOGGER.error("Unexpected error in the SPARQL benchmark", e.getCause());
					}
				}
				if (isMeasured) run.addPassDuration(pass.getTime());
			}
		}
		finally {
			callers.shutdownNow();
		}
		for (int i = 0; i < queries.size(); i++) {
			log(run.getMode(), i + 1, queries.size(), measurements.get(i));
		}
	}

	/**
	 * Runs the query once and adds its duration to the measurement if the run is measured. Records the error if the
	 * query fails.
	 */
	private static void runOnce(BenchmarkQuery query, QueryMeasurement measurement, long timeout, boolean measured) {
		Rdf2GoCore.Options options = new Rdf2GoCore.Options().noCache().timeout(timeout);
		Stopwatch stopwatch = new Stopwatch().start();
		try {
			int rows = 0;
			try (TupleQueryResult result = query.core().sparqlSelect(query.query(), options)) {
				while (result.hasNext()) {
					result.next();
					rows++;
				}
			}
			if (measured) measurement.addDuration(stopwatch.getTime());
			measurement.setRows(rows);
		}
		catch (RuntimeException e) {
			if (Thread.currentThread().isInterrupted() || e.getCause() instanceof InterruptedException) {
				// canceled, keep the interrupted state for the caller
				Thread.currentThread().interrupt();
				return;
			}
			measurement.setError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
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
			result.add(new BenchmarkQuery(key.core(), key.query(), first.getTitle(), first.getID(), sections.size()));
		});
		return result;
	}

	private static String getSparqlThreadCount() {
		int defaultCount = Runtime.getRuntime().availableProcessors() - 1;
		return String.valueOf(Integer.getInteger(Rdf2GoCore.SEMANTICCORE_SPARQL_THREADS_COUNT, defaultCount));
	}

	private static void log(Mode mode, int index, int count, QueryMeasurement m) {
		String query = m.getQuery().replaceAll("\\s+", " ").trim();
		if (m.hasError()) {
			LOGGER.info("SPARQL benchmark {} [{}/{}] {} ({}, {}x): FAILED after {} measured runs: {} | {}",
					mode, index, count, m.getTitle(), m.getSectionId(), m.getOccurrences(), m.getDurations().size(), m.getError(), query);
		}
		else {
			LOGGER.info("SPARQL benchmark {} [{}/{}] {} ({}, {}x): median {} ms, min {} ms, max {} ms, rows {}, runs {} | {}",
					mode, index, count, m.getTitle(), m.getSectionId(), m.getOccurrences(), m.getMedian(), m.getMin(), m.getMax(),
					m.getRows(), m.getDurations(), query);
		}
	}

	private static void logSummary(BenchmarkRun run, String setup) {
		LOGGER.info("SPARQL benchmark {} finished: {} ({})\nSlowest queries (median):\n{}", run.getMode(), summarize(run), setup,
				sortByMedian(run.getMeasurements()).stream().limit(REPORTED_QUERIES)
						.map(m -> "  " + (m.hasError() ? "FAILED" : m.getMedian() + " ms") + "  " + m.getTitle()
								  + " (" + m.getSectionId() + ")" + (m.hasError() ? ": " + m.getError() : ""))
						.collect(Collectors.joining("\n")));
	}

	/**
	 * Returns a one-line summary of the run, e.g. for the log or the report.
	 */
	static String summarize(BenchmarkRun run) {
		String pass = run.getMode() == Mode.parallel
				? "time per pass " + Stopwatch.getDisplay(run.getPassMillis()) + " (median of " + run.getPassDurations() + " ms)"
				: "time per pass " + Stopwatch.getDisplay(run.getPassMillis()) + " (sum of medians)";
		return run.getMode() + ": " + run.getMeasurements().size() + " queries, " + run.getFailedCount() + " failed, "
			   + pass + ", total time " + Stopwatch.getDisplay(run.getTotalMillis());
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
	 * Returns the benchmark operation registered for the given markup, or null if there is none.
	 */
	@Nullable
	public static SparqlBenchmarkOperation getOperation(Section<SparqlBenchmarkMarkup> section) {
		return LongOperationUtils.getLongOperations(section).stream()
				.filter(SparqlBenchmarkOperation.class::isInstance)
				.map(SparqlBenchmarkOperation.class::cast)
				.findFirst().orElse(null);
	}

	/**
	 * Returns the settings of the current or last benchmark: mode, runs, timeout, threads and stores.
	 */
	public String getSetup() {
		return setup;
	}

	/**
	 * Returns the start time of the current or last benchmark, or -1 if it was not started yet.
	 */
	public long getStartTime() {
		return startTime;
	}

	/**
	 * Returns the runs of the current or last benchmark that are finished, one per mode, in the order they were run.
	 */
	public List<BenchmarkRun> getFinishedRuns() {
		return getRuns().stream().filter(run -> run.getTotalMillis() >= 0).toList();
	}

	/**
	 * Returns the runs of the current or last benchmark, one per mode, in the order they were run.
	 */
	public List<BenchmarkRun> getRuns() {
		synchronized (runs) {
			return new ArrayList<>(runs);
		}
	}

	@Override
	public void renderReport(UserActionContext context, RenderResult result) {
		super.renderReport(context, result);
		for (BenchmarkRun run : getRuns()) {
			if (run.getTotalMillis() < 0) continue;
			result.appendHtml("<p><b>").append(summarize(run)).appendHtml("</b></p>");
			renderTable(context, run.getMeasurements(), result);
		}
	}

	private static void renderTable(UserActionContext context, List<QueryMeasurement> measurements, RenderResult result) {
		result.appendHtml("<table class='sparql-benchmark'><tr><th>Median</th><th>Min</th><th>Max</th><th>Rows</th>"
						  + "<th>Markups</th><th>Query</th></tr>");
		for (QueryMeasurement m : sortByMedian(measurements).stream().limit(REPORTED_QUERIES).toList()) {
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
		if (measurements.size() > REPORTED_QUERIES) {
			result.append("Only the " + REPORTED_QUERIES + " slowest of " + measurements.size() + " queries are shown.");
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

	/**
	 * A query to measure: the core it runs on, its text and the (first) markup using it.
	 */
	private record BenchmarkQuery(Rdf2GoCore core, String query, String title, String sectionId, int occurrences) {

		QueryMeasurement newMeasurement() {
			return new QueryMeasurement(title, sectionId, core.getName(), query, occurrences);
		}
	}

	/**
	 * Identifies a query by the core it runs on (by identity) and its text.
	 */
	private record QueryKey(Rdf2GoCore core, String query) {
	}

	/**
	 * Maps the progress of one mode to its share of the overall progress.
	 */
	private record Progress(int index, int count) {

		void update(SparqlBenchmarkOperation operation, float progress, String message) {
			operation.getProgressListener().updateProgress((index + progress) / count, message);
		}
	}
}
