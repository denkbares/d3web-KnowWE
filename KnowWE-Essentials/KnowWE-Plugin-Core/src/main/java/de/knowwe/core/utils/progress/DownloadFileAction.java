package de.knowwe.core.utils.progress;

import de.knowwe.core.utils.KnowWEUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Set;

import com.denkbares.strings.Strings;
import com.denkbares.utils.Files;
import com.denkbares.utils.Streams;
import de.knowwe.core.action.AbstractAction;
import de.knowwe.core.action.Action.Access;
import de.knowwe.core.action.UserActionContext;

/**
 * Class that allows to download files created on the server. This class shall be utilized to download e.g. newly
 * created temp files. For security reasons only file can be downloaded if their direct parent folders has previously
 * added to the set of allowed directories.
 *
 * @author Albrecht Striffler, Volker Belli (denkbares GmbH)
 * @created 08.02.2014
 * @see #allowDirectory(File)
 */
public class DownloadFileAction extends AbstractAction {

	/**
	 * Serves server-side files that were explicitly allowed via {@link #allowDirectory(File)}. Not tied to any
	 * article, so any authenticated user may call it.
	 */
	@Override
	public Access requiredAccess() {
		return Access.AUTH;
	}

	private static final Set<File> allowedDirectories = new HashSet<>();
	public static final String KEY_FILE = "file";
	public static final String KEY_DELETE = "delete";
	public static final String VALUE_DELETE_IF_COMPLETE = "complete";
	public static final String KEY_DOWNLOAD_FILENAME = "name";
	private static File defaultTempDirectory = null;

	/**
	 * Enables read access for the specified directory. After that call potentially all files that are directly located
	 * in that folder can be accessed by this action. It does not (!) automatically grant read access to the sub-folders
	 * of the specified folder.
	 *
	 * @param directory the directory to grant read access for
	 * @created 08.02.2014
	 */
	public static void allowDirectory(File directory) {
		allowedDirectories.add(directory);
	}

	public static void checkAllowed(File file) throws IOException {
		File directory = file.getParentFile();
		if (!allowedDirectories.contains(directory)) {
			throw new IOException("You are not allowed to access that file");
		}
	}

	@Override
	public void execute(UserActionContext context) throws IOException {
		KnowWEUtils.assertUserAuth(context);

		String fileParameter = context.getParameter(KEY_FILE);
		String deleteParameter = context.getParameter(KEY_DELETE);
		String filePath = Strings.decodeURL(fileParameter);
		String nameParameter = context.getParameter(KEY_DOWNLOAD_FILENAME);
		String downloadFilename = Strings.decodeURL(nameParameter);

		File file = new File(filePath);
		checkAllowed(file);
		if (downloadFilename == null) {
			downloadFilename = file.getName();
		}

		writeFileToDownloadStream(context, file, downloadFilename, Delete.of(deleteParameter));
	}

	public static void writeFileToDownloadStream(UserActionContext context, File file, String downloadFilename, boolean deleteAfterStream) throws IOException {
		writeFileToDownloadStream(context, file, downloadFilename, deleteAfterStream ? Delete.ALWAYS : Delete.NEVER);
	}

	public static void writeFileToDownloadStream(UserActionContext context, File file, String downloadFilename, Delete delete) throws IOException {
		boolean complete = false;
		try {
			try (InputStream in = new FileInputStream(file); OutputStream out = context.getOutputStream()) {
				context.setContentType(BINARY);
				context.setContentDisposition("attachment", downloadFilename);
				// with the length, the client and any proxy in between can detect a download that lost a part of the file
				context.getResponse().setContentLengthLong(file.length());
				Streams.stream(in, out);
			}
			// only reached if the response was also closed without an error
			complete = true;
		}
		finally {
			if (delete == Delete.ALWAYS || (delete == Delete.IF_COMPLETE && complete)) {
				//noinspection ResultOfMethodCallIgnored
				file.delete();
				file.deleteOnExit();
			}
		}
	}

	/**
	 * Whether the file is deleted on the server when it is downloaded.
	 */
	public enum Delete {
		/**
		 * The file remains on the server.
		 */
		NEVER,
		/**
		 * The file is deleted even if the download fails. This is meant for temp files that are created for a single
		 * download, and is the default if the request does not tell otherwise.
		 */
		ALWAYS,
		/**
		 * The file is only deleted after it has completely been sent, requested by {@link #VALUE_DELETE_IF_COMPLETE}.
		 * This is meant for files where the download is the copy the user keeps: if the connection breaks, the file
		 * on the server is the only intact one left. Note that the server cannot know whether the client received
		 * and stored everything that has been sent.
		 */
		IF_COMPLETE;

		static Delete of(String parameter) {
			if ("false".equalsIgnoreCase(parameter)) return NEVER;
			if (VALUE_DELETE_IF_COMPLETE.equalsIgnoreCase(parameter)) return IF_COMPLETE;
			return ALWAYS;
		}
	}

	/**
	 * Returns a temp directory that has automatically read access granted for this action. Therefore a call to {@link
	 * #allowDirectory(File)} is not required using this method.
	 *
	 * @return a temp directory with granted access rights
	 * @created 08.02.2014
	 */
	public static File getTempDirectory() throws IOException {
		if (defaultTempDirectory == null) {
			defaultTempDirectory = Files.createTempDir();
			allowDirectory(defaultTempDirectory);
		}
		return defaultTempDirectory;
	}
}
