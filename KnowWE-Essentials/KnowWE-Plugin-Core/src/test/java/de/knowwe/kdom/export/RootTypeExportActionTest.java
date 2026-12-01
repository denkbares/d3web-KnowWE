/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package de.knowwe.kdom.export;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.Test;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/**
 * The export runs dot as an external process. A dot that does not end (e.g. on a huge or pathological graph) must not
 * keep the request thread forever, and must not stay behind as a process. And the download of the generated graph must
 * not leave its file open when the client goes away.
 */
public class RootTypeExportActionTest {

	@Test
	public void aCommandNotEndingInTimeIsKilled() throws Exception {
		assumeTrue("needs the sleep command", new java.io.File("/bin/sleep").canExecute()
				|| new java.io.File("/usr/bin/sleep").canExecute());
		long start = System.nanoTime();
		try {
			RootTypeExportAction.runCommand(List.of("sleep", "20"), Duration.ofSeconds(1));
			fail("A command exceeding the timeout must fail");
		}
		catch (IOException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("sleep"));
		}
		assertTrue("The command must be given up after the timeout",
				Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(10)) < 0);
		assertTrue("The command must be killed", ProcessHandle.current().children()
				.filter(ProcessHandle::isAlive)
				.noneMatch(child -> child.info().command().map(command -> command.endsWith("sleep")).orElse(false)));
	}

	@Test
	public void aFailingCommandIsReported() {
		assertThrows(IOException.class, () -> RootTypeExportAction.runCommand(List.of("false"), Duration.ofSeconds(10)));
	}

	@Test
	public void theDownloadClosesTheFileWhenTheClientGoesAway() throws Exception {
		assumeTrue("needs the open files of the process in /proc", Files.isDirectory(Paths.get("/proc/self/fd")));
		File svg = Files.createTempFile("RootType", ".svg").toFile();
		svg.deleteOnExit();
		Files.writeString(svg.toPath(), "<svg/>".repeat(1000), StandardCharsets.UTF_8);
		AtomicBoolean closed = new AtomicBoolean();
		OutputStream clientGone = new OutputStream() {
			@Override
			public void write(int b) throws IOException {
				throw new IOException("Broken pipe");
			}

			@Override
			public void close() {
				closed.set(true);
			}
		};

		assertThrows(IOException.class, () -> RootTypeExportAction.copy(svg, clientGone));
		assertFalse("the downloaded file is still open", isOpen(svg.toPath()));
		assertTrue("the response stream was not closed", closed.get());
	}

	private static boolean isOpen(Path file) throws IOException {
		Path real = file.toRealPath();
		try (Stream<Path> descriptors = Files.list(Paths.get("/proc/self/fd"))) {
			return descriptors.anyMatch(descriptor -> {
				try {
					return Files.readSymbolicLink(descriptor).equals(real);
				}
				catch (IOException e) {
					// closed meanwhile, e.g. the descriptor of the listing itself
					return false;
				}
			});
		}
	}
}
