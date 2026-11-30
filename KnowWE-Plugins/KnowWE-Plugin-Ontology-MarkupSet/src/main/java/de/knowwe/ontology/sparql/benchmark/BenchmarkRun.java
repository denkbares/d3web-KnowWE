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
import java.util.List;

import org.jetbrains.annotations.NotNull;

import de.knowwe.ontology.sparql.benchmark.SparqlBenchmarkMarkup.Mode;

/**
 * The result of running all queries in one mode: the measurements of the queries, the durations of the measured passes
 * over all queries (parallel mode only) and the total time including the warmup.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class BenchmarkRun {

	private final Mode mode;
	private final List<QueryMeasurement> measurements;
	private final List<Long> passDurations = Collections.synchronizedList(new ArrayList<>());
	private volatile long totalMillis = -1;

	public BenchmarkRun(@NotNull Mode mode, @NotNull List<QueryMeasurement> measurements) {
		this.mode = mode;
		this.measurements = List.copyOf(measurements);
	}

	public Mode getMode() {
		return mode;
	}

	/**
	 * Returns the measurements of all queries, in the order the queries were collected.
	 */
	public List<QueryMeasurement> getMeasurements() {
		return measurements;
	}

	void addPassDuration(long millis) {
		passDurations.add(millis);
	}

	/**
	 * Returns the durations of the measured passes over all queries (only in parallel mode, where all queries of a pass
	 * run at once).
	 */
	public List<Long> getPassDurations() {
		synchronized (passDurations) {
			return new ArrayList<>(passDurations);
		}
	}

	void setTotalMillis(long totalMillis) {
		this.totalMillis = totalMillis;
	}

	/**
	 * Returns the time of the complete run including the warmup, or -1 if the run is not finished.
	 */
	public long getTotalMillis() {
		return totalMillis;
	}

	/**
	 * Returns the time for one pass over all queries: the sum of the medians of the successful queries when running
	 * sequentially, the median of the measured passes when running in parallel. Returns -1 if there is no measured
	 * pass yet.
	 */
	public long getPassMillis() {
		if (mode == Mode.parallel) {
			return QueryMeasurement.median(getPassDurations());
		}
		List<QueryMeasurement> measured = measurements.stream().filter(m -> !m.getDurations().isEmpty()).toList();
		if (measured.isEmpty()) return -1;
		return measured.stream().filter(m -> !m.hasError()).mapToLong(QueryMeasurement::getMedian).sum();
	}

	public long getFailedCount() {
		return measurements.stream().filter(QueryMeasurement::hasError).count();
	}
}
