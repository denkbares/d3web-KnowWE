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

import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import de.knowwe.core.kdom.basicType.TimeStampType;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.rendering.NothingRenderer;
import de.knowwe.kdom.defaultMarkup.DefaultMarkup;
import de.knowwe.kdom.defaultMarkup.DefaultMarkupType;
import de.knowwe.ontology.sparql.SparqlContentType;
import de.knowwe.ontology.sparql.SparqlMarkupType;

/**
 * Markup offering a tool to run all SPARQL queries of the wiki one after another, several times and without the result
 * cache, and to log their durations. Used to compare the performance of triple stores (e.g. GraphDB vs. plain RDF4J)
 * on the data of a real wiki.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class SparqlBenchmarkMarkup extends DefaultMarkupType {

	public static final String MARKUP_NAME = "SparqlBenchmark";
	public static final String WARMUP = "warmup";
	public static final String RUNS = "runs";
	public static final String TIMEOUT = SparqlMarkupType.TIMEOUT;
	public static final String MODE = "mode";

	public static final int DEFAULT_WARMUP = 1;
	public static final int DEFAULT_RUNS = 3;
	public static final long DEFAULT_TIMEOUT = TimeUnit.MINUTES.toMillis(5);

	/**
	 * How the queries are run: one after another, or all at once (the thread pools of the ontologies decide how many of
	 * them really run in parallel).
	 */
	public enum Mode {
		sequential, parallel, both
	}

	public static final Mode DEFAULT_MODE = Mode.both;

	private static final DefaultMarkup MARKUP;

	static {
		MARKUP = new DefaultMarkup(MARKUP_NAME);
		MARKUP.addAnnotation(WARMUP, false, Pattern.compile("\\d+"));
		MARKUP.addAnnotationRenderer(WARMUP, NothingRenderer.getInstance());
		MARKUP.addAnnotation(RUNS, false, Pattern.compile("[1-9]\\d*"));
		MARKUP.addAnnotationRenderer(RUNS, NothingRenderer.getInstance());
		MARKUP.addAnnotation(TIMEOUT, false, Pattern.compile("\\d+(\\.\\d+)?|" + TimeStampType.DURATION));
		MARKUP.addAnnotationRenderer(TIMEOUT, NothingRenderer.getInstance());
		MARKUP.addAnnotation(MODE, false, Mode.class);
		MARKUP.addAnnotationRenderer(MODE, NothingRenderer.getInstance());

		MARKUP.setDocumentation("""
				Runs all SPARQL queries of the wiki to measure the performance of the triple store.
				<p>The tool <i>Run SPARQL benchmark</i> collects the queries of all markups with a SPARQL query
				(e.g. <code>%%Sparql</code>) and runs them, first the warmup runs and then the measured runs, always
				without the result cache. A query that is used by several markups on the same ontology is run only once.
				A query is not run any further after its first failure (e.g. a timeout).</p>
				<p>In the mode <code>sequential</code> the queries run one after another, each query with all its runs.
				In the mode <code>parallel</code> each run starts all queries at once and waits for all of them; the
				SPARQL thread pool of each ontology (system property <code>semanticcore.sparql.threads.count</code>,
				default: number of processors - 1) decides how many really run in parallel. The durations of the single
				queries then include waiting for the others. For each mode the time for one pass over all queries is
				reported: the sum of the medians (sequential) or the median of the durations of the runs (parallel).</p>
				<p>The durations of each query and a summary are written to the log of the wiki (logger
				<code>de.knowwe.ontology.sparql.benchmark</code>), the slowest queries are also shown below the markup.
				The measured time includes waiting for a free thread of the SPARQL thread pool, so the wiki should be
				idle during the benchmark.</p>
				<p>To compare triple stores, run the benchmark once per store, e.g. with the system property
				<code>knowwe.ontology.ruleset.override</code> set to <code>RDF_RDF4J</code> (RDF4J in memory),
				<code>RDF_RDF4J_OPTIMIZED</code> (RDF4J in memory, BIND/UNION groups evaluated with the outer bindings
				like in GraphDB) or <code>RDF_FS_RDF4J</code> (RDF4J native store).</p>
				""");
		MARKUP.getAnnotation(WARMUP)
				.setDocumentation("Number of runs per query before the measured runs, not measured (default is "
								  + DEFAULT_WARMUP + ").")
				.setExample("@" + WARMUP + ": 2");
		MARKUP.getAnnotation(RUNS)
				.setDocumentation("Number of measured runs per query (default is " + DEFAULT_RUNS + ").")
				.setExample("@" + RUNS + ": 5");
		MARKUP.getAnnotation(TIMEOUT)
				.setDocumentation("Timeout of each run of a query, as duration or in seconds (default is 5 min). It "
								  + "replaces the timeouts of the markups of the queries.")
				.setExample("@" + TIMEOUT + ": 2min");
		MARKUP.getAnnotation(MODE)
				.setDocumentation("Runs the queries one after another, all at once, or first one after another and "
								  + "then all at once (default is <code>" + DEFAULT_MODE + "</code>).")
				.setValueDocumentation(Mode.sequential.name(), "One query after another.")
				.setValueDocumentation(Mode.parallel.name(), "All queries at once, as far as the SPARQL thread pools allow.")
				.setValueDocumentation(Mode.both.name(), "First sequential, then parallel.")
				.setExample("@" + MODE + ": " + Mode.parallel);
	}

	public SparqlBenchmarkMarkup() {
		super(MARKUP);
	}

	public static int getWarmup(Section<SparqlBenchmarkMarkup> section) {
		return getNumber(section, WARMUP, DEFAULT_WARMUP);
	}

	public static int getRuns(Section<SparqlBenchmarkMarkup> section) {
		return getNumber(section, RUNS, DEFAULT_RUNS);
	}

	public static Mode getMode(Section<SparqlBenchmarkMarkup> section) {
		String value = getAnnotation(section, MODE);
		if (value == null) return DEFAULT_MODE;
		try {
			return Mode.valueOf(value.trim());
		}
		catch (IllegalArgumentException e) {
			return DEFAULT_MODE;
		}
	}

	public static long getTimeout(Section<SparqlBenchmarkMarkup> section) {
		return SparqlContentType.getTimeout(section, DEFAULT_TIMEOUT);
	}

	private static int getNumber(Section<SparqlBenchmarkMarkup> section, String annotation, int defaultValue) {
		String value = getAnnotation(section, annotation);
		if (value == null) return defaultValue;
		try {
			return Integer.parseInt(value.trim());
		}
		catch (NumberFormatException e) {
			return defaultValue;
		}
	}
}
