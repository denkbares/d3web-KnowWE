/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package de.knowwe.core.action;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.denkbares.plugin.test.InitPluginManager;
import connector.DummyConnector;
import de.knowwe.core.Environment;

import static org.junit.Assert.*;

public class ReRenderContentPartActionTest {

	private static Environment environment;

	@BeforeClass
	public static void initEnvironment() throws Exception {
		InitPluginManager.init();
		environment = Environment.create(new DummyConnector());
	}

	@AfterClass
	public static void closeEnvironment() {
		if (environment != null) environment.close();
	}

	/**
	 * Orders three same-address requests without sleeps: B cancels A, A finishes its cleanup, then C must still
	 * find and cancel B. The controlled render futures exercise the action's actual registration/wait/cleanup path
	 * independently of wiki rendering. The address can also be reused by an unchanged article recompile.
	 */
	@Test
	public void cancelledRequestDoesNotRemoveItsSuccessorsRegistration() throws Exception {
		String key = "rerender-test-" + UUID.randomUUID();
		var executor = Executors.newFixedThreadPool(3);
		RenderFuture first = new RenderFuture();
		RenderFuture second = new RenderFuture();
		RenderFuture third = new RenderFuture();
		try {
			var firstRequest = executor.submit(() -> ReRenderContentPartAction.awaitRenderAndCancelPrevious(null, key, first));
			assertTrue(first.awaiting.get(5, TimeUnit.SECONDS));
			var secondRequest = executor.submit(() -> ReRenderContentPartAction.awaitRenderAndCancelPrevious(null, key, second));
			assertTrue(second.awaiting.get(5, TimeUnit.SECONDS));
			assertNull(firstRequest.get(5, TimeUnit.SECONDS)); // includes A's finally block
			assertTrue(first.isCancelled());
			var thirdRequest = executor.submit(() -> ReRenderContentPartAction.awaitRenderAndCancelPrevious(null, key, third));
			assertTrue(third.awaiting.get(5, TimeUnit.SECONDS));
			assertTrue("A's cleanup must leave B registered so C can cancel it", second.isCancelled());
			assertNull(secondRequest.get(5, TimeUnit.SECONDS));
			third.complete("rendered");
			assertEquals("rendered", thirdRequest.get(5, TimeUnit.SECONDS));
			assertEquals("next", ReRenderContentPartAction.awaitRenderAndCancelPrevious(
					null, key, CompletableFuture.completedFuture("next")));
			assertEquals("Completed request must remove its own registration", 0, third.cancellations.get());
		}
		finally {
			first.cancel(false);
			second.cancel(false);
			third.cancel(false);
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
		}
	}

	private static final class RenderFuture extends CompletableFuture<String> {
		final CompletableFuture<Boolean> awaiting = new CompletableFuture<>();
		final AtomicInteger cancellations = new AtomicInteger();

		@Override public String get() throws InterruptedException, ExecutionException {
			awaiting.complete(true);
			return super.get();
		}

		@Override public boolean cancel(boolean mayInterruptIfRunning) {
			cancellations.incrementAndGet();
			return super.cancel(mayInterruptIfRunning);
		}
	}

	/**
	 * A render stuck in a wait without time limit (e.g. for a query) must not keep its thread when a newer request for
	 * the same section replaces it: otherwise every retry of the user collects one more stuck thread.
	 */
	@Test
	public void replacedRenderIsInterrupted() throws Exception {
		String key = "rerender-test-" + UUID.randomUUID();
		CountDownLatch rendering = new CountDownLatch(1);
		CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
		AwaitedRender stuck = new AwaitedRender(() -> {
			rendering.countDown();
			try {
				new CountDownLatch(1).await(); // never counted down
			}
			catch (InterruptedException e) {
				interrupted.complete(true);
			}
			return "outdated";
		});
		ExecutorService renderThread = Executors.newSingleThreadExecutor();
		ExecutorService requestThread = Executors.newSingleThreadExecutor();
		try {
			renderThread.execute(stuck);
			assertTrue(rendering.await(5, TimeUnit.SECONDS));
			Future<String> firstRequest = requestThread.submit(
					() -> ReRenderContentPartAction.awaitRenderAndCancelPrevious(null, key, stuck));
			assertTrue(stuck.awaiting.get(5, TimeUnit.SECONDS));

			assertEquals("current", ReRenderContentPartAction.awaitRenderAndCancelPrevious(
					null, key, CompletableFuture.completedFuture("current")));

			assertNull("The replaced request gets no result", firstRequest.get(5, TimeUnit.SECONDS));
			assertTrue("The replaced render must be interrupted", interrupted.get(5, TimeUnit.SECONDS));
		}
		finally {
			renderThread.shutdownNow();
			requestThread.shutdownNow();
			assertTrue(renderThread.awaitTermination(5, TimeUnit.SECONDS));
			assertTrue(requestThread.awaitTermination(5, TimeUnit.SECONDS));
		}
	}

	/**
	 * The renders run in a pool of limited size. If all its threads are busy, e.g. stuck in renders that ignore the
	 * interrupt, a request renders in its own thread, as it did before the pool existed, so the user still gets the
	 * content and the number of render threads does not grow with every retry.
	 */
	@Test
	public void rendersBeyondTheLimitOfThePoolRunInTheRequestThread() throws Exception {
		ThreadPoolExecutor executor = ReRenderContentPartAction.createExecutor(2);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch busy = new CountDownLatch(2);
		try {
			for (int i = 0; i < 2; i++) {
				executor.submit(() -> {
					busy.countDown();
					release.await();
					return null;
				});
			}
			assertTrue(busy.await(5, TimeUnit.SECONDS));

			Future<Thread> render = executor.submit(Thread::currentThread);

			assertSame(Thread.currentThread(), render.get(5, TimeUnit.SECONDS));
			assertEquals(2, executor.getLargestPoolSize());
		}
		finally {
			release.countDown();
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
		}
	}

	/** A render task as the pool runs it, telling when a request waits for it. */
	private static final class AwaitedRender extends FutureTask<String> {
		final CompletableFuture<Boolean> awaiting = new CompletableFuture<>();

		AwaitedRender(Callable<String> render) {
			super(render);
		}

		@Override
		public String get() throws InterruptedException, ExecutionException {
			awaiting.complete(true);
			return super.get();
		}
	}

	/** The tabs of a user must not cancel each other's rerendering of the same section, but repeated requests of a tab do. */
	@Test
	public void requestsOfOtherPageInstancesDoNotReplaceEachOther() {
		String sectionId = UUID.randomUUID().toString();
		String tab = ReRenderContentPartAction.generateKey(createContext("user", "tab"), sectionId);
		assertEquals(tab, ReRenderContentPartAction.generateKey(createContext("user", "tab"), sectionId));
		assertNotEquals(tab, ReRenderContentPartAction.generateKey(createContext("user", "other-tab"), sectionId));
		assertNotEquals(tab, ReRenderContentPartAction.generateKey(createContext("other-user", "tab"), sectionId));
		assertNotEquals(tab, ReRenderContentPartAction.generateKey(createContext("user", "tab"), "other-section"));
		// requests without page instance (e.g. of older clients) still replace each other
		assertEquals(ReRenderContentPartAction.generateKey(createContext("user", null), sectionId),
				ReRenderContentPartAction.generateKey(createContext("user", null), sectionId));
	}

	private static UserActionContext createContext(String userName, String pageInstance) {
		return (UserActionContext) Proxy.newProxyInstance(ReRenderContentPartActionTest.class.getClassLoader(),
				new Class<?>[]{UserActionContext.class}, (proxy, method, args) -> switch (method.getName()) {
					case "getUserName" -> userName;
					case "getParameter" -> ReRenderContentPartAction.PAGE_INSTANCE.equals(args[0]) ? pageInstance : null;
					default -> throw new AssertionError("Unexpected action access: " + method.getName());
				});
	}

	/** The shared browser error handler distinguishes an outdated section (409) from a deleted page (404). */
	@Test
	public void obsoleteSectionIdRequestsReloadThroughConflictResponse() throws Exception {
		AtomicInteger status = new AtomicInteger();
		String obsoleteId = UUID.randomUUID().toString();
		UserActionContext context = (UserActionContext) Proxy.newProxyInstance(getClass().getClassLoader(),
				new Class<?>[]{UserActionContext.class}, (proxy, method, args) -> {
					if (method.getName().equals("getParameter")) return obsoleteId;
					if (method.getName().equals("getArticleManager")) return environment.getArticleManager();
					if (method.getName().equals("getEnvironment")) return environment;
					if (method.getName().equals("sendError")) {
						status.set((Integer) args[0]);
						return null;
					}
					throw new AssertionError("Unexpected action access: " + method.getName());
				});
		new ReRenderContentPartAction().execute(context);
		assertEquals(409, status.get());
	}
}
