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

package de.knowwe.ontology.sparql.explain;

import de.knowwe.core.Attributes;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.user.UserContext;
import de.knowwe.ontology.sparql.SparqlContentType;
import de.knowwe.tools.DefaultTool;
import de.knowwe.tools.Tool;
import de.knowwe.tools.ToolProvider;
import de.knowwe.tools.ToolTarget;
import de.knowwe.util.Icon;

/**
 * Offers admins to analyze the performance of the query of a %%Sparql markup: one tool "Analyze performance" with a
 * dropdown for the result as text (default), as graph and as Graphviz file, see {@link SparqlExplainAction}.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class SparqlExplainToolProvider implements ToolProvider {

	public static final String TITLE = "Analyze performance";
	/**
	 * Right below the help of the markup ({@link Tool#CATEGORY_HELP}), above the edit tools.
	 */
	public static final String CATEGORY = "01-info/05-analyze";
	private static final String DESCRIPTION = "Runs the query once without cache and shows how the triple store executed "
											  + "it: the order of the steps, how many rows each step produced and how "
											  + "long it took. Helps to find out why a query is slow.";

	@Override
	public boolean hasTools(Section<?> section, UserContext userContext) {
		if (!userContext.userIsAdmin()) return false;
		Section<SparqlContentType> query = Sections.successor(section, SparqlContentType.class);
		return query != null && !SparqlContentType.isConstructQuery(query);
	}

	@Override
	public Tool[] getTools(Section<?> section, UserContext userContext) {
		if (!hasTools(section, userContext)) return new Tool[0];
		return new Tool[] {
				tool(section, "As text", DESCRIPTION + " As text, with a summary of the slowest steps.",
						SparqlExplainAction.FORMAT_TEXT, 2),
				tool(section, "As graph", DESCRIPTION + " As graph (RDF4J stores only, needs Graphviz on the server).",
						SparqlExplainAction.FORMAT_SVG, 1),
				tool(section, "Download as DOT file", DESCRIPTION + " As Graphviz file (RDF4J stores only).",
						SparqlExplainAction.FORMAT_DOT, 0) };
	}

	/**
	 * The tools share one target group, so the tool menu shows them as one tool with a dropdown; the one with the
	 * highest priority is executed when clicking the tool itself.
	 */
	private static Tool tool(Section<?> section, String label, String description, String format, int priority) {
		String url = "action/SparqlExplainAction?" + Attributes.SECTION_ID + "=" + section.getID()
					 + "&amp;" + SparqlExplainAction.PARAM_FORMAT + "=" + format;
		DefaultTool tool = SparqlExplainAction.FORMAT_DOT.equals(format)
				? new DefaultTool(Icon.TACHOMETER, label, description, url, Tool.ActionType.HREF, CATEGORY)
				: new DefaultTool(Icon.TACHOMETER, label, description, "window.open('" + url + "', '_blank')",
				Tool.ActionType.ONCLICK, CATEGORY);
		tool.setTarget(new ToolTarget(TITLE, label, 0, priority));
		return tool;
	}
}
