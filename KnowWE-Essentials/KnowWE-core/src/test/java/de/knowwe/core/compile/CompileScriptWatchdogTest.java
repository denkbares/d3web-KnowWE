/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package de.knowwe.core.compile;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The script compilers run the scripts of a priority without a time limit. A script that hangs holds the compilation
 * forever, so the watchdog reports it while it runs; the scripts themselves only mark their slot.
 */
public class CompileScriptWatchdogTest {

	private static final long TIMEOUT_SECONDS = 10;

	private final BlockingQueue<String> reports = new LinkedBlockingQueue<>();
	private final CountDownLatch released = new CountDownLatch(1);
	private CompileScriptWatchdog watchdog;

	@After
	public void tearDown() {
		released.countDown();
		if (watchdog != null) watchdog.shutdown();
	}

	@Test(timeout = 60000)
	public void reportsAScriptStillRunningWithItsStack() throws Exception {
		watchdog = new CompileScriptWatchdog(200, reports::add);
		Thread script = new Thread(() -> {
			CompileScriptWatchdog.Slot slot = watchdog.slot();
			slot.started(() -> "HangingScript on page 'Hanging'");
			try {
				blockUntilReleased();
			}
			finally {
				slot.ended();
			}
		});
		script.start();

		String report = reports.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
		assertNotNull("the hanging script was not reported", report);
		assertTrue(report, report.startsWith("Compile script still running after at least "));
		assertTrue(report, report.contains("HangingScript on page 'Hanging'"));
		assertTrue("the report misses the stack of the script:\n" + report, report.contains("blockUntilReleased"));

		// it is reported again while it runs
		report = reports.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
		assertNotNull("the script was not reported again", report);
		assertTrue(report, report.contains("HangingScript on page 'Hanging'"));

		released.countDown();
		script.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
	}

	@Test(timeout = 60000)
	public void neitherReportsNorDescribesFastScripts() throws Exception {
		watchdog = new CompileScriptWatchdog(10, 200, reports::add);
		AtomicInteger described = new AtomicInteger();
		CompileScriptWatchdog.Slot slot = watchdog.slot();

		// many fast scripts, as usual, while the watchdog looks at the slot many times
		long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600);
		while (System.nanoTime() < end) {
			slot.started(() -> {
				described.incrementAndGet();
				return "FastScript";
			});
			slot.ended();
		}
		sleep(300);

		assertTrue("a fast script was reported: " + reports, reports.isEmpty());
		assertEquals("a fast script was described", 0, described.get());
	}

	private void blockUntilReleased() {
		try {
			released.await(TIMEOUT_SECONDS * 3, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
