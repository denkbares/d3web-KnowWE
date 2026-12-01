/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package de.knowwe.core.compile;

import java.util.Collection;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;

import de.knowwe.core.ArticleLifecycleFixture;
import de.knowwe.core.kdom.AbstractType;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.sectionFinder.RegexSectionFinder;

import static org.junit.Assert.*;

/**
 * A compile script that hangs is reported by the watchdog of the compiler manager, in both script compilers: in the
 * sequential one (e.g. of the d3web and the global compilers), where the script runs in the compile thread, and in the
 * parallel one (e.g. of the ontology compiler), where it runs in a pool the compile thread waits for.
 */
public class CompileScriptWatchdogCompilationTest {

	private static final long TIMEOUT_SECONDS = 10;

	private final CountDownLatch released = new CountDownLatch(1);
	private final BlockingQueue<String> reports = new LinkedBlockingQueue<>();

	@Rule public final ArticleLifecycleFixture wiki = new ArticleLifecycleFixture(new HangingLine(released));

	@BeforeClass
	public static void reportAfterShortTime() {
		System.setProperty(CompileScriptWatchdog.LONG_RUNNING_MILLIS_PROPERTY, "300");
	}

	@AfterClass
	public static void clearReportTime() {
		System.clearProperty(CompileScriptWatchdog.LONG_RUNNING_MILLIS_PROPERTY);
	}

	@After
	public void release() {
		released.countDown();
	}

	@Test(timeout = 60000)
	public void reportsAHangingScriptOfTheSequentialScriptCompiler() throws Exception {
		assertReported("hanging sequential", DefaultGlobalCompiler.class);
	}

	@Test(timeout = 60000)
	public void reportsAHangingScriptOfTheParallelScriptCompiler() throws Exception {
		wiki.environment.getArticleManager().getCompilerManager().addCompiler(5, new ParallelTestCompiler());
		assertReported("hanging parallel", ParallelTestCompiler.class);
	}

	private void assertReported(String line, Class<? extends Compiler> compilerClass) throws Exception {
		CompilerManager compilerManager = wiki.environment.getArticleManager().getCompilerManager();
		compilerManager.getScriptWatchdog().setReporter(reports::add);
		wiki.environment.getArticleManager().registerArticle("HangingPage", line + "\n");

		String report = reports.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
		assertNotNull("the hanging script was not reported", report);
		assertTrue(report, report.startsWith("Compile script still running after at least "));
		assertTrue(report, report.contains(HangingLine.class.getSimpleName()));
		assertTrue(report, report.contains("of page 'HangingPage'"));
		assertTrue(report, report.contains(compilerClass.getSimpleName()));
		assertTrue("the report misses the stack of the script:\n" + report, report.contains("awaitRelease"));

		released.countDown();
		assertTrue("the compilation did not end", compilerManager.awaitTermination(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS)));
	}

	/**
	 * A line whose scripts hang until released, the one of the global compiler for "hanging sequential", the one of
	 * the parallel test compiler for "hanging parallel".
	 */
	private static final class HangingLine extends AbstractType {
		HangingLine(CountDownLatch released) {
			super(new RegexSectionFinder("(?m)^hanging .+(?:\\n|$)"));
			addCompileScript(new DefaultGlobalCompiler.DefaultGlobalScript<HangingLine>() {
				@Override
				public void compile(DefaultGlobalCompiler compiler, Section<HangingLine> section) {
					if (section.getText().startsWith("hanging sequential")) awaitRelease(released);
				}
			});
			addCompileScript(new CompileScript<ParallelTestCompiler, HangingLine>() {
				@Override
				public void compile(ParallelTestCompiler compiler, Section<HangingLine> section) {
					if (section.getText().startsWith("hanging parallel")) awaitRelease(released);
				}

				@Override
				public Class<ParallelTestCompiler> getCompilerClass() {
					return ParallelTestCompiler.class;
				}
			});
		}

		private static void awaitRelease(CountDownLatch released) {
			try {
				released.await(TIMEOUT_SECONDS * 3, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/**
	 * Compiles everything with a {@link ParallelScriptCompiler}, like the ontology compiler.
	 */
	private static final class ParallelTestCompiler implements Compiler {
		private CompilerManager compilerManager;

		@Override
		public void init(CompilerManager compilerManager) {
			this.compilerManager = compilerManager;
		}

		@Override
		public CompilerManager getCompilerManager() {
			return compilerManager;
		}

		@Override
		public boolean isCompiling(Section<?> section) {
			return true;
		}

		@Override
		public void compile(Collection<Section<?>> added, Collection<Section<?>> removed) {
			ParallelScriptCompiler<ParallelTestCompiler> scriptCompiler = new ParallelScriptCompiler<>(this, ParallelScriptCompiler.Mode.compile);
			added.forEach(scriptCompiler::addSubtree);
			scriptCompiler.compile();
			scriptCompiler.shutDown();
		}

		@Override
		public void destroy() {
		}
	}
}
