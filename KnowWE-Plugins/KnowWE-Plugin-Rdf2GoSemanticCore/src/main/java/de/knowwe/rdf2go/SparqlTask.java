/*
 * Copyright (C) 2020 denkbares GmbH, Germany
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

import java.util.concurrent.ExecutionException;
import java.util.concurrent.locks.LockSupport;

import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.semanticcore.TupleQueryResult;
import com.denkbares.strings.Strings;

/**
 * Future for SPARQL queries with some addition control to stop it and get info about state.
 */
class SparqlTask extends PriorityTask {
	private static final Logger LOGGER = LoggerFactory.getLogger(SparqlTask.class);

	private long startTime = Long.MIN_VALUE;
	private final SparqlCallable callable;
	private Thread thread = null;
	private int size = 50; // reasonable default value till the result is set
	private long runTime = Long.MIN_VALUE;
	private volatile Runnable onDone = null;

	SparqlTask(SparqlCallable callable, double priority) {
		super(callable, priority);
		this.callable = callable;
	}

	/**
	 * Sets an action that runs once the task is done, in the thread that completes it. Has to be set before the task
	 * is executed.
	 */
	void onDone(Runnable action) {
		this.onDone = action;
	}

	/**
	 * Returns true if the task is done and has a result, false if it is still running, failed or was cancelled.
	 */
	boolean hasResult() {
		if (!isDone() || isCancelled()) return false;
		try {
			// done, so this does not wait
			super.get();
			return true;
		}
		catch (ExecutionException | InterruptedException e) {
			return false;
		}
	}

	@Override
	protected void done() {
		Runnable action = this.onDone;
		if (action != null) action.run();
	}

	long getTimeOutMillis() {
		return this.callable.getTimeOutMillis();
	}

	public synchronized void setSize(int size) {
		this.size = size;
	}

	public synchronized int getSize() {
		return this.size;
	}

	synchronized long getRunDuration() {
		return hasStarted()
				? this.runTime == Long.MIN_VALUE
				? System.currentTimeMillis() - this.startTime
				: this.runTime
				: 0;
	}

	synchronized boolean hasStarted() {
		return this.startTime != Long.MIN_VALUE;
	}

	synchronized boolean isAlive() {
		return !hasStarted() || (this.thread != null && this.thread.isAlive());
	}

	@Override
	public boolean cancel(boolean mayInterruptIfRunning) {
		boolean canceled = super.cancel(mayInterruptIfRunning);
		if (canceled) {
			LOGGER.warn("SPARQL query was canceled after "
					+ Strings.getDurationVerbalization(getRunDuration())
					+ ": " + callable.getReadableQuery());
		}
		return canceled;
	}

	public synchronized void stop() {
		if (this.thread != null) {
			//noinspection deprecation
			this.thread.stop();
			LockSupport.unpark(this.thread);
			this.thread = null;
			LOGGER.warn("SPARQL query was stopped after "
					+ Strings.getDurationVerbalization(getRunDuration())
					+ ": " + callable.getReadableQuery());
		}
	}

	@Override
	public Object get() throws InterruptedException, ExecutionException {
		return super.get();
	}

	@Override
	public void run() {
		synchronized (this) {
			this.thread = Thread.currentThread();
			this.startTime = System.currentTimeMillis();
		}
		try {
			// deactivated, since it causes severe issues with GraphDB right now
//				sparqlReaperPool.execute(new SparqlTaskReaper(this));
			super.run();
		}
		finally {
			synchronized (this) {
				this.thread = null;
			}
			this.runTime = System.currentTimeMillis() - this.startTime;
		}
	}

	@Override
	protected void set(Object o) {
		super.set(o);
		if (this.callable.isCached()) {
			setSize(getResultSize(o));
		}
		if (getRunDuration() > 1000) {
			LOGGER.info("SPARQL query finished after "
					+ Strings.getDurationVerbalization(getRunDuration())
					+ ": " + callable.getReadableQuery());
		}
	}

	private int getResultSize(Object result) {
		if (result instanceof TupleQueryResult) {
			TupleQueryResult cacheResult = (TupleQueryResult) result;
			try {
				return cacheResult.getBindingNames().size() * cacheResult.getBindingSets().size();
			}
			catch (QueryEvaluationException ignore) {
			}
		}
		return 1;
	}
}
