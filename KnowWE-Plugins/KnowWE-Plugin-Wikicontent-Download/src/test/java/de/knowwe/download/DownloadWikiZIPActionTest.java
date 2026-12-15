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

package de.knowwe.download;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The wiki content zip is streamed while it is created, so a failure in the middle cannot be reported through the
 * http status any more. These tests make sure that such a zip is at least recognizable as broken, instead of being a
 * valid archive that silently lacks the remaining files.
 */
public class DownloadWikiZIPActionTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	@Test
	public void completeZipIsReadableAndClosesTarget() throws IOException {
		File page = page("Main.txt", "main content");
		ClosingRecorder target = new ClosingRecorder();

		DownloadWikiZIPAction.writeZip(target, zos -> DownloadWikiZIPAction.addZipEntry(page, "wiki/Main.txt", zos));

		assertEquals(List.of("wiki/Main.txt"), entryNames(target.toByteArray()));
		assertTrue("a finished zip ends its target stream", target.closed);
	}

	@Test
	public void failedZipHasNoCentralDirectory() throws IOException {
		File page = page("Main.txt", "main content");
		ClosingRecorder target = new ClosingRecorder();

		IOException failure = assertThrows(IOException.class, () -> DownloadWikiZIPAction.writeZip(target, zos -> {
			DownloadWikiZIPAction.addZipEntry(page, "wiki/Main.txt", zos);
			throw new IOException("disk read error");
		}));

		assertEquals("disk read error", failure.getMessage());
		assertFalse("an aborted zip must not get a central directory, it would look complete",
				contains(target.toByteArray(), new byte[] { 'P', 'K', 5, 6 }));
	}

	@Test
	public void failedZipLeavesTargetOpen() throws IOException {
		// only the caller knows how to fail the target, e.g. abort the http response or delete the file
		File page = page("Main.txt", "main content");
		ClosingRecorder target = new ClosingRecorder();

		assertThrows(IllegalStateException.class, () -> DownloadWikiZIPAction.writeZip(target, zos -> {
			DownloadWikiZIPAction.addZipEntry(page, "wiki/Main.txt", zos);
			throw new IllegalStateException("unexpected");
		}));

		assertFalse(target.closed);
	}

	@Test
	public void fileDeletedWhileZippingIsSkipped() throws IOException {
		// on a live wiki, files vanish between listing a directory and reading its files
		File page = page("Main.txt", "main content");
		File deleted = new File(folder.getRoot(), "Deleted.txt");
		ClosingRecorder target = new ClosingRecorder();

		DownloadWikiZIPAction.writeZip(target, zos -> {
			DownloadWikiZIPAction.addZipEntry(deleted, "wiki/Deleted.txt", zos);
			DownloadWikiZIPAction.addZipEntry(page, "wiki/Main.txt", zos);
		});

		assertEquals(List.of("wiki/Main.txt"), entryNames(target.toByteArray()));
	}

	@Test
	public void unreadableFileAbortsZip() throws IOException {
		// a directory exists, but cannot be opened as a file: this is a real read failure, not a vanished file
		File unreadable = folder.newFolder("Unreadable.txt");
		ClosingRecorder target = new ClosingRecorder();

		assertThrows(IOException.class, () -> DownloadWikiZIPAction.writeZip(target,
				zos -> DownloadWikiZIPAction.addZipEntry(unreadable, "wiki/Unreadable.txt", zos)));
	}

	@Test
	public void folderDeletedWhileZippingHasNoChildren() throws IOException {
		File deleted = new File(folder.getRoot(), "Deleted-att");

		assertEquals(0, DownloadWikiZIPAction.listChildren(deleted).length);
	}

	@Test
	public void folderThatCannotBeListedAbortsZip() throws IOException {
		// listing a plain file fails the same way as listing a folder without read access
		File notAFolder = page("Main.txt", "main content");

		assertThrows(IOException.class, () -> DownloadWikiZIPAction.listChildren(notAFolder));
	}

	private File page(String name, String content) throws IOException {
		File file = folder.newFile(name);
		Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
		return file;
	}

	private static List<String> entryNames(byte[] zip) throws IOException {
		List<String> names = new ArrayList<>();
		try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
			for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
				names.add(entry.getName());
			}
		}
		return names;
	}

	private static boolean contains(byte[] data, byte[] pattern) {
		for (int i = 0; i <= data.length - pattern.length; i++) {
			int matched = 0;
			while (matched < pattern.length && data[i + matched] == pattern[matched]) matched++;
			if (matched == pattern.length) return true;
		}
		return false;
	}

	private static class ClosingRecorder extends ByteArrayOutputStream {
		private boolean closed = false;

		@Override
		public void close() throws IOException {
			closed = true;
			super.close();
		}
	}
}
