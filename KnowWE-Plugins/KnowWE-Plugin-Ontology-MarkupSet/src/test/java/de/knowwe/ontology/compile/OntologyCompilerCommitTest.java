/*
 * Copyright (C) 2026 denkbares GmbH. All rights reserved.
 */

package de.knowwe.ontology.compile;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import connector.DummyConnector;
import org.eclipse.rdf4j.model.Statement;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import utils.TestUtils;

import com.denkbares.events.Event;
import com.denkbares.events.EventListener;
import com.denkbares.plugin.test.InitPluginManager;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.Environment;
import de.knowwe.core.compile.CompilationLocal;
import de.knowwe.core.compile.CompilePriorityLevelFinishedEvent;
import de.knowwe.core.compile.CompilerManager;
import de.knowwe.core.compile.Compilers;
import de.knowwe.core.compile.ScriptCompilerCompilePhaseStartEvent;
import de.knowwe.core.utils.KnowWEUtils;
import de.knowwe.rdf2go.Rdf2GoCore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Only the compile threads commit the core of a running compilation when asking for the committed core: another
 * thread, e.g. rendering a page meanwhile, must not publish the statements of the compilation halfway through. They
 * are committed by the compilation itself. So what such a thread reads from the core must not be cached for the
 * compilation either, while values that only depend on the wiki pages still are.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 27.11.2026
 */
public class OntologyCompilerCommitTest {

	private static final long TIMEOUT_SECONDS = 20;
	private static final String ONTOLOGY = "CommitTestOntology";
	/** the data is on a page of its own, so changing it compiles the same ontology incrementally */
	private static final String DATA = "CommitTestData";

	private final CountDownLatch held = new CountDownLatch(1);
	private final CountDownLatch released = new CountDownLatch(1);

	private Environment environment;

	@Before
	public void setUp() throws Exception {
		InitPluginManager.init();
		DummyConnector connector = new DummyConnector();
		connector.setKnowWEExtensionPath(TestUtils.createKnowWEExtensionPath());
		environment = Environment.create(connector);
		ArticleManager manager = environment.getArticleManager();
		manager.registerArticle(ONTOLOGY, "%%Ontology\n@uses: commitTest\n%\n");
		manager.registerArticle(DATA, data("First"));
		assertTrue("compilation did not finish", manager.getCompilerManager().awaitTermination(60000));
	}

	@After
	public void tearDown() {
		released.countDown();
		if (environment != null) environment.close();
	}

	@Test(timeout = 120000)
	public void otherThreadsDoNotCommitTheRunningCompilation() throws Exception {
		ArticleManager manager = environment.getArticleManager();
		OntologyCompiler compiler = Compilers.getCompiler(manager.getArticle(ONTOLOGY), OntologyCompiler.class);
		assertNotNull(compiler);
		Rdf2GoCore core = compiler.getRdf2GoCore();
		Statement pending = core.createStatement(core.createLocalIRI("pendingSubject"),
				core.createLocalIRI("pendingPredicate"), core.createLocalIRI("pendingObject"));

		EventListener holdCompilation = new EventListener() {
			@Override
			public Collection<Class<? extends Event>> getEvents() {
				return List.of(ScriptCompilerCompilePhaseStartEvent.class);
			}

			@Override
			public void notify(Event event) {
				if (((ScriptCompilerCompilePhaseStartEvent<?>) event).getCompiler() != compiler) return;
				held.countDown();
				try {
					released.await(TIMEOUT_SECONDS * 3, TimeUnit.SECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		};
		KnowWEUtils.getEventManager(manager).registerListener(holdCompilation);
		try {
			// a change of the ontology starts a compilation, which is held at the start of its compile phase
			manager.registerArticle(DATA, data("Second"));
			assertTrue("compilation did not start", held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

			// a statement of the compilation, added but not committed yet
			//noinspection deprecation
			core.addStatements(List.of(pending));

			// e.g. a page rendered meanwhile asks for the committed core
			assertSame(core, compiler.getRdf2GoCore(true));
			assertEquals("a thread rendering during the compilation committed its statements", 0, count(core));
		}
		finally {
			released.countDown();
			KnowWEUtils.getEventManager(manager).unregister(holdCompilation);
		}

		// the compilation commits them itself
		assertTrue("compilation did not finish", manager.getCompilerManager().awaitTermination(60000));
		assertEquals(1, count(core));
	}

	@Test(timeout = 120000)
	public void otherThreadsDoNotCacheCoreValuesDuringTheCompilation() throws Exception {
		ArticleManager manager = environment.getArticleManager();
		OntologyCompiler compiler = Compilers.getCompiler(manager.getArticle(ONTOLOGY), OntologyCompiler.class);
		assertNotNull(compiler);
		assertTrue(compiler.mayCacheCoreValues());

		AtomicBoolean holding = new AtomicBoolean();
		AtomicReference<String> compileValue = new AtomicReference<>();
		EventListener holdCompilation = new EventListener() {
			@Override
			public Collection<Class<? extends Event>> getEvents() {
				return List.of(CompilePriorityLevelFinishedEvent.class);
			}

			@Override
			public void notify(Event event) {
				// after the first priority of the compile phase, so after the caches are cleared for it
				if (((CompilePriorityLevelFinishedEvent) event).getCompiler() != compiler) return;
				if (!holding.compareAndSet(false, true)) return;
				if (CompilerManager.isCompileThread()) {
					compileValue.set(cachedCoreValue(compiler, "compiled", () -> "compile"));
				}
				held.countDown();
				try {
					released.await(TIMEOUT_SECONDS * 3, TimeUnit.SECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		};
		KnowWEUtils.getEventManager(manager).registerListener(holdCompilation);
		try {
			manager.registerArticle(DATA, data("Second"));
			assertTrue("compilation did not start", held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
			assertEquals("the hold did not run on a compile thread", "compile", compileValue.get());

			// e.g. a page rendered meanwhile, which reads the core before the compilation has committed it
			assertFalse(compiler.mayCacheCoreValues());
			assertEquals("render", cachedCoreValue(compiler, "read", () -> "render"));
			assertEquals("a value read from the core during the compilation was cached",
					"again", cachedCoreValue(compiler, "read", () -> "again"));
			// but it gets what the compile threads have cached
			assertEquals("compile", cachedCoreValue(compiler, "compiled", () -> "render"));
			// and values that only depend on the wiki pages are still cached
			assertEquals("render", CompilationLocal.getCached(compiler, "pages", () -> "render"));
			assertEquals("render", CompilationLocal.getCached(compiler, "pages", () -> "again"));
		}
		finally {
			released.countDown();
			KnowWEUtils.getEventManager(manager).unregister(holdCompilation);
		}

		// after the compilation, the value is read from the complete core and cached
		assertTrue("compilation did not finish", manager.getCompilerManager().awaitTermination(60000));
		assertTrue(compiler.mayCacheCoreValues());
		assertEquals("after", cachedCoreValue(compiler, "read", () -> "after"));
		assertEquals("after", cachedCoreValue(compiler, "read", () -> "again"));
	}

	private static String cachedCoreValue(OntologyCompiler compiler, String key, Supplier<String> supplier) {
		return CompilationLocal.getCachedIf(compiler, key, supplier, compiler::mayCacheCoreValues);
	}

	private static String data(String concept) {
		return "%%Package commitTest\n\n%%Turtle\nlns:" + concept + " rdf:type owl:Class .\n%\n";
	}

	private static long count(Rdf2GoCore core) {
		return core.sparqlSelect("SELECT ?object WHERE { lns:pendingSubject lns:pendingPredicate ?object }")
				.stream().count();
	}
}
