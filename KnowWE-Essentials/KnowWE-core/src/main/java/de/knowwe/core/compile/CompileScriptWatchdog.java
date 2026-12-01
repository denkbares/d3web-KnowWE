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

package de.knowwe.core.compile;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.knowwe.core.kdom.parsing.Section;

/**
 * Reports the compile scripts of a {@link CompilerManager} that hang.
 * <p>
 * The script compilers run the scripts of a priority without a time limit: a script may take long for good reasons,
 * e.g. importing a large ontology or waiting for another compiler, and going on while it still runs would break the
 * order of the priorities. So a script that hangs holds the compilation forever. The watchdog makes this visible: a
 * script that runs longer than {@value #LONG_RUNNING_MILLIS_PROPERTY} (default 3 minutes) is reported with the stack of
 * its thread while it runs, and again after each further such time.
 * <p>
 * There are very many scripts, so running one costs as little as possible: the script compiler only marks the script
 * in the {@link Slot} of its thread when it starts and unmarks it when it ends, without taking the time. A daemon
 * thread of the watchdog looks at the slots every few seconds and measures how long it sees the same script, so the
 * times are accurate to this interval. The daemon only runs once scripts have run.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
final class CompileScriptWatchdog {

	private static final Logger LOGGER = LoggerFactory.getLogger(CompileScriptWatchdog.class);

	/**
	 * System property: milliseconds after which a running compile script is reported, and again after each further
	 * such time
	 */
	static final String LONG_RUNNING_MILLIS_PROPERTY = "knowwe.compile.longRunningScriptMillis";

	private static final long DEFAULT_LONG_RUNNING_MILLIS = TimeUnit.MINUTES.toMillis(3);
	private static final long MAX_CHECK_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(10);

	/**
	 * A script running in a slot, described only if it is reported.
	 */
	@FunctionalInterface
	interface Watched {
		String describe();
	}

	/**
	 * The script a thread is running. Only that thread marks it; the daemon of the watchdog reads it.
	 */
	static final class Slot {
		private final Thread thread;
		private final AtomicReference<Watched> current = new AtomicReference<>();

		// used by the daemon only
		private Watched observed;
		private long observedSince;
		private long nextReport;

		private Slot(Thread thread) {
			this.thread = thread;
		}

		/**
		 * Marks the script the thread of this slot starts to run.
		 */
		void started(Watched script) {
			current.lazySet(script);
		}

		/**
		 * Marks that the thread of this slot has ended its script.
		 */
		void ended() {
			current.lazySet(null);
		}
	}

	private final long checkIntervalMillis;
	private final long longRunningMillis;
	private volatile Consumer<String> reporter;
	private final Map<Thread, Slot> slots = new ConcurrentHashMap<>();
	private final ThreadLocal<Slot> slotOfThread = ThreadLocal.withInitial(this::register);
	private ScheduledExecutorService daemon;
	private boolean shutdown = false;

	CompileScriptWatchdog() {
		this(Long.getLong(LONG_RUNNING_MILLIS_PROPERTY, DEFAULT_LONG_RUNNING_MILLIS), LOGGER::warn);
	}

	CompileScriptWatchdog(long longRunningMillis, Consumer<String> reporter) {
		this(Math.min(MAX_CHECK_INTERVAL_MILLIS, longRunningMillis / 4), longRunningMillis, reporter);
	}

	CompileScriptWatchdog(long checkIntervalMillis, long longRunningMillis, Consumer<String> reporter) {
		this.checkIntervalMillis = Math.max(1, checkIntervalMillis);
		this.longRunningMillis = Math.max(1, longRunningMillis);
		this.reporter = reporter;
	}

	/**
	 * Replaces where the reports go, by default the log.
	 */
	void setReporter(Consumer<String> reporter) {
		this.reporter = reporter;
	}

	/**
	 * The slot of the current thread, to mark the scripts it runs.
	 */
	Slot slot() {
		return slotOfThread.get();
	}

	/**
	 * Stops the daemon. Scripts are no longer reported.
	 */
	synchronized void shutdown() {
		shutdown = true;
		if (daemon != null) daemon.shutdownNow();
		slots.clear();
	}

	private Slot register() {
		Slot slot = new Slot(Thread.currentThread());
		slots.put(slot.thread, slot);
		startDaemon();
		return slot;
	}

	private synchronized void startDaemon() {
		if (daemon != null || shutdown) return;
		daemon = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "KnowWE-Compile-Script-Watchdog");
			thread.setDaemon(true);
			return thread;
		});
		daemon.scheduleWithFixedDelay(this::check, checkIntervalMillis, checkIntervalMillis, TimeUnit.MILLISECONDS);
	}

	private void check() {
		try {
			// a monotonic clock: the wall clock jumps when the time is synchronized
			long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
			for (Iterator<Slot> iterator = slots.values().iterator(); iterator.hasNext(); ) {
				Slot slot = iterator.next();
				Watched current = slot.current.get();
				if (current != slot.observed) {
					slot.observed = current;
					slot.observedSince = now;
					slot.nextReport = longRunningMillis;
				}
				else if (current != null) {
					long running = now - slot.observedSince;
					if (running >= slot.nextReport) {
						slot.nextReport = (running / longRunningMillis + 1) * longRunningMillis;
						report(slot, current, running);
					}
				}
				if (current == null && !slot.thread.isAlive()) iterator.remove();
			}
		}
		catch (Throwable e) {
			// keep the daemon going, a failing check would stop the scheduling
			LOGGER.error("Unable to check the running compile scripts", e);
		}
	}

	private void report(Slot slot, Watched script, long runningMillis) {
		StringBuilder report = new StringBuilder("Compile script still running after at least ")
				.append(formatDuration(runningMillis))
				.append(", the compilation waits for it: ")
				.append(script.describe())
				.append("\nThread ").append(slot.thread.getName())
				.append(" (").append(slot.thread.getState()).append("):");
		for (StackTraceElement element : slot.thread.getStackTrace()) {
			report.append("\n\tat ").append(element);
		}
		reporter.accept(report.toString());
	}

	/**
	 * Describes a script running for the section, for a report.
	 */
	static String describe(Compiler compiler, String step, Section<?> section, Object script) {
		CompilerManager compilerManager = compiler.getCompilerManager();
		Priority priority = compilerManager == null ? null : compilerManager.getCurrentCompilePriority(compiler);
		return script.getClass().getName() + " (" + step + ") on " + section.get().getClass().getSimpleName()
			   + " " + section.getID() + " of page '" + section.getTitle() + "'"
			   + (priority == null ? "" : ", priority " + priority.intValue())
			   + ", compiler " + Compilers.getCompilerName(compiler);
	}

	private static String formatDuration(long millis) {
		if (millis < TimeUnit.MINUTES.toMillis(1)) {
			return String.format(Locale.ROOT, "%.1f s", millis / 1000.0);
		}
		long seconds = TimeUnit.MILLISECONDS.toSeconds(millis);
		return String.format(Locale.ROOT, "%d:%02d min", seconds / 60, seconds % 60);
	}
}
