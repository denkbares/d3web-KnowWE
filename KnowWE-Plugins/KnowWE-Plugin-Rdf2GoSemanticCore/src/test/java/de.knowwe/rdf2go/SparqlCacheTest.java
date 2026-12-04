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
import java.lang.reflect.Field;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.denkbares.plugin.test.InitPluginManager;
import com.denkbares.semanticcore.TupleQueryResult;
import com.denkbares.semanticcore.config.RepositoryConfigs;
import com.denkbares.semanticcore.CachedTupleQueryResult;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The result of a query from before the last change of the core stays available as outdated result until the query
 * has a new result, then only the new result is kept.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 04.12.2026
 */
public class SparqlCacheTest {

	private static final String NS = "http://example.org/cache#";
	private static final String QUERY = "SELECT ?s WHERE { ?s <" + NS + "p> ?o }";

	private Rdf2GoCore core;

	@BeforeClass
	public static void init() throws IOException {
		InitPluginManager.init();
	}

	@Before
	public void setUp() {
		core = new Rdf2GoCore("http://localhost:8080/KnowWE/Wiki.jsp?page=", RepositoryConfigs.find("RDFS_RDF4J_OPTIMIZED"));
	}

	@After
	public void tearDown() {
		core.close();
	}

	@Test(timeout = 60000)
	public void outdatedResultIsDroppedWhenTheNewResultIsThere() throws Exception {
		add("a");
		assertEquals(1, rows(core.sparqlSelect(QUERY, Rdf2GoCore.Options.DEFAULT)));
		assertEquals(SparqlCache.State.available, core.getCacheState(QUERY));

		// the change makes the cached result outdated, it is still there for the last cached result
		add("b");
		assertEquals(SparqlCache.State.outdated, core.getCacheState(QUERY));
		assertNotNull(outdated());
		TupleQueryResult last = core.sparqlSelect(QUERY, new Rdf2GoCore.Options().lastCachedResult());
		assertEquals(1, rows(last));
		assertTrue(((CachedTupleQueryResult) last).isOutdated());

		// with the new result, the outdated one is no longer needed
		assertEquals(2, rows(core.sparqlSelect(QUERY, Rdf2GoCore.Options.DEFAULT)));
		assertEquals(SparqlCache.State.available, core.getCacheState(QUERY));
		// the task removes it after waking up the waiting threads, so give it a moment
		for (int i = 0; i < 100 && outdated() != null; i++) Thread.sleep(50);
		assertNull(outdated());
	}

	private void add(String subject) {
		core.addStatements(core.createStatement(core.createIRI(NS + subject), core.createIRI(NS + "p"), core.createIRI(NS + "o")));
		core.commit();
	}

	private static int rows(TupleQueryResult result) {
		return result.getBindingSets().size();
	}

	private SparqlTask outdated() throws ReflectiveOperationException {
		Field field = Rdf2GoCore.class.getDeclaredField("sparqlCache");
		field.setAccessible(true);
		SparqlCache cache = (SparqlCache) field.get(core);
		return cache.getOutdated(core.prependPrefixesToQuery(core.getNamespaces(), QUERY));
	}
}
