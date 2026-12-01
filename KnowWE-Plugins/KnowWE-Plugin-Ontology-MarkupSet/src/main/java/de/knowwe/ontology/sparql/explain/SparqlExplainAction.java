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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.http.HttpServletResponse;

import de.knowwe.core.action.AbstractAction;
import de.knowwe.core.action.UserActionContext;
import de.knowwe.core.compile.Compilers;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.ontology.sparql.SparqlContentType;
import de.knowwe.ontology.sparql.SparqlMarkupType;
import de.knowwe.rdf2go.Rdf2GoCompiler;
import de.knowwe.rdf2go.Rdf2GoCore;
import de.knowwe.rdf2go.SparqlExplainer;
import de.knowwe.rdf2go.utils.Rdf2GoUtils;

/**
 * Analyzes the performance of the query of a %%Sparql markup: executes it once and returns how the triple store
 * executed it (execution profile; GraphDB: its estimated execution plan). {@code format=text} (default) as plain text
 * with a summary of the slowest steps, {@code format=svg} as graph (rendered with Graphviz {@code dot} on the server),
 * {@code format=dot} as Graphviz file. Only for admins, because the query is executed again without the result cache.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class SparqlExplainAction extends AbstractAction {

	public static final String PARAM_FORMAT = "format";
	public static final String FORMAT_TEXT = "text";
	public static final String FORMAT_SVG = "svg";
	public static final String FORMAT_DOT = "dot";

	@Override
	public Access requiredAccess() {
		return Access.ADMIN;
	}

	@Override
	public void execute(UserActionContext context) throws IOException {
		// getSection also asserts the read access rights of the user for the requested section
		Section<?> section = getSection(context);
		Section<SparqlMarkupType> markup = Sections.ancestor(section, SparqlMarkupType.class);
		if (markup == null && section.get() instanceof SparqlMarkupType) markup = Sections.cast(section, SparqlMarkupType.class);
		Section<SparqlContentType> querySection = Sections.successor(markup, SparqlContentType.class);
		if (markup == null || querySection == null) {
			context.sendError(HttpServletResponse.SC_GONE, "Query not found, probably the page has been edited. Please reload the page.");
			return;
		}
		if (SparqlContentType.isConstructQuery(querySection)) {
			context.sendError(HttpServletResponse.SC_BAD_REQUEST, "Only SELECT queries can be explained.");
			return;
		}
		Collection<Rdf2GoCompiler> compilers = Compilers.getCompilers(context, markup, Rdf2GoCompiler.class);
		if (compilers.isEmpty()) {
			context.sendError(HttpServletResponse.SC_NOT_FOUND, "The query is not compiled by any ontology.");
			return;
		}
		Rdf2GoCore core = compilers.iterator().next().getRdf2GoCore();
		String sparql = Rdf2GoUtils.createSparqlString(core, querySection.getText());
		int timeoutSeconds = (int) Math.max(1, TimeUnit.MILLISECONDS.toSeconds(SparqlContentType.getTimeout(markup)));
		String format = String.valueOf(context.getParameter(PARAM_FORMAT, FORMAT_TEXT)).toLowerCase(Locale.ROOT);

		long start = System.nanoTime();
		SparqlExplainer.Plan plan = SparqlExplainer.explain(core, sparql, timeoutSeconds);
		long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

		switch (format) {
			case FORMAT_SVG -> {
				if (plan.dot() == null) {
					sendText(context, "The " + plan.store() + " store provides its execution plan only as text.\n\n" + plan.text());
					return;
				}
				byte[] svg;
				try {
					svg = SparqlExplainer.renderSvg(plan.dot());
				}
				catch (IOException e) {
					context.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage()
							+ ". Use the text or the DOT download instead.");
					return;
				}
				context.setContentType("image/svg+xml");
				try (OutputStream out = context.getOutputStream()) {
					out.write(svg);
				}
			}
			case FORMAT_DOT -> {
				if (plan.dot() == null) {
					context.sendError(HttpServletResponse.SC_NOT_FOUND, "The " + plan.store() + " store provides its execution plan only as text.");
					return;
				}
				context.setContentType("text/vnd.graphviz; charset=UTF-8");
				context.setContentDisposition("attachment", "execution-profile_" + section.getID() + ".dot");
				try (OutputStream out = context.getOutputStream()) {
					out.write(plan.dot().getBytes(StandardCharsets.UTF_8));
				}
			}
			default -> sendText(context, plan.summary() == null
					? "Estimated execution plan of " + plan.store() + " for the query on '" + section.getTitle()
					  + "' (created in " + millis + " ms; " + plan.store() + " shows its estimates, the query itself "
					  + "is not executed).\n\n" + plan.text()
					: "Execution profile of " + plan.store() + " for the query on '" + section.getTitle()
					  + "' (executed once without cache in " + millis + " ms, timeout " + timeoutSeconds + " s).\n\n"
					  + plan.summary()
					  + "\nAll steps (resultSizeActual / totalTimeActual are measured, costEstimate / resultSizeEstimate "
					  + "are the estimates of the join optimizer, 'new scope' marks groups evaluated without the "
					  + "bindings of their surroundings):\n\n" + plan.text());
		}
	}

	private static void sendText(UserActionContext context, String text) throws IOException {
		context.setContentType("text/plain; charset=UTF-8");
		try (OutputStream out = context.getOutputStream()) {
			out.write(text.getBytes(StandardCharsets.UTF_8));
		}
	}
}
