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

package de.knowwe.core.utils;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;

import org.jetbrains.annotations.NotNull;

/**
 * An input stream that fails once reading it takes longer than a time limit for the whole stream.
 * <p>
 * The read timeout of a URL connection applies to each single read only: a server that sends a few bytes before each
 * read timeout runs out keeps the reading thread as long as it likes. Wrapped into this stream, the whole download
 * gets a time limit. The limit is checked before each read, so a single read may still take until the read timeout
 * of the connection.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public final class TimeLimitedInputStream extends InputStream {

	/**
	 * The time limit for downloading a whole file from a URL, e.g. for the attachments and ontologies imported from a
	 * URL
	 */
	public static final long DOWNLOAD_TIME_LIMIT_MILLIS = TimeUnit.MINUTES.toMillis(10);

	private final InputStream in;
	private final long limitMillis;
	private final long start = System.nanoTime();
	private final String what;

	/**
	 * Creates a stream reading the given one, that fails once reading takes longer than the given time.
	 *
	 * @param in          the stream to read
	 * @param limitMillis the time reading the whole stream may take, from now on
	 * @param what        what is read, e.g. the download from some URL, for the message of the failure
	 */
	public TimeLimitedInputStream(@NotNull InputStream in, long limitMillis, @NotNull String what) {
		this.in = in;
		this.limitMillis = limitMillis;
		this.what = what;
	}

	private void checkTimeLimit() throws SocketTimeoutException {
		if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) > limitMillis) {
			throw new SocketTimeoutException(what + " took longer than " + limitMillis + " ms");
		}
	}

	@Override
	public int read() throws IOException {
		checkTimeLimit();
		return in.read();
	}

	@Override
	public int read(byte[] buffer, int offset, int length) throws IOException {
		checkTimeLimit();
		return in.read(buffer, offset, length);
	}

	@Override
	public long skip(long n) throws IOException {
		checkTimeLimit();
		return in.skip(n);
	}

	@Override
	public int available() throws IOException {
		return in.available();
	}

	@Override
	public void close() throws IOException {
		in.close();
	}
}
