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

import java.util.Arrays;

import de.knowwe.core.Attributes;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.user.UserContext;
import de.knowwe.core.utils.progress.LongOperation;
import de.knowwe.core.utils.progress.LongOperationToolProvider;
import de.knowwe.tools.DefaultTool;
import de.knowwe.tools.Tool;
import de.knowwe.util.Icon;

/**
 * Offers the tools to start the {@link SparqlBenchmarkOperation} of a {@link SparqlBenchmarkMarkup} and to download
 * the results of its last run as Excel file.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class SparqlBenchmarkToolProvider extends LongOperationToolProvider {

	public SparqlBenchmarkToolProvider() {
		super(Icon.TACHOMETER, "Run SPARQL benchmark",
				"Runs all SPARQL queries of the wiki several times without the result cache and logs their durations.",
				Tool.CATEGORY_EXECUTE);
	}

	@Override
	public Tool[] getTools(Section<?> section, UserContext userContext) {
		Tool[] tools = super.getTools(section, userContext);
		Tool[] result = Arrays.copyOf(tools, tools.length + 1);
		result[tools.length] = new DefaultTool(Icon.DOWNLOAD, "Download benchmark results",
				"Downloads the results of the last SPARQL benchmark as Excel file, with all queries.",
				"action/SparqlBenchmarkDownloadAction?" + Attributes.SECTION_ID + "=" + section.getID()
				+ "&amp;_=" + System.currentTimeMillis(),
				Tool.ActionType.HREF, Tool.CATEGORY_DOWNLOAD);
		return result;
	}

	@Override
	public LongOperation getOperation(Section<?> section) {
		return new SparqlBenchmarkOperation(Sections.cast(section, SparqlBenchmarkMarkup.class));
	}
}
