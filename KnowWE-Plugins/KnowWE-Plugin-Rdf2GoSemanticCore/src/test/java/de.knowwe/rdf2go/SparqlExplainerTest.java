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

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RDFS;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.denkbares.semanticcore.config.RdfConfig;
import de.knowwe.core.Environment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/**
 * Tests the query plans of {@link SparqlExplainer} on an RDF4J store, and how the GraphDB explain graph is added.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class SparqlExplainerTest {

	private static final String NS = "http://example.org/explain#";
	private static Rdf2GoCore core;

	@BeforeClass
	public static void setUp() {
		core = new Rdf2GoCore((Environment) null, "ExplainTest", NS, new RdfConfig());
		IRI type = core.createIRI(NS + "Process");
		for (int i = 0; i < 20; i++) {
			IRI process = core.createIRI(NS + "p" + i);
			core.addStatements(core.createStatement(process, RDF.TYPE, type),
					core.createStatement(process, RDFS.LABEL, core.createLiteral("Process " + i)));
		}
		core.commit();
	}

	@AfterClass
	public static void tearDown() {
		core.closeNow();
	}

	@Test
	public void rdf4jPlanAsTextAndDot() {
		// the prefixes of the core (rdf, rdfs, ...) are added by the explainer
		String query = "PREFIX ex: <" + NS + ">\n"
					   + "SELECT ?p ?label WHERE { ?p a ex:Process . { ?p rdfs:label ?label . BIND(1 AS ?x) } }";
		SparqlExplainer.Plan plan = SparqlExplainer.explain(core, query, 30);
		assertEquals("RDF4J", plan.store());
		assertTrue(plan.text(), plan.text().contains("Projection"));
		assertTrue("the executed plan contains the actual result sizes", plan.text().contains("resultSizeActual=20"));
		assertTrue(plan.text(), plan.text().contains("StatementPattern"));
		// the compact graph: steps only, patterns as triples, the BIND group without outer bindings dashed
		String dot = plan.dot();
		assertTrue(dot, dot.startsWith("digraph"));
		assertTrue(dot, dot.contains("?p  type  Process\\nrows 20"));
		assertTrue(dot, dot.contains("?p  label  ?label"));
		assertTrue(dot, dot.contains("Extension ?x"));
		assertTrue(dot, dot.contains("dashed"));
		assertTrue("variables and constants are no nodes of their own", !dot.contains("Var (name="));
		// the summary: totals, the slowest steps and the hint on the group with BIND evaluated in its own scope
		String summary = plan.summary();
		assertTrue(summary, summary.startsWith("Total: "));
		assertTrue(summary, summary.contains("20 rows"));
		assertTrue(summary, summary.contains("Slowest steps"));
		assertTrue(summary, summary.contains("  1. "));
		assertTrue(summary, summary.contains("marked 'new scope'"));
	}

	@Test
	public void compactPlanRendersAsSvg() throws IOException {
		assumeTrue("Graphviz 'dot' is not installed", dotInstalled());
		String query = "SELECT ?p WHERE { ?p a <" + NS + "Process> . OPTIONAL { ?p <http://www.w3.org/2000/01/rdf-schema#label> ?l } }";
		String svg = new String(SparqlExplainer.renderSvg(SparqlExplainer.explain(core, query, 30).dot()), StandardCharsets.UTF_8);
		assertTrue(svg, svg.contains("<svg") && svg.contains("LeftJoin"));
	}

	@Test
	public void svgFromDot() throws IOException {
		assumeTrue("Graphviz 'dot' is not installed", dotInstalled());
		String svg = new String(SparqlExplainer.renderSvg("digraph { a -> b }"), StandardCharsets.UTF_8);
		assertTrue(svg, svg.contains("<svg"));
		assertThrows(IOException.class, () -> SparqlExplainer.renderSvg("digraph { this is no dot"));
	}

	@Test
	public void graphDBExplainGraphGoesBeforeTheOuterWhere() {
		String explain = "FROM <" + SparqlExplainer.GRAPHDB_EXPLAIN_GRAPH + ">\n";
		assertEquals("PREFIX ex: <http://example.org/somewhere#>\nSELECT ?a " + explain + "WHERE { ?a ?b ?c }",
				SparqlExplainer.addGraphDBExplainGraph("PREFIX ex: <http://example.org/somewhere#>\nSELECT ?a WHERE { ?a ?b ?c }"));
		assertEquals("SELECT * " + explain + "{ ?a ?b ?c }", SparqlExplainer.addGraphDBExplainGraph("SELECT * { ?a ?b ?c }"));
		assertEquals("select (COUNT(?a) AS ?n) " + explain + "where { { SELECT ?a WHERE { ?a ?b ?c } } }",
				SparqlExplainer.addGraphDBExplainGraph("select (COUNT(?a) AS ?n) where { { SELECT ?a WHERE { ?a ?b ?c } } }"));
		assertThrows(IllegalArgumentException.class, () -> SparqlExplainer.addGraphDBExplainGraph("ASK { ?a ?b ?c }"));
	}

	private static boolean dotInstalled() {
		try {
			return new ProcessBuilder("dot", "-V").start().waitFor() == 0;
		}
		catch (IOException e) {
			return false;
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}
}
