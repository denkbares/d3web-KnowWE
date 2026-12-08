package de.knowwe.core.compile;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.collections.CountingSet;
import com.denkbares.collections.PriorityList;
import com.denkbares.collections.PriorityList.Group;
import com.denkbares.strings.NumberAwareComparator;
import com.denkbares.strings.Strings;
import com.denkbares.utils.Stopwatch;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.kdom.RootType;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.report.Messages;
import de.knowwe.core.utils.KnowWEUtils;

/**
 * This class represents the compile manager for a specific {@link ArticleManager}. It is responsible to manage every
 * compile process for all articles and section of the {@link ArticleManager}. Therefore all compile code has been
 * removed out of sections and articles and placed here.
 * <p/>
 * The compile manager holds a set of compilers. The compilers can be plugged into the manager using the defined
 * extension point. Each compiler may implement its own compilation procedure. If the compiler uses the package
 * mechanism to define certain compiling bundles (such as d3web does for knowledge bases or owl for triple stores) the
 * compiler usually have multiple subsequent compilers for each such individual bundle.
 * <p/>
 * To enhance performance, each compiler top level compiles individually, maybe in parallel. Nevertheless, if the
 * compilers have different priorities (defined through the compiler's extension), they are ordered by these priorities.
 * Only compilers with same priority may compile in parallel.
 * <p/>
 */
public class CompilerManager {
	private static final Logger LOGGER = LoggerFactory.getLogger(CompilerManager.class);

	private static final String KNOWWE_COMPILER_THREADS_COUNT = "knowwe.compiler.threads.count";
	private static final String KNOWWE_COMPILER_ACTIVE_PATTERN = "knowwe.compiler.active.pattern";
	// number of threads that are not used for compilers themselves, but for operational handling of compilation process
	private static final int OPERATIONAL_THREAD_COUNT = 1;
	private volatile int compilationCount = 0;
	private volatile int lastThreadDumpThrown = -1;

	private final PriorityList<Double, Compiler> compilers;
	// just a fast cache for the contains() method
	private final Set<Compiler> compilerCache;
	private final ArticleManager articleManager;

	/**
	 * The {@link CompilationLocal} caches of the compilers of this manager.
	 */
	private final CompilationLocal.Cache compilationLocals = new CompilationLocal.Cache();

	private volatile boolean shutdown = false;

	private volatile Iterator<Group<Double, Compiler>> running = null;
	private final ThreadPoolExecutor threadPool;
	private final Object lock = new Object();
	// the blocks not closed yet, see blockCompilation(), guarded by the lock
	private final List<OpenBlock> openBlocks = new ArrayList<>();
	private final Set<String> currentlyCompiledArticles = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final Map<Compiler, Priority> currentlyCompiledPriority = new ConcurrentHashMap<>();
	/**
	 * reports the compile scripts that take long, as the script compilers wait for them without a time limit
	 */
	private final CompileScriptWatchdog scriptWatchdog = new CompileScriptWatchdog();
	private final Set<Compiler> awaitedCompilers = new CountingSet<>();
	private static final AtomicLong compileThreadNumber = new AtomicLong(1);
	private static final Set<Thread> compileThreads = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
	private volatile String pendingCompileMessage = null;
	private volatile String compileMessage = null;
	private volatile Date lastCompilationStart;

	// a compilation delayed this long (partially) by blocks of blockCompilation() is logged
	private static final long BLOCKED_COMPILATION_WARN_MILLIS = 10_000;
	// while a compilation is blocked, the open blocks are reported after BLOCKED_COMPILATION_WARN_MILLIS, then this often
	private static final long BLOCKED_COMPILATION_REPORT_INTERVAL_MILLIS = 60_000;

	/**
	 * A block of {@link #blockCompilation()} not closed yet, by the thread that took it.
	 */
	private static final class OpenBlock {
		private final Thread owner = Thread.currentThread();
		private final long sinceNanos = System.nanoTime();
	}

	public CompilerManager(ArticleManager articleManager) {
		this.articleManager = articleManager;
		this.compilerCache = Collections.newSetFromMap(new ConcurrentHashMap<>());
		this.compilers = new PriorityList<>(5d);
		this.threadPool = createExecutorService(CompilerManager.class.getSimpleName());
	}

	/**
	 * Returns the {@link CompilationLocal} caches of the compilers of this manager.
	 */
	@NotNull
	public CompilationLocal.Cache getCompilationLocals() {
		return compilationLocals;
	}

	/**
	 * Set an optional message giving context for the next compilation. The message is picked up when the next
	 * compilation starts and can then be retrieved via {@link #getCompileMessage()} while that compilation is running.
	 * Can be shown to the user and is helpful for debugging.
	 *
	 * @param compileMessage the message to set
	 */
	public void setCompileMessage(String compileMessage) {
		this.pendingCompileMessage = compileMessage;
	}

	/**
	 * Block of the start of new compilation cycles, see {@link #blockCompilation()}. Closing it releases the block
	 * (repeated closing has no effect), it never throws an exception.
	 */
	public interface CompilationBlock extends AutoCloseable {
		@Override
		void close();
	}

	/**
	 * Blocks the start of new compilation cycles until the returned {@link CompilationBlock} is closed. Use with
	 * try-with-resources to ensure the block is always released.
	 * Method also waits for the current compilation to finish before blocking, an InterruptedException is thrown if the
	 * thread is interrupted while waiting for compilation to finish.
	 */
	public CompilationBlock blockCompilation() {
		return blockCompilation(false);
	}

	/**
	 * Blocks the start of new compilation cycles like {@link #blockCompilation()}, optionally after the pending
	 * compilations (see {@link #isCompilationPending()}): then frequent blocks, e.g. of views needing the completely
	 * compiled state, cannot keep a compilation from starting by overlapping each other, and they do not see articles
	 * registered but not compiled yet. A thread already holding a block does not wait for them, as they wait for its
	 * block, nor for the articles registered by itself.
	 * <p>
	 * Waiting for pending compilations must not be used for a block taken while another thread holding a block waits
	 * for the current thread, e.g. for a computation shared by {@link CompilationLocal}: the pending compilation waits
	 * for the other thread, so that would never end.
	 *
	 * @param afterPendingCompilations whether to wait for the pending compilations as well
	 */
	public CompilationBlock blockCompilation(boolean afterPendingCompilations) {
		if (isCompileThread()) {
			LOGGER.warn("blockCompilation was called from a compile thread; skipping to avoid deadlock.");
			return () -> {
			};
		}

		synchronized (lock) {
			while (isCompiling()
					|| (afterPendingCompilations && !holdsBlock(Thread.currentThread()) && isOpenedByOtherThread())) {
				try {
					LOGGER.debug("Waiting to block compilation until current compilation finishes.");
					// the end of a registration is not notified, so check again after a while
					lock.wait(afterPendingCompilations ? 50 : 0);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					LOGGER.warn("Interrupted while waiting to block compilation. No lock acquired or compilation blocked.");
					return () -> {
					};
				}
			}

			return newBlock();
		}
	}

	/**
	 * Blocks the start of new compilation cycles like {@link #blockCompilation()}, but never waits: returns null if a
	 * compilation is running or about to start (see {@link #isCompilationPending()}). So frequent blocks, e.g. of
	 * renderings, cannot delay a compilation indefinitely by overlapping each other: a waiting compilation starts as
	 * soon as the blocks already given are released.
	 *
	 * @return the block to close, or null if the compilation is not blocked
	 */
	@Nullable
	public CompilationBlock tryBlockCompilation() {
		if (isCompileThread()) {
			LOGGER.warn("tryBlockCompilation was called from a compile thread; skipping to avoid deadlock.");
			return () -> {
			};
		}
		synchronized (lock) {
			if (isCompilationPendingInternal()) return null;
			return newBlock();
		}
	}

	/**
	 * Returns whether a compilation is running or about to start: articles are being registered or committed by
	 * another thread (see {@link ArticleManager#isOpened()}), which includes a compilation waiting in
	 * {@link #compile(List, List)} for the running one or for blocks, as it is called by the commit. E.g. while a full
	 * compilation is about to start, the recreated articles can already be accessed, but they are not compiled yet.
	 */
	public boolean isCompilationPending() {
		synchronized (lock) {
			return isCompilationPendingInternal();
		}
	}

	// must be called synchronized on the lock
	private boolean isCompilationPendingInternal() {
		// the article manager first: it stays opened until the compilation of its changes has been started
		return isOpenedByOtherThread() || isCompiling();
	}

	private boolean isOpenedByOtherThread() {
		return articleManager != null && articleManager.isOpened() && !articleManager.isOpenedByCurrentThread();
	}

	/**
	 * Blocks the start of new compilation cycles like {@link #tryBlockCompilation()}, but releases the block after the
	 * specified time at the latest, even if it is not closed until then. For reading compiled data that may take long,
	 * e.g. for renderings: a compilation waits for such a block at most that long, so the caller has to cope with a
	 * compilation starting meanwhile (e.g. a full compilation destroying the compilers).
	 *
	 * @param maxMillis the time after which the block is released at the latest
	 * @return the block to close, or null if the compilation is not blocked
	 */
	@Nullable
	public CompilationBlock tryBlockCompilation(long maxMillis) {
		CompilationBlock block = tryBlockCompilation();
		if (block == null) return null;
		try {
			CompletableFuture.runAsync(block::close,
					CompletableFuture.delayedExecutor(maxMillis, TimeUnit.MILLISECONDS));
		}
		catch (RuntimeException e) {
			block.close();
			throw e;
		}
		return block;
	}

	// must be called synchronized on the lock
	private CompilationBlock newBlock() {
		OpenBlock openBlock = new OpenBlock();
		openBlocks.add(openBlock);
		LOGGER.debug("Compilation blocked. Active blockers: {}", openBlocks.size());

		AtomicBoolean closedTracker = new AtomicBoolean(false);
		return () -> {
			if (closedTracker.compareAndSet(false, true)) {
				synchronized (lock) {
					// may be closed by another thread, e.g. the timer of tryBlockCompilation(long)
					openBlocks.remove(openBlock);
					if (openBlocks.isEmpty()) {
						LOGGER.debug("Compilation unblocked. No more active blockers.");
					} else {
						LOGGER.debug("Compilation block released. Remaining blockers: {}", openBlocks.size());
					}
					lock.notifyAll();
				}
			}
		};
	}

	/**
	 * Get the compile message of the currently running compilation, or <tt>null</tt> if no compilation is running or
	 * no message was set for it.
	 *
	 * @return the compile message
	 */
	@Nullable
	public String getCompileMessage() {
		return compileMessage;
	}

	/**
	 * Removes all compilers and stops the compile threads of this manager. Called when the owning environment is
	 * closed. Compilations still running are interrupted; the method waits a few seconds for them to end.
	 */
	public void shutdown() {
		if (shutdown) return;
		shutdown = true;
		LOGGER.info("Shutting down KnowWE compilers.");
		new ArrayList<>(compilerCache).forEach(this::removeCompiler);
		compilationLocals.clear();
		scriptWatchdog.shutdown();
		threadPool.shutdownNow();
		try {
			if (!threadPool.awaitTermination(10, TimeUnit.SECONDS)) {
				LOGGER.warn("Compile threads did not terminate within 10 seconds");
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * Returns whether {@link #shutdown()} has been called.
	 */
	public boolean isShutdown() {
		return shutdown;
	}

	/**
	 * Checks whether the current thread is created by a CompilerManager to compile articles.
	 */
	public static boolean isCompileThread() {
		return compileThreads.contains(Thread.currentThread());
	}

	public static ThreadPoolExecutor createExecutorService(String namePrefix) {
		int threadCount = getCompilerThreadCount();
		ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(threadCount, runnable -> {
			Thread thread = new Thread(runnable, namePrefix + "-" + compileThreadNumber.getAndIncrement());
			thread.setDaemon(true);
			compileThreads.add(thread);
			return thread;
		});
		LOGGER.debug("Created multi core thread pool of size " + threadCount + " with prefix " + namePrefix);
		return pool;
	}

	private static int getCompilerThreadCount() {
		final int defaultThreadCount = Runtime.getRuntime().availableProcessors() + OPERATIONAL_THREAD_COUNT;
		final String threadCount = System.getProperty(KNOWWE_COMPILER_THREADS_COUNT, String.valueOf(defaultThreadCount));
		try {
			return Integer.parseInt(threadCount);
		}
		catch (NumberFormatException e) {
			return defaultThreadCount;
		}
	}

	/**
	 * Get the current maximum number of compilers that are allowed to compile in parallel
	 */
	private int getMaxCompilationThreadCount() {
		return threadPool.getMaximumPoolSize() - OPERATIONAL_THREAD_COUNT;
	}

	/**
	 * Set the maximum number of compilers that are allowed to compile in parallel. Can be changed at any time, but must
	 * not be < 1. Only change if you know what you are doing.
	 */
	private void setMaxCompilationThreadCount(int threadCount) {
		if (threadCount < 1) throw new IllegalArgumentException("Thread count has to be >= 1");
		threadCount += OPERATIONAL_THREAD_COUNT;
		threadPool.setMaximumPoolSize(threadCount);
		threadPool.setCorePoolSize(threadCount);
	}

	/**
	 * Returns the script manager for the specified compiler, taken from the environment the compiler belongs to.
	 */
	@SuppressWarnings("unchecked")
	public static <C extends Compiler> ScriptManager<C> getScriptManager(C compiler) {
		return compiler.getEnvironment().getScriptManager((Class<C>) compiler.getClass());
	}

	public ArticleManager getArticleManager() {
		return this.articleManager;
	}

	public Date getLastCompilationStart() {
		return lastCompilationStart;
	}

	// must be called synchronized on the lock
	private boolean holdsBlock(Thread thread) {
		for (OpenBlock openBlock : openBlocks) {
			if (openBlock.owner == thread) return true;
		}
		return false;
	}

	private static long millisSince(long nanos) {
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanos);
	}

	/**
	 * Logs the blocks a compilation waits for, with the current stack of the threads that took them: a thread still
	 * inside the block shows who blocks for long, an idle thread (e.g. waiting in its pool) shows a block that has not
	 * been closed. Must be called synchronized on the lock.
	 */
	private void reportOpenBlocks(long waited) {
		StringBuilder report = new StringBuilder();
		for (OpenBlock openBlock : openBlocks) {
			report.append("\n  block of thread '").append(openBlock.owner.getName()).append("' (")
					.append(openBlock.owner.getState()).append("), taken ")
					.append(millisSince(openBlock.sinceNanos)).append(" ms ago");
			if (!openBlock.owner.isAlive()) report.append(", the thread has ended without closing the block");
		}
		openBlocks.stream().map(openBlock -> openBlock.owner).distinct().forEach(owner -> {
			report.append("\n  current stack of thread '").append(owner.getName()).append("':");
			for (StackTraceElement element : owner.getStackTrace()) {
				report.append("\n    at ").append(element);
			}
		});
		LOGGER.warn("Compilation is waiting for {} ms, blocked by {} (see blockCompilation()):{}",
				waited, Strings.pluralOf(openBlocks.size(), "open block"), report);
	}

	/**
	 * Convenience method which compiles the given sections. Since for now only one compilation operation can happen at
	 * the same time, this method waits until the current operation finishes before it starts the next.
	 *
	 * @created 16.11.2013
	 */
	public void compile(List<Section<?>> added, List<Section<?>> removed) {
		synchronized (lock) {
			boolean interrupted = false;
			boolean blocked = false;
			long waitStart = System.nanoTime();
			long nextReport = BLOCKED_COMPILATION_WARN_MILLIS;
			while (isCompiling() || !openBlocks.isEmpty()) {
				if (!openBlocks.isEmpty()) blocked = true;
				try {
					// wake up for the report of the blocks, e.g. a block that is never closed stops all compilations
					lock.wait(Math.max(1, nextReport - millisSince(waitStart)));
				}
				catch (InterruptedException e) {
					LOGGER.warn("Caught InterruptedException while waiting to compile.", e);
					interrupted = true;
				}
				long waiting = millisSince(waitStart);
				if (!openBlocks.isEmpty() && waiting >= nextReport) {
					reportOpenBlocks(waiting);
					nextReport = waiting + BLOCKED_COMPILATION_REPORT_INTERVAL_MILLIS;
				}
			}
			if (interrupted) Thread.currentThread().interrupt();
			long waited = millisSince(waitStart);
			if (blocked && waited > BLOCKED_COMPILATION_WARN_MILLIS) {
				LOGGER.warn("Compilation was delayed by {} ms, partially because it was blocked (see blockCompilation())", waited);
			}
			lastCompilationStart = new Date();
			compileMessage = pendingCompileMessage;
			pendingCompileMessage = null;
			setCompiling(added);
			setCompiling(removed);
			running = compilers.groupIterator();
			compilers.forEach(compiler -> setCurrentCompilePriority(compiler, Priority.AWAIT_COMPILATION));
			compilationCount++;
			noRunningCompileThreadsFoundSince.reset();
		}
		threadPool.execute(() -> {
			Stopwatch stopwatch = new Stopwatch();
			try {
				KnowWEUtils.getEventManager(articleManager).fireEvent(new CompilationStartEvent(CompilerManager.this));
				doCompile(added, removed);
			}
			catch (Throwable e) {
				LOGGER.error("Unexpected internal error while starting compilation.", e);
			}
			finally {
				try {
					// we fire this before the synchronization, so the method awaitCompilation waits
					// till after this event is handled completely
					KnowWEUtils.getEventManager(articleManager).fireEvent(new CompilationFinishedEvent(CompilerManager.this));
				}
				catch (Throwable e) {
					// the event manager only catches exceptions: whatever a listener throws, the compilation must end here,
					// otherwise it counts as running forever and no other compilation starts
					LOGGER.error("Unexpected internal error while finishing compilation.", e);
				}
				finally {
					synchronized (lock) {
						running = null;
						compileMessage = null;
						currentlyCompiledArticles.clear();
						currentlyCompiledPriority.clear();
						try {
							logCompilation(added, removed, stopwatch);
						}
						catch (RuntimeException e) {
							LOGGER.error("Unable to log the compilation.", e);
						}
						finally {
							lock.notifyAll();
						}
					}
				}
			}
		});
	}

	private static void logCompilation(Collection<Section<?>> added, Collection<Section<?>> removed, Stopwatch stopwatch) {
		Set<String> addedArticles = added.stream()
				.map(Section::getTitle)
				.collect(Collectors.toCollection(HashSet::new));
		// most common case: Some Page/Article gets edited... or recompilations
		boolean allArticles = added.stream().allMatch(s -> s.get() instanceof RootType)
							  && removed.stream().allMatch(s -> s.get() instanceof RootType);
		boolean allRecompilations = added.size() == removed.size()
									&& removed.stream()
											.allMatch(s -> addedArticles.contains(s.getArticle().getTitle()));
		boolean initialCompilation = removed.isEmpty();
		if (allArticles && (allRecompilations || initialCompilation)) {
			String articleTitles = addedArticles.size() > 100 ? "" : ": " + addedArticles.stream()
					.sorted(NumberAwareComparator.CASE_INSENSITIVE)
					.limit(5)
					.collect(Collectors.joining(", ")) + (addedArticles.size() > 5 ? "..." : "");
			stopwatch.log(LOGGER, "Compiled " + Strings.pluralOf(added.size(), "article") + articleTitles);
		}
		else {
			stopwatch.log(LOGGER, "Compiled " + added.size() + " added and " + removed.size()
								  + " removed section" + (removed.size() == 1 ? "" : "s"));
		}
	}

	private void setCompiling(Collection<Section<?>> sections) {
		for (Section<?> section : sections) {
			String title = section.getTitle();
			if (title == null) continue;
			currentlyCompiledArticles.add(title);
		}
	}

	private void doCompile(final Collection<Section<?>> added, final Collection<Section<?>> removed) throws InterruptedException {
		while (true) {
			// get the current compilers
			List<Compiler> simultaneousCompilers;
			synchronized (lock) {
				if (!running.hasNext()) {
					break;
				}
				Group<Double, Compiler> group = running.next();
				simultaneousCompilers = group.getElements();
			}

			// start all simultaneous compilers and
			// observe the active ones until they all have terminated
			final Set<Compiler> activeCompilers = new LinkedHashSet<>(simultaneousCompilers);

			// before actually starting it, mark all of them as started, to enable "await-priority" functionality
			// (we only store the simultaneously running ones and do not support waiting for other compiler priorities!)
			simultaneousCompilers.forEach(compiler -> setCurrentCompilePriority(compiler, Priority.INIT));

			for (final Compiler compiler : simultaneousCompilers) {
				// wait until we are allowed to compile
				threadPool.execute(() -> {

					Stopwatch stopwatch = new Stopwatch();
					try {
						// compile the content
						compiler.compile(added, removed);
					}
					catch (Throwable e) {
						String msg = "Unexpected internal exception while compiling with "
									 + compiler + ": " + e.getMessage();
						LOGGER.error(msg, e);
						for (Section<?> section : added) {
							// it does not matter if we store the messages
							// for the same article multiple times, because
							// for each source there can only be one
							// collection of messages
							Messages.storeMessage(section.getArticle().getRootSection(),
									this.getClass(), Messages.error(msg));
						}
					}
					finally {
						// and notify that the compiler has finished
						synchronized (lock) {
							// 1 - update all required compiler flags
							activeCompilers.remove(compiler);
							LOGGER.debug(compiler.getClass()
												 .getSimpleName() + " finished after " + stopwatch.getDisplay());
							clearCurrentCompilePriority(compiler);
							// 2 - notify the waiting caller of doCompile() in the synchronized block below (1)
							// always notify all, as the clear is usually a noop (if the compiler has cleared before)
							lock.notifyAll();
						}
					}
				});
			}

			// we wait until all have been terminated
			synchronized (lock) {
				while (!activeCompilers.isEmpty()) {
					// 1 - Every time we are awoken by a finished compiler above (2), we check if it was the last
					// one of the current group of compilers. If it was, we do the next group... until we are done
					// completely
					lock.wait();
				}
			}
		}
	}

	/**
	 * The watchdog the script compilers mark their running scripts in, to report the ones that take long.
	 */
	CompileScriptWatchdog getScriptWatchdog() {
		return scriptWatchdog;
	}

	public void setCurrentCompilePriority(@NotNull Compiler compiler, @NotNull Priority priority) {
		synchronized (lock) {
			Priority previous = currentlyCompiledPriority.put(compiler, priority);
			if (previous == null || previous.intValue() != priority.intValue()) {
				lock.notifyAll();
			}
		}
	}

	public void clearCurrentCompilePriority(@NotNull Compiler compiler) {
		synchronized (lock) {
			if (currentlyCompiledPriority.remove(compiler) != null) {
				lock.notifyAll();
			}
		}
	}

	/**
	 * Returns the priority the given Compiler currently operates in or <tt>null</tt>, if the compiler has finished
	 * compiling for the current compilation. Compilers that have not started compilation for the current compilation
	 * cycle will return the Priority AWAIT_COMPILATION.
	 *
	 * @param compiler the compiler for which to check the compilation priority
	 */
	@Nullable
	public Priority getCurrentCompilePriority(@NotNull Compiler compiler) {
		return currentlyCompiledPriority.get(compiler);
	}

	public void awaitCompilePriorityCompleted(@NotNull Compiler compiler, @NotNull Priority priority) throws InterruptedException {
		// do reduce overhead of this call, we do the first check outside of synchronization
		// (because we can as long as we don't need to wait)
		if (!shouldWait(compiler, priority)) return;

		synchronized (lock) {
			awaitedCompilers.add(compiler);
		}
		try {
			while (true) {
				boolean takeThreadDump = false;
				synchronized (lock) {
					if (!shouldWait(compiler, priority)) return;

					// in case we have a small CPU and only a few compile threads -> increase compile threads until we
					// have at least as much compile threads as compilers potentially running at the same time in the
					// current wiki
					int threadCount = getMaxCompilationThreadCount();
					if (awaitedCompilers.size() >= threadCount) {
						int newThreadCount = threadCount + 1;
						setMaxCompilationThreadCount(newThreadCount);
						LOGGER.warn("All compile threads are occupied with waiting compilers, increasing thread count to " + newThreadCount + ".\n"
									+ "Consider using system property " + KNOWWE_COMPILER_THREADS_COUNT + " to set thread count to this number at startup.");
					}

					else if (deadlockDetected()) {
						LOGGER.error(deadlockMessage(compiler, priority));
						// one dump per compilation, to avoid log spam
						takeThreadDump = this.lastThreadDumpThrown != this.compilationCount;
						this.lastThreadDumpThrown = this.compilationCount;
					}

					// otherwise wait for notification...
					// we use a timeout to have a chance of detecting dead locks
					if (!takeThreadDump) lock.wait(5000);
				}
				// without holding the lock: everything else of the compiler manager needs it, and taking the dump may take
				// a while, in just the situation that the dump is meant to explain
				if (takeThreadDump) logThreadDump(compiler, priority);
			}
		}
		finally {
			synchronized (lock) {
				awaitedCompilers.remove(compiler);
			}
		}
	}

	private static String deadlockMessage(@NotNull Compiler compiler, @NotNull Priority priority) {
		return "Potential deadlock detected, while compiler " + Compilers.getCompilerName(compiler)
			   + " was waiting for the compilation to complete priority " + priority;
	}

	private void logThreadDump(@NotNull Compiler compiler, @NotNull Priority priority) {
		LOGGER.error(deadlockMessage(compiler, priority)
					 + "\n####################\n"
					 + "\nThread-Dump-Start (" + getMaxCompilationThreadCount() + " threads):\n"
					 + KnowWEUtils.getThreadDumpViaJcmd()
					 + "Thread-Dump-End!\n####################");
	}

	private boolean deadlockDetected() {
		return allCurrentlyCompilingCompilersAwaited() || noRunningCompileThreads();
	}

	/**
	 * Check if all remaining compiling compilers are awaited. A bit conservative, but also easy/fast to check, so do
	 * it.
	 *
	 * @return true if all compilers are currently awaited by other compilers
	 */
	private boolean allCurrentlyCompilingCompilersAwaited() {
		boolean allAwaiting = awaitedCompilers.containsAll(currentlyCompiledPriority.keySet());
		if (allAwaiting) {
			LOGGER.error("All remaining compiling compilers are awaited by other compilers");
		}
		return allAwaiting;
	}

	private static final long DEADLOCK_TIMEOUT = 3 * 60 * 1000; // 3 minutes
	private final Stopwatch noRunningCompileThreadsFoundSince = new Stopwatch().reset();
	private final Stopwatch timeSinceLastMessage = new Stopwatch().reset();

	/**
	 * Check if there are running compile thread. We don't check the current thread (calling this method), because that
	 * one is of course always in state running.
	 * <br>
	 * Possible issues (we will have to wait and see):
	 * <ul>
	 *     <li>When the compilation gets going, it is possible that all known compile threads are blocked for a short
	 *     time, while more compile threads are still available and get started from the executor service -> we require
	 *     that all threads are blocked for a certain amount of time (DEADLOCK_TIMEOUT)</li>
	 *     <li>Compile threads, that are not known here -> make them known here, similar to {@link ParallelScriptCompiler}</li>
	 *     <li>Some legitimate external factor blocking a compile thread that others compile threads are waiting for,
	 *     like an accessed resource being blocked -> at the moment I would say, that compile threads should
	 *     not be blocked by anything outside the compile mechanism (other compile threads blocking the resource would be
	 *     ok in the context of this method)</li>
	 *     <li>Two waiting threads have a wait-timeout at the same time and check the compile threads at the same time
	 *     -> should still be fine, because only one thread can enter the synchronized block here, the other one will
	 *     correctly show blocked state again</li>
	 * </ul>
	 *
	 * @return true if there are other running compiling threads
	 */
	private boolean noRunningCompileThreads() {
		synchronized (compileThreads) {
			Thread currentThread = Thread.currentThread();
			boolean anyRunning = compileThreads.stream()
					.filter(t -> t != currentThread)
					.anyMatch(t -> t.getState() == Thread.State.RUNNABLE);

			if (anyRunning) {
				noRunningCompileThreadsFoundSince.reset();
			}
			else {
				noRunningCompileThreadsFoundSince.resume();
				timeSinceLastMessage.resume();
				if (timeSinceLastMessage.getTime() > DEADLOCK_TIMEOUT / 5) {
					LOGGER.warn("Non of the known compile threads is currently in state RUNNABLE. This may be an indication for a deadlock.");
					timeSinceLastMessage.reset().resume();
				}
			}

			return noRunningCompileThreadsFoundSince.getTime() > DEADLOCK_TIMEOUT;
		}
	}

	private boolean shouldWait(@NotNull Compiler compiler, @NotNull Priority priority) {
		Priority current = currentlyCompiledPriority.get(compiler);
		// if the compiler is not in the map, it does not compile, so we do not wait
		//noinspection SimplifiableIfStatement
		if (current == null) return false;

		// check if priority is completed
		return current.intValue() <= priority.intValue();
	}

	/**
	 * Returns the unique id or count of the current compilation.
	 *
	 * @created 07.01.2014
	 */
	public int getCompilationId() {
		return this.compilationCount;
	}

	/**
	 * Returns if this compiler manager is currently compiling any changes. You may use {@link #awaitTermination()} or
	 * {@link #awaitTermination(long)} to wait for the compilation to complete.
	 *
	 * @return if a compilation is ongoing
	 * @created 30.10.2013
	 */
	public boolean isCompiling() {
		return running != null;
	}

	/**
	 * Returns if this compiler manager is currently compiling an article with the given title. You may use
	 * {@link #awaitTermination()} or {@link #awaitTermination(long)} to wait for the compilation to complete.
	 *
	 * @return if a compilation is ongoing
	 * @created 04.10.2016
	 */
	public boolean isCompiling(String title) {
		return running != null && currentlyCompiledArticles.contains(title);
	}

	/**
	 * Returns the priority-sorted list of compilers that are currently defined for the web this CompilerManager is
	 * created for.
	 *
	 * @return the currently defined compilers
	 * @created 31.10.2013
	 */
	public List<Compiler> getCompilers() {
		return Collections.unmodifiableList(compilers);
	}

	private boolean isActiveCompiler(Compiler compiler) {
		String activePattern = getActiveCompilersPattern();
		if (activePattern != null) {
			if (compiler instanceof NamedCompiler namedCompiler) {
				return namedCompiler.getName().matches(activePattern);
			}
		}
		return true;
	}

	private String getActiveCompilersPattern() {
		return System.getProperty(KNOWWE_COMPILER_ACTIVE_PATTERN);
	}

	/**
	 * Adds a new compiler with the specific priority.
	 * <p/>
	 * Please note that it is allowed that compilers are added and removed while compiling the wiki. Usually a more
	 * prioritized compiler may add or remove sub-sequential Compilers depending on specific markups, e.g. defining a
	 * knowledge base or triple store for specific package combination to be compiled.
	 *
	 * @param priority the priority of the compiler
	 * @param compiler the instance to be added
	 * @created 31.10.2013
	 */
	public void addCompiler(double priority, Compiler compiler) {
		Objects.requireNonNull(compiler);
		if (!isActiveCompiler(compiler)) {
			LOGGER.info("Ignoring compiler {}, because it does not match the pattern {} given via system property {}",
					Compilers.getCompilerName(compiler), getActiveCompilersPattern(), KNOWWE_COMPILER_ACTIVE_PATTERN);
			return;
		}
		// add the compiler, being thread-save
		synchronized (lock) {
			// debug code: check that we only add items
			// that not already have been added
			for (Compiler otherCompiler : compilers) {
				if (compiler.equals(otherCompiler)) {
					throw new IllegalStateException("Do not add equal compilers instances multiple times.");
				}
			}
			compilers.add(priority, compiler);
			compilerCache.add(compiler);
			compiler.init(this);
		}
	}

	/**
	 * Removes an existing compiler with the specific priority.
	 * <p/>
	 * Please note that it is allowed that compilers are added and removed while compiling the wiki. Usually a more
	 * prioritized compiler may add or remove sub-sequential Compilers depending on specific markups, e.g. defining a
	 * knowledge base or triple store for specific package combination to be compiled.
	 *
	 * @param compiler the instance to be removed
	 * @created 31.10.2013
	 */
	public void removeCompiler(Compiler compiler) {
		// remove the compiler, being thread-save
		synchronized (lock) {
			// debug code: check that we only remove items
			// that already have been added
			if (!compilers.contains(compiler)) {
				if (isActiveCompiler(compiler)) {
					throw new NoSuchElementException("Removing non-existing compiler instance.");
				}
				else {
					return; // was never added, just ignore
				}
			}
			currentlyCompiledPriority.remove(compiler);
			compilerCache.remove(compiler);
			compilers.remove(compiler);
		}
		Messages.clearMessages(compiler);
		KnowWEUtils.getEventManager(compiler).fireEvent(new CompilerRemovedEvent(compiler));
		compiler.destroy();
	}

	public boolean contains(@NotNull Compiler compiler) {
		return compilerCache.contains(compiler);
	}

	/**
	 * Blocks until all compilers have completed after a compile request, or the current thread is interrupted,
	 * whichever happens first. The method returns immediately if the compilers are currently idle (not compiling).
	 *
	 * @throws InterruptedException if interrupted while waiting
	 * @see #compile
	 */
	public void awaitTermination() throws InterruptedException {
		// repeatedly wait 10 seconds until all compiles have been completed
		//noinspection StatementWithEmptyBody
		while (!awaitTermination(10000)) {
		}
	}

	/**
	 * Blocks until all compilers have completed after a compile request, or the timeout occurs, or the current thread
	 * is interrupted, whichever happens first. The method returns immediately if the compilers are currently idle (not
	 * compiling).
	 *
	 * @param timeoutMilliSeconds the maximum time to wait
	 * @return <tt>true</tt> if the compilation has finished and <tt>false</tt>
	 * if the timeout elapsed before termination
	 * @throws InterruptedException if interrupted while waiting
	 * @see #compile
	 */
	public boolean awaitTermination(long timeoutMilliSeconds) throws InterruptedException {
		if (isCompileThread()) {
			LOGGER.error("Unable to wait for compilation to finish in a compile thread, because it would cause a deadlock.");
			return true;
		}
		long endTime = System.currentTimeMillis() + timeoutMilliSeconds;
		synchronized (lock) {
			while (true) {
				// if every compile has terminated within the specified time,
				// return true
				if (running == null) return true;

				// but reduce the timeout by the time the previous compiler has
				// required to complete, and stop if time has been elapsed.
				long remainingTime = endTime - System.currentTimeMillis();
				if (remainingTime <= 0) return false;
				lock.wait(remainingTime);
			}
		}
	}

}
