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
import org.jetbrains.annotations.Nullable;

/**
 * The measurements of one query of a SPARQL benchmark: the durations of the measured runs (without the warmup runs),
 * the number of result rows and the error, if a run failed. A query is not run any further after its first failure.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class QueryMeasurement {

	private final String title;
	private final String sectionId;
	private final String coreName;
	private final String query;
	private final int occurrences;
	private final List<Long> durations = Collections.synchronizedList(new ArrayList<>());
	private volatile int rows = -1;
	private volatile String error = null;

	public QueryMeasurement(@NotNull String title, @NotNull String sectionId, @NotNull String coreName, @NotNull String query, int occurrences) {
		this.title = title;
		this.sectionId = sectionId;
		this.coreName = coreName;
		this.query = query;
		this.occurrences = occurrences;
	}

	/**
	 * Returns the title of the article containing the (first) markup with the query.
	 */
	public String getTitle() {
		return title;
	}

	/**
	 * Returns the id of the (first) section with the query.
	 */
	public String getSectionId() {
		return sectionId;
	}

	public String getCoreName() {
		return coreName;
	}

	public String getQuery() {
		return query;
	}

	/**
	 * Returns the number of markups in the wiki that run this query on the same ontology.
	 */
	public int getOccurrences() {
		return occurrences;
	}

	void addDuration(long millis) {
		durations.add(millis);
	}

	void setRows(int rows) {
		this.rows = rows;
	}

	void setError(@NotNull String error) {
		this.error = error;
	}

	public List<Long> getDurations() {
		synchronized (durations) {
			return new ArrayList<>(durations);
		}
	}

	/**
	 * Returns the number of rows of the result, or -1 if the query did not complete.
	 */
	public int getRows() {
		return rows;
	}

	@Nullable
	public String getError() {
		return error;
	}

	public boolean hasError() {
		return error != null;
	}

	/**
	 * Returns the median of the measured durations in milliseconds, or -1 if there is no measured run. For an even
	 * number of runs, it is the mean of the two middle values (rounded down).
	 */
	public long getMedian() {
		return median(getDurations());
	}

	/**
	 * Returns the median of the given durations, or -1 if there are none. For an even number of durations, it is the
	 * mean of the two middle values (rounded down).
	 */
	static long median(List<Long> durations) {
		if (durations.isEmpty()) return -1;
		List<Long> sorted = new ArrayList<>(durations);
		Collections.sort(sorted);
		int middle = sorted.size() / 2;
		if (sorted.size() % 2 == 1) return sorted.get(middle);
		return (sorted.get(middle - 1) + sorted.get(middle)) / 2;
	}

	public long getMin() {
		return getDurations().stream().mapToLong(Long::longValue).min().orElse(-1);
	}

	public long getMax() {
		return getDurations().stream().mapToLong(Long::longValue).max().orElse(-1);
	}
}
