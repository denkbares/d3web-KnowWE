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

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;

import jakarta.servlet.http.HttpServletResponse;

import de.knowwe.core.action.AbstractAction;
import de.knowwe.core.action.UserActionContext;
import de.knowwe.core.kdom.parsing.Section;

/**
 * Downloads the results of the last run of a {@link SparqlBenchmarkMarkup} as Excel file.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class SparqlBenchmarkDownloadAction extends AbstractAction {

	public static final String CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

	/**
	 * Reading the section is enough: the action only returns the durations of queries the user can already see on the
	 * pages of the wiki, it changes nothing.
	 */
	@Override
	public Access requiredAccess() {
		return Access.READ;
	}

	@Override
	public void execute(UserActionContext context) throws IOException {
		// getSection also asserts the read access rights of the user for the requested section
		Section<SparqlBenchmarkMarkup> section = getSection(context, SparqlBenchmarkMarkup.class);
		SparqlBenchmarkOperation operation = SparqlBenchmarkOperation.getOperation(section);
		List<BenchmarkRun> runs = operation == null ? List.of() : operation.getFinishedRuns();
		if (runs.isEmpty()) {
			context.sendError(HttpServletResponse.SC_NOT_FOUND, "There are no results yet, run the SPARQL benchmark first.");
			return;
		}
		String time = new SimpleDateFormat("yyyy-MM-dd_HH-mm").format(new Date(operation.getStartTime()));
		context.setContentType(CONTENT_TYPE);
		context.setContentDisposition("attachment", "sparql-benchmark_" + time + ".xlsx");
		try (OutputStream out = context.getOutputStream()) {
			SparqlBenchmarkExcel.write(runs, operation.getSetup(), out);
		}
	}
}
