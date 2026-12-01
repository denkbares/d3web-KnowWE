/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package de.knowwe.core.utils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * A server that sends a byte before each read timeout runs out would keep the reading thread as long as it likes; the
 * time limit for the whole stream ends that.
 */
public class TimeLimitedInputStreamTest {

	@Test(timeout = 60000)
	public void endlessSlowStreamFailsAfterTheTimeLimit() {
		// one byte every 20 ms, forever: no single read waits long, like a socket of a slowly sending server
		InputStream dripping = new InputStream() {
			@Override
			public int read() throws IOException {
				try {
					Thread.sleep(20);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException(e);
				}
				return 'x';
			}

			@Override
			public int read(byte[] buffer, int offset, int length) throws IOException {
				if (length == 0) return 0;
				buffer[offset] = (byte) read();
				return 1;
			}
		};
		long start = System.nanoTime();
		try (InputStream limited = new TimeLimitedInputStream(dripping, 300, "Downloading http://slow.example")) {
			limited.readAllBytes();
			fail("an endless stream was read to its end");
		}
		catch (SocketTimeoutException e) {
			assertEquals("Downloading http://slow.example took longer than 300 ms", e.getMessage());
			assertTrue("the time limit was not kept", (System.nanoTime() - start) / 1_000_000 < 5000);
		}
		catch (IOException e) {
			fail("unexpected " + e);
		}
	}

	@Test
	public void streamReadWithinTheTimeLimitIsComplete() throws IOException {
		byte[] content = "complete content".getBytes(StandardCharsets.UTF_8);
		try (InputStream limited = new TimeLimitedInputStream(new ByteArrayInputStream(content), 10000, "Reading")) {
			assertArrayEquals(content, limited.readAllBytes());
		}
	}
}
