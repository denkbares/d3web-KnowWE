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

package de.knowwe.rdf2go;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.explanation.Explanation;
import org.eclipse.rdf4j.query.explanation.GenericPlanNode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.denkbares.semanticcore.RepositoryConnection;
import com.denkbares.semanticcore.TupleQuery;
import com.denkbares.semanticcore.TupleQueryResult;

/**
 * Explains how the triple store of a {@link Rdf2GoCore} evaluates a SPARQL select query. RDF4J stores return the
 * executed plan with the actual result sizes and times of every node (also as compact Graphviz DOT, see
 * {@link #toDot(GenericPlanNode)}). GraphDB does not support
 * the RDF4J explanation, its own plan is requested with {@code FROM <http://www.ontotext.com/explain>}.
 * <p>
 * The query is executed for this (RDF4J: completely, with the given timeout), so explaining a slow query takes as long
 * as the query itself.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public final class SparqlExplainer {

	public static final String GRAPHDB_EXPLAIN_GRAPH = "http://www.ontotext.com/explain";
	private static final Pattern SELECT = Pattern.compile("\\bSELECT\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern WHERE = Pattern.compile("\\bWHERE\\b", Pattern.CASE_INSENSITIVE);
	private static final long DOT_TIMEOUT_SECONDS = 60;
	private static final Pattern VAR = Pattern.compile("Var \\(name=([^,)]+)(?:, value=(.*?))?(, anonymous)?\\)");

	/**
	 * The plan of a query.
	 *
	 * @param store the kind of store that created the plan ("RDF4J" or "GraphDB")
	 * @param text    the plan as text
	 * @param dot     the plan as Graphviz DOT, null if the store does not provide one
	 * @param summary the slowest steps and hints on typical problems, null if the store does not provide measurements
	 */
	public record Plan(@NotNull String store, @NotNull String text, @Nullable String dot, @Nullable String summary) {
	}

	private SparqlExplainer() {
	}

	/**
	 * Executes the given select query on the core and returns its plan.
	 *
	 * @param core           the core to query
	 * @param sparql         the query (see Rdf2GoUtils#createSparqlString), the prefixes of the core are added
	 * @param timeoutSeconds the max execution time of the query
	 */
	@NotNull
	public static Plan explain(@NotNull Rdf2GoCore core, @NotNull String sparql, int timeoutSeconds) {
		String query = core.prependPrefixesToQuery(core.getNamespaces(), sparql);
		core.getUsageLock().lock();
		try (RepositoryConnection connection = core.getRepositoryConnectionPK()) {
			return explain(connection, query, timeoutSeconds);
		}
		finally {
			core.getUsageLock().unlock();
		}
	}

	private static Plan explain(RepositoryConnection connection, String sparql, int timeoutSeconds) {
		TupleQuery query = connection.prepareTupleQuery(QueryLanguage.SPARQL, sparql);
		query.setMaxExecutionTime(timeoutSeconds);
		Explanation explanation;
		try {
			explanation = query.explain(Explanation.Level.Timed);
		}
		catch (UnsupportedOperationException e) {
			return explainWithGraphDB(connection, sparql, timeoutSeconds);
		}
		GenericPlanNode root = explanation.toGenericPlanNode();
		return new Plan("RDF4J", explanation.toString(), toDot(root), summarize(root));
	}

	private static Plan explainWithGraphDB(RepositoryConnection connection, String sparql, int timeoutSeconds) {
		TupleQuery query = connection.prepareTupleQuery(QueryLanguage.SPARQL, addGraphDBExplainGraph(sparql));
		query.setMaxExecutionTime(timeoutSeconds);
		StringBuilder text = new StringBuilder();
		try (TupleQueryResult result = query.evaluate()) {
			for (BindingSet bindings : result) {
				for (String name : bindings.getBindingNames()) {
					Value value = bindings.getValue(name);
					if (value != null) text.append(value.stringValue()).append('\n');
				}
			}
		}
		return new Plan("GraphDB", text.toString(), null, null);
	}

	/**
	 * Adds {@code FROM <http://www.ontotext.com/explain>} to the select query, right before its WHERE clause (or
	 * before its first group, if the query has no WHERE keyword). GraphDB then returns the plan instead of the result.
	 */
	@NotNull
	public static String addGraphDBExplainGraph(@NotNull String sparql) {
		Matcher select = SELECT.matcher(sparql);
		if (!select.find()) throw new IllegalArgumentException("Only SELECT queries can be explained");
		int position = sparql.indexOf('{', select.end());
		Matcher where = WHERE.matcher(sparql);
		if (where.find(select.end()) && (position < 0 || where.start() < position)) {
			position = where.start();
		}
		if (position < 0) throw new IllegalArgumentException("Query has no WHERE clause");
		return sparql.substring(0, position) + "FROM <" + GRAPHDB_EXPLAIN_GRAPH + ">\n" + sparql.substring(position);
	}

	/**
	 * Renders a DOT graph to SVG with the Graphviz {@code dot} program of the server.
	 *
	 * @throws IOException if {@code dot} is not installed, fails or takes too long
	 */
	@NotNull
	public static byte[] renderSvg(@NotNull String dot) throws IOException {
		Process process;
		try {
			process = new ProcessBuilder("dot", "-Tsvg").start();
		}
		catch (IOException e) {
			throw new IOException("Graphviz 'dot' is not installed on the server (or not on its PATH)", e);
		}
		// read output and errors concurrently, so that dot never blocks on a full pipe
		CompletableFuture<byte[]> svg = CompletableFuture.supplyAsync(() -> readFully(process.getInputStream()));
		CompletableFuture<byte[]> errors = CompletableFuture.supplyAsync(() -> readFully(process.getErrorStream()));
		try (OutputStream input = process.getOutputStream()) {
			input.write(dot.getBytes(StandardCharsets.UTF_8));
		}
		try {
			if (!process.waitFor(DOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				throw new IOException("Graphviz 'dot' took longer than " + DOT_TIMEOUT_SECONDS + " seconds");
			}
			if (process.exitValue() != 0) {
				throw new IOException("Graphviz 'dot' failed: " + new String(errors.get(), StandardCharsets.UTF_8));
			}
			return svg.get();
		}
		catch (InterruptedException e) {
			process.destroyForcibly();
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while rendering with Graphviz 'dot'", e);
		}
		catch (java.util.concurrent.ExecutionException e) {
			throw new IOException("Could not read the output of Graphviz 'dot'", e.getCause());
		}
	}

	/**
	 * Summarizes an executed plan: total time and rows, the steps with the most own time, and hints on the typical
	 * causes of slow queries (huge intermediate results, groups without the bindings of their surroundings, steps the
	 * join optimizer could not estimate).
	 */
	@NotNull
	public static String summarize(@NotNull GenericPlanNode root) {
		List<GenericPlanNode> steps = new ArrayList<>();
		collectSteps(root, steps);
		double total = root.getTotalTimeActual() == null ? 0 : root.getTotalTimeActual();
		StringBuilder summary = new StringBuilder();
		summary.append("Total: ").append(total > 0 ? millis(total) : "?").append(", ")
				.append(count(root.getResultSizeActual() == null ? 0 : root.getResultSizeActual())).append(" rows, ")
				.append(steps.size()).append(" steps.\n");
		if (Boolean.TRUE.equals(root.getTimedOut())) summary.append("The query timed out, the numbers are incomplete.\n");

		summary.append("\nSlowest steps (own time, without the steps below them):\n");
		List<GenericPlanNode> slowest = new ArrayList<>(steps);
		slowest.sort((a, b) -> Double.compare(time(b.getSelfTimeActual()), time(a.getSelfTimeActual())));
		for (int i = 0; i < Math.min(5, slowest.size()); i++) {
			GenericPlanNode step = slowest.get(i);
			double self = time(step.getSelfTimeActual());
			summary.append(String.format(Locale.ROOT, "%3d. %3.0f%%  %-9s  ", i + 1, total > 0 ? 100 * self / total : 0, millis(self)))
					.append(oneLine(step)).append("\n");
		}

		List<String> hints = new ArrayList<>();
		List<GenericPlanNode> huge = steps.stream().filter(s -> s.getResultSizeActual() >= 100_000).toList();
		if (!huge.isEmpty()) {
			hints.add(huge.size() + " step(s) produce 100K rows or more, e.g. " + oneLine(huge.get(0))
					  + ". Usually a pattern evaluated before the variables that would restrict it are bound.");
		}
		long newScopes = steps.stream().filter(s -> Boolean.TRUE.equals(s.isNewScope())).count();
		if (newScopes > 0) {
			hints.add(newScopes + " group(s) marked 'new scope' are evaluated without the bindings of their "
					  + "surroundings (e.g. a BIND inside a UNION branch) and joined afterwards.");
		}
		long unknown = steps.stream().filter(s -> s.getResultSizeEstimate() != null && s.getResultSizeEstimate() >= 1e12).count();
		if (unknown > 0) {
			hints.add(unknown + " step(s) have an unknown size estimate (est. \u221e), the join optimizer could not "
					  + "order them by cost.");
		}
		if (!hints.isEmpty()) {
			summary.append("\nHints:\n");
			for (String hint : hints) summary.append("  - ").append(hint).append("\n");
		}
		return summary.toString();
	}

	private static void collectSteps(GenericPlanNode node, List<GenericPlanNode> steps) {
		if (node.getResultSizeActual() != null) steps.add(node);
		for (GenericPlanNode child : children(node)) collectSteps(child, steps);
	}

	private static double time(Double millis) {
		return millis == null ? 0 : millis;
	}

	private static String oneLine(GenericPlanNode node) {
		String label = label(node);
		int timeLine = label.indexOf("\ntime ");
		if (timeLine >= 0) label = label.substring(0, timeLine);
		return label.replace("\nnew scope", " [new scope]").replace("\n", ", ");
	}

	/**
	 * Creates a compact DOT graph of an executed plan: only the evaluation steps (nodes with a measured result size),
	 * a statement pattern labeled with its triple, a BIND with its variables. RDF4J's own DOT also contains every
	 * variable, constant and function as a node (thousands for the KnowSEC overviews), and Graphviz 2.x rejects the
	 * empty tables in it. Steps taking more than 10% (red) or 1% (yellow) of the total time are colored, groups
	 * evaluated without the bindings of their surroundings ("new scope") have a dashed border.
	 */
	@NotNull
	public static String toDot(@NotNull GenericPlanNode root) {
		StringBuilder dot = new StringBuilder("digraph QueryPlan {\n");
		dot.append("  node [shape=box, style=\"rounded,filled\", fillcolor=white, fontname=\"Helvetica\", fontsize=10];\n");
		dot.append("  edge [arrowsize=0.6];\n");
		double total = root.getTotalTimeActual() == null ? 0 : root.getTotalTimeActual();
		int[] ids = { 0 };
		appendSteps(dot, root, null, total, ids);
		dot.append("}\n");
		return dot.toString();
	}

	private static void appendSteps(StringBuilder dot, GenericPlanNode node, String parentId, double total, int[] ids) {
		String id = parentId;
		if (node.getResultSizeActual() != null) {
			id = "n" + ids[0]++;
			dot.append("  ").append(id).append(" [label=\"").append(escape(label(node))).append('"');
			double time = node.getTotalTimeActual() == null ? 0 : node.getTotalTimeActual();
			double self = node.getSelfTimeActual() == null ? 0 : node.getSelfTimeActual();
			if (total > 0 && self / total > 0.1) dot.append(", fillcolor=\"#ff9c9c\"");
			else if (total > 0 && self / total > 0.01) dot.append(", fillcolor=\"#ffe9a8\"");
			else if (total > 0 && time / total > 0.1) dot.append(", fillcolor=\"#f2f2f2\"");
			if (Boolean.TRUE.equals(node.isNewScope())) dot.append(", style=\"rounded,filled,dashed\", penwidth=1.5");
			dot.append("];\n");
			if (parentId != null) dot.append("  ").append(parentId).append(" -> ").append(id).append(";\n");
		}
		for (GenericPlanNode child : children(node)) {
			appendSteps(dot, child, id, total, ids);
		}
	}

	private static String label(GenericPlanNode node) {
		String type = node.getType();
		StringBuilder label = new StringBuilder();
		if (type.startsWith("StatementPattern")) {
			List<String> parts = new ArrayList<>();
			for (GenericPlanNode child : children(node)) {
				Matcher var = VAR.matcher(child.getType());
				if (var.matches()) parts.add(var.group(2) != null ? shorten(var.group(2)) : var.group(3) != null ? "_" : "?" + var.group(1));
			}
			label.append(String.join("  ", parts));
		}
		else {
			label.append(type.replaceAll(" \\(new scope\\)", ""));
			List<String> binds = new ArrayList<>();
			for (GenericPlanNode child : children(node)) {
				if (child.getType().startsWith("ExtensionElem (")) binds.add("?" + child.getType().replaceAll("ExtensionElem \\((.*)\\)", "$1"));
			}
			if (!binds.isEmpty()) label.append(" ").append(String.join(", ", binds));
			if (node.getAlgorithm() != null) label.append(" (").append(node.getAlgorithm()).append(")");
			if (Boolean.TRUE.equals(node.isNewScope())) label.append("\nnew scope");
		}
		label.append("\nrows ").append(count(node.getResultSizeActual()));
		if (node.getResultSizeEstimate() != null) label.append(" (est. ").append(count(node.getResultSizeEstimate())).append(")");
		if (node.getTotalTimeActual() != null) {
			label.append("\ntime ").append(millis(node.getTotalTimeActual()));
			if (node.getSelfTimeActual() != null) label.append(" (self ").append(millis(node.getSelfTimeActual())).append(")");
		}
		if (Boolean.TRUE.equals(node.getTimedOut())) label.append("\ntimed out");
		return label.toString();
	}

	private static List<GenericPlanNode> children(GenericPlanNode node) {
		return node.getPlans() == null ? List.of() : node.getPlans();
	}

	private static String shorten(String value) {
		String v = value.startsWith("\"") ? value : value.replaceAll("^.*[#/=]", "");
		return v.length() > 40 ? v.substring(0, 37) + "..." : v;
	}

	private static String count(double value) {
		if (value >= 1e12) return "\u221e"; // the join optimizer's estimate for "unknown, probably huge"
		if (value >= 1_000_000) return String.format(Locale.ROOT, "%.1fM", value / 1_000_000);
		if (value >= 1_000) return String.format(Locale.ROOT, "%.1fK", value / 1_000);
		return String.format(Locale.ROOT, "%.0f", value);
	}

	private static String millis(double millis) {
		return millis >= 1000 ? String.format(Locale.ROOT, "%.1f s", millis / 1000) : String.format(Locale.ROOT, "%.1f ms", millis);
	}

	private static String escape(String label) {
		return label.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
	}

	private static byte[] readFully(InputStream stream) {
		try (stream; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
			stream.transferTo(bytes);
			return bytes.toByteArray();
		}
		catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}
}
