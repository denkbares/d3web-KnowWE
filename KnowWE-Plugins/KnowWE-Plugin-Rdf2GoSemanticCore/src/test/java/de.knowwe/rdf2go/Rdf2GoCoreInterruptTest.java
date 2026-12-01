/*
 * Copyright (C) 2026 denkbares GmbH. All rights reserved.
 */

package de.knowwe.rdf2go;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that a thread waiting for a task of the core does not take the task as done when it is interrupted, e.g. a
 * render thread replaced by a newer request of the same user: the task goes on in the pool of the core, and a commit
 * that returned early would release the queries waiting for it before its statements are in the repository.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 27.11.2026
 */
public class Rdf2GoCoreInterruptTest {

	private static final long TIMEOUT_SECONDS = 10;

	private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new PriorityBlockingQueue<>());

	@After
	public void tearDown() {
		pool.shutdownNow();
	}

	@Test(timeout = 60000)
	public void interruptedCallerWaitsForItsTaskAndKeepsTheInterrupt() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch released = new CountDownLatch(1);
		AtomicBoolean taskDone = new AtomicBoolean();
		AtomicBoolean taskDoneOnReturn = new AtomicBoolean();
		AtomicBoolean interruptedOnReturn = new AtomicBoolean();
		Thread caller = new Thread(() -> {
			Rdf2GoCore.runInThread(() -> {
				started.countDown();
				try {
					released.await(TIMEOUT_SECONDS * 3, TimeUnit.SECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				taskDone.set(true);
			}, pool);
			taskDoneOnReturn.set(taskDone.get());
			interruptedOnReturn.set(Thread.currentThread().isInterrupted());
		}, "caller");
		caller.setDaemon(true);
		caller.start();
		assertTrue("the task did not start", started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

		caller.interrupt();
		caller.join(500);
		assertTrue("the interrupted caller returned while its task was still running", caller.isAlive());

		released.countDown();
		caller.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
		assertFalse("the caller did not return after its task ended", caller.isAlive());
		assertTrue(taskDoneOnReturn.get());
		assertTrue("the interrupt must be kept for the caller", interruptedOnReturn.get());
	}
}
