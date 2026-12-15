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

package de.knowwe.core.utils.progress;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import de.knowwe.core.action.ActionContext;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class DownloadFileActionTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	/**
	 * Without the length the response is sent chunked, and neither the browser nor any proxy in between can tell a
	 * complete download from one that lost a part of the file.
	 */
	@Test
	public void announcesFileSizeBeforeSendingTheFile() throws IOException {
		File file = folder.newFile("snapshot.zip");
		byte[] content = "content of the snapshot".getBytes(StandardCharsets.UTF_8);
		Files.write(file.toPath(), content);
		RecordedResponse recorded = new RecordedResponse();
		ActionContext context = new ActionContext("DownloadFileAction", "", Map.of(), null, recorded.response(), null, null);

		DownloadFileAction.writeFileToDownloadStream(context, file, "snapshot.zip", false);

		assertEquals(List.of((long) content.length), recorded.contentLengths);
		assertArrayEquals(content, recorded.body.toByteArray());
	}

	/**
	 * A snapshot is deleted together with its download, where the download is the copy the user keeps. If the
	 * connection breaks, that copy is incomplete, so the snapshot on the server is the only intact one left.
	 */
	@Test
	public void keepsFileToDeleteIfCompleteWhenTransferFails() throws IOException {
		File file = folder.newFile("snapshot.zip");
		Files.write(file.toPath(), new byte[100_000]);
		RecordedResponse recorded = new RecordedResponse();
		recorded.failAfterBytes = 50_000;

		assertThrows(IOException.class, () -> DownloadFileAction.writeFileToDownloadStream(
				context(recorded), file, "snapshot.zip", DownloadFileAction.Delete.IF_COMPLETE));

		assertTrue(file.exists());
	}

	@Test
	public void deletesFileToDeleteIfCompleteAfterCompleteTransfer() throws IOException {
		File file = folder.newFile("snapshot.zip");
		Files.write(file.toPath(), new byte[100_000]);
		RecordedResponse recorded = new RecordedResponse();

		DownloadFileAction.writeFileToDownloadStream(
				context(recorded), file, "snapshot.zip", DownloadFileAction.Delete.IF_COMPLETE);

		assertEquals(100_000, recorded.body.size());
		assertFalse(file.exists());
	}

	/**
	 * Temp files are created for a single download, nobody would ever clean them up if the download fails.
	 */
	@Test
	public void deletesFileToDeleteAlwaysEvenWhenTransferFails() throws IOException {
		File file = folder.newFile("export.tmp");
		Files.write(file.toPath(), new byte[100_000]);
		RecordedResponse recorded = new RecordedResponse();
		recorded.failAfterBytes = 50_000;

		assertThrows(IOException.class, () -> DownloadFileAction.writeFileToDownloadStream(
				context(recorded), file, "export.txt", true));

		assertFalse(file.exists());
	}

	@Test
	public void deleteParameterSelectsWhenToDelete() {
		// requests without the parameter come from downloads of temp files
		assertEquals(DownloadFileAction.Delete.ALWAYS, DownloadFileAction.Delete.of(null));
		assertEquals(DownloadFileAction.Delete.ALWAYS, DownloadFileAction.Delete.of("true"));
		assertEquals(DownloadFileAction.Delete.NEVER, DownloadFileAction.Delete.of("false"));
		assertEquals(DownloadFileAction.Delete.IF_COMPLETE, DownloadFileAction.Delete.of("complete"));
	}

	private static ActionContext context(RecordedResponse recorded) {
		return new ActionContext("DownloadFileAction", "", Map.of(), null, recorded.response(), null, null);
	}

	/**
	 * Records what the action sends, where each announced content length is only recorded if no content was sent
	 * before: a servlet container ignores the length once the response is committed.
	 */
	private static class RecordedResponse {

		private final ByteArrayOutputStream body = new ByteArrayOutputStream();
		private final List<Long> contentLengths = new ArrayList<>();
		private int failAfterBytes = Integer.MAX_VALUE;

		private HttpServletResponse response() {
			ServletOutputStream out = new ServletOutputStream() {
				@Override
				public boolean isReady() {
					return true;
				}

				@Override
				public void setWriteListener(WriteListener writeListener) {
				}

				@Override
				public void write(int b) throws IOException {
					if (body.size() >= failAfterBytes) throw new IOException("connection reset by peer");
					body.write(b);
				}
			};
			return (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
					new Class<?>[] { HttpServletResponse.class }, (proxy, method, args) -> {
						switch (method.getName()) {
							case "getOutputStream":
								return out;
							case "setContentLengthLong":
								if (body.size() == 0) contentLengths.add((Long) args[0]);
								return null;
							default:
								return null;
						}
					});
		}
	}
}
