/*
 * Copyright (C) 2021 denkbares GmbH. All rights reserved.
 */

package de.knowwe.kdom.attachment;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletResponse;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.strings.Strings;
import com.denkbares.utils.Stopwatch;
import com.denkbares.utils.Streams;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.DefaultArticleManager;
import de.knowwe.core.Environment;
import de.knowwe.core.ServiceKey;
import de.knowwe.core.compile.DefaultGlobalCompiler;
import de.knowwe.core.compile.packaging.PackageManager;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.basicType.TimeStampType;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.report.CompilerMessage;
import de.knowwe.core.report.Messages;
import de.knowwe.core.wikiConnector.WikiAttachment;
import de.knowwe.kdom.defaultMarkup.AnnotationContentType;
import de.knowwe.kdom.defaultMarkup.AnnotationNameType;
import de.knowwe.kdom.defaultMarkup.AnnotationType;
import de.knowwe.kdom.defaultMarkup.DefaultMarkup;
import de.knowwe.kdom.defaultMarkup.DefaultMarkupType;
import de.knowwe.util.CredentialProvider;
import de.knowwe.util.CredentialProviders;
import de.knowwe.core.EnvironmentService;
import de.knowwe.core.utils.TimeLimitedInputStream;

import static de.knowwe.core.kdom.parsing.Sections.$;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Abstract class for types/markups updating an attachment base upon a url resource
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 06.12.21
 */
public abstract class AttachmentUpdateMarkup extends DefaultMarkupType {
	private static final Logger LOGGER = LoggerFactory.getLogger(AttachmentUpdateMarkup.class);

	public static final String INTERVAL_ANNOTATION = "interval";
	public static final String REPLACEMENT = "replacement";
	public static final String REGEX_REPLACEMENT = "regexReplacement";
	private static final String LOCK_KEY = "lockKey";
	protected static final String PATH_SEPARATOR = "/";
	/**
	 * The update state of the attachments of one environment: last runs, running downloads, queued attachments and the
	 * timer for the scheduled updates. Closed together with the environment, which stops the timer.
	 */
	public static final class AttachmentUpdates implements EnvironmentService {

		public static final ServiceKey<AttachmentUpdates> SERVICE = ServiceKey.of(AttachmentUpdates.class, environment -> new AttachmentUpdates());

		private final Map<String, Long> lastRuns = new ConcurrentHashMap<>();
		private final Map<String, Instant> downloading = new ConcurrentHashMap<>();
		private final Set<QueuedAttachment> queued = Collections.newSetFromMap(new ConcurrentHashMap<>());
		private volatile Instant lastWaitingLog = Instant.MIN;
		private ScheduledExecutorService timer;

		synchronized ScheduledExecutorService timer() {
			if (timer == null) {
				timer = Executors.newScheduledThreadPool(10, new ThreadFactory() {
					private final AtomicLong number = new AtomicLong(1);

					@Override
					public Thread newThread(@NotNull Runnable runnable) {
						Thread thread = new Thread(runnable, "AttachmentUpdateTask" + "-" + number.getAndIncrement());
						thread.setDaemon(true);
						return thread;
					}
				});
			}
			return timer;
		}

		@Override
		public synchronized void close() {
			if (timer != null) {
				LOGGER.info("Shutting down attachment update timer.");
				timer.shutdownNow();
				timer = null;
			}
			queued.clear();
			downloading.clear();
			lastRuns.clear();
		}
	}

	private static AttachmentUpdates updates(Section<?> section) {
		return section.getEnvironment().getService(AttachmentUpdates.SERVICE);
	}
	private static final long MIN_INTERVAL = TimeUnit.SECONDS.toMillis(1); // we want to wait at least a second before we check again
	/*
	 * Without timeouts, HttpURLConnection waits forever for a server that accepted the connection but never
	 * answers. Some callers (e.g. the InterWikiImport poll during a recompile) hold the ArticleManager lock
	 * while connecting, so a hanging source would block all page saves of the wiki indefinitely.
	 * The read timeout applies between two received packets, not to the whole download.
	 */
	private static final int CONNECT_TIMEOUT_MILLIS = (int) TimeUnit.SECONDS.toMillis(30);
	private static final int READ_TIMEOUT_MILLIS = (int) TimeUnit.SECONDS.toMillis(60);
	public static final String KNOWWE_ATTACHMENTS_AUTO_UPDATE_ACTIVE_KEY = "knowwe.attachments.update.auto";

	private record QueuedAttachment(String path, boolean versioning, Instant waitingSince,
									ByteArrayInputStream attachment) {
	}

	private record DownloadingAttachment(String path, Instant started) {
	}

	public enum State {
		OUTDATED, UP_TO_DATE, IMPORT_SECTION_CHANGED, UNKNOWN
	}

	public AttachmentUpdateMarkup(DefaultMarkup markup) {
		super(markup);
		addCompileScript(new UpdateTaskRegistrationScript());
		addCompileScript(new InactiveWarningScript());
	}

	@Nullable
	public abstract WikiAttachment getWikiAttachment(Section<? extends AttachmentUpdateMarkup> section) throws IOException;

	@Nullable
	public abstract String getWikiAttachmentPath(Section<? extends AttachmentUpdateMarkup> section);

	protected void logLastRun(Section<? extends AttachmentUpdateMarkup> section) {
		String wikiAttachmentPath = section.get().getWikiAttachmentPath(section);
		if (wikiAttachmentPath != null) {
			// we never clean up here, but since it is hard to generate new keys, memory footprint should be negligible
			updates(section).lastRuns.put(wikiAttachmentPath, System.currentTimeMillis());
		}
	}

	protected long timeSinceLastRun(Section<? extends AttachmentUpdateMarkup> section) {
		if (section == null) return Long.MAX_VALUE;
		String wikiAttachmentPath = section.get().getWikiAttachmentPath(section);
		if (wikiAttachmentPath == null) return Long.MAX_VALUE;
		Long lastRun = updates(section).lastRuns.get(wikiAttachmentPath);
		return lastRun == null ? Long.MAX_VALUE : System.currentTimeMillis() - lastRun;
	}

	protected long timeSinceLastChange(Section<? extends AttachmentUpdateMarkup> section) {
		if (section == null) return Long.MAX_VALUE;
		try {
			WikiAttachment attachment = section.get().getWikiAttachment(section);
			if (attachment != null) {
				return System.currentTimeMillis() - attachment.getDate().getTime();
			}
		}
		catch (IOException e) {
			LOGGER.warn("Unable to get last change of attachment...", e);
		}
		return Long.MAX_VALUE;
	}

	protected static String getDisplay(long since) {
		String timeDisplay;
		if (since < 5000) {
			timeDisplay = "moments";
		}
		else if (since <= 60000) {
			// no milliseconds required
			timeDisplay = Stopwatch.getDisplay(since, TimeUnit.MINUTES);
		}
		else {

			timeDisplay = Stopwatch.getDisplay(since);
		}
		return timeDisplay;
	}

	@NotNull
	protected ReentrantLock getLock(Section<? extends AttachmentUpdateMarkup> section) {
		//noinspection SynchronizationOnLocalVariableOrMethodParameter
		synchronized (section) {
			ReentrantLock lock = section.getObject(LOCK_KEY);
			if (lock == null) {
				lock = new ReentrantLock();
				section.storeObject("lockKey", lock);
			}
			return lock;
		}
	}

	public static boolean isAutoUpdatingActive(Environment environment) {
		String wikiProperty = environment.getWikiConnector()
				.getWikiProperty(KNOWWE_ATTACHMENTS_AUTO_UPDATE_ACTIVE_KEY);
		if (wikiProperty == null) wikiProperty = "true";
		return Boolean.parseBoolean(System.getProperty(KNOWWE_ATTACHMENTS_AUTO_UPDATE_ACTIVE_KEY, wikiProperty));
	}

	public void performUpdate(Section<? extends AttachmentUpdateMarkup> section) {
		performUpdate(section, false, false);
	}

	/**
	 * Updates the given sections of this markup type, e.g. all of them on one article. Subclasses may override it to
	 * update the sections together, e.g. to change the article only once. By default, each section is updated on its
	 * own, see {@link #performUpdate(Section, boolean, boolean)}.
	 */
	public void performUpdates(Collection<? extends Section<? extends AttachmentUpdateMarkup>> sections, boolean force, boolean allowWaitForOtherDownloads) {
		for (Section<? extends AttachmentUpdateMarkup> section : sections) {
			performUpdate(section, force, allowWaitForOtherDownloads);
		}
	}

	public void performUpdate(Section<? extends AttachmentUpdateMarkup> section, boolean force, boolean allowWaitForOtherDownloads) {
		AttachmentUpdates state = updates(section);
		if (section.getArticleManager() == null) return;

		section.get().logLastRun(section);
		Messages.clearMessages(section, getClass());

		boolean versioning = section.get().isVersioning(section);
		String path = section.get().getWikiAttachmentPath(section);
		URL url = getUrl(section);
		if (url == null || path == null) {
			return; // nothing to do, error will already be rendered from URLType
		}
		if (path.split("/").length > 2) {
			Messages.storeMessage(section, getClass(), Messages.error("Unable to update entries in zipped attachments!"));
			return;
		}

		ReentrantLock lock = getLock(section);
		if (!lock.tryLock()) {
			LOGGER.info("Skipped requested updated for attachment '" + Strings.trim(path)
						+ "' with resource from URL " + url + ", update already running");
			return;
		}
		try {
			Stopwatch stopwatch = new Stopwatch();
			state.downloading.put(path, Instant.now());
			try {
				WikiAttachment attachment = section.get().getWikiAttachment(section);
				State attachmentState = needsUpdate(section.getEnvironment(), attachment, url);
				if (!force && attachmentState == AttachmentMarkup.State.UP_TO_DATE) {
					LOGGER.debug("Resource at URL " + url + " has not changed, attachment '" + path + "' not updated (based on header info).");
					return;
				}

				URLConnection connection;
				if ("file".equals(url.getProtocol())) {
					connection = url.openConnection();
				}
				else {
					connection = openHttpConnection(url);

					int responseCode = ((HttpURLConnection) connection).getResponseCode();
					if (responseCode != HttpServletResponse.SC_OK) {
						Messages.storeMessage(section, getClass(), Messages.warning("Invalid response code, skipping update: " + responseCode));
						LOGGER.warn("Invalid response code " + responseCode + ", skipping update: " + url);
						return;
					}
				}

				// the read timeout applies to each read only, the whole download gets a time limit too
				InputStream connectionStream = new TimeLimitedInputStream(getConnectionStream(section, connection),
						TimeLimitedInputStream.DOWNLOAD_TIME_LIMIT_MILLIS, "Downloading " + url);

				connectionStream = applyReplacements(section, connectionStream);

				if (force || attachmentState == AttachmentMarkup.State.UNKNOWN || attachmentState == AttachmentMarkup.State.OUTDATED || attachmentState == AttachmentMarkup.State.IMPORT_SECTION_CHANGED) {
					// if state is unknown, compare contents, so we don't produce unnecessary attachment versions and compiles
					// to be sure that there is actually change, also compare content if we see outdated based on header info...
					if (attachment != null) {
						byte[] connectionBytes = Streams.getBytesAndClose(connectionStream);
						byte[] attachmentBytes = Streams.getBytesAndClose(attachment.getInputStream());
						// for IMPORT_SECTION_CHANGED we always store a new version of attachment to make sure it gets a new time stamp, so we skip this loop next time
						if (attachmentState != AttachmentMarkup.State.IMPORT_SECTION_CHANGED && Arrays.equals(connectionBytes, attachmentBytes)) {
							LOGGER.debug("Resource at URL " + url + " has not changed, attachment '" + path + "' not updated (based on content comparison).");
							return;
						}
						connectionStream = new ByteArrayInputStream(connectionBytes);
					}
				}
				// make sure all downloading happens in this block
				state.queued.add(new QueuedAttachment(path, versioning, Instant.now(), new ByteArrayInputStream(Streams.getBytesAndClose(connectionStream))));
				stopwatch.log(LOGGER, "Queued attachment '" + path + "' with resource from URL " + url);
			}
			catch (UnknownHostException e) {
				LOGGER.warn("Unable to reach " + url + " while trying to update attachment " + path);
			}
			catch (Throwable e) { // NOSONAR
				String message = e.getClass().getSimpleName() + " while trying to update attachment " + path;
				Messages.storeMessage(section, getClass(), Messages.error(message + ": " + e.getMessage()));
				LOGGER.error(message, e);
			}
			finally {
				state.downloading.remove(path);
				// if there are other downloads currently ongoing, we have to compile once they finished anyway,
				// so we just wait for them to trigger the compilation of the queue
				if (!allowWaitForOtherDownloads || state.downloading.isEmpty() || longWaitingAttachmentInQueue(state)) {
					compileQueuedAttachments(section.getEnvironment(), state);
				}
				else if (!state.queued.isEmpty() && state.lastWaitingLog.isBefore(Instant.now().minus(30, ChronoUnit.SECONDS))) {
					LOGGER.info("Waiting with attachment compilation, until other currently running downloads area finished...");
					state.lastWaitingLog = Instant.now();
				}
			}
		}
		finally {
			lock.unlock();
		}
	}

	private static boolean longWaitingAttachmentInQueue(AttachmentUpdates state) {
		if (state.queued.isEmpty()) return false;
		List<QueuedAttachment> copy = new ArrayList<>(state.queued);
		copy.sort(Comparator.comparing(QueuedAttachment::waitingSince));
		QueuedAttachment longestWaiting = copy.get(0);
		// as soon as an attachment is waiting for more than 2 minutes, start logging
		if (longestWaiting.waitingSince().isBefore(Instant.now().minus(10, ChronoUnit.MINUTES))) {
			LOGGER.info("Attachment {} is waiting since {}...",
					longestWaiting.path, Stopwatch.getDisplay(Duration.between(longestWaiting.waitingSince(), Instant.now())
							.toMillis()));

			// also log long-running downloads if there are any
			for (Map.Entry<String, Instant> entry : state.downloading.entrySet()) {
				if (entry.getValue().isBefore(Instant.now().minus(1, ChronoUnit.MINUTES))) {
					LOGGER.info("Attachment {} is downloading since {}...",
							entry.getKey(), Stopwatch.getDisplay(Duration.between(entry.getValue(), Instant.now()).toMillis()));
					return true;
				}
			}
		}
		return longestWaiting.waitingSince().isBefore(Instant.now().minus(20, ChronoUnit.MINUTES));
	}

	private void compileQueuedAttachments(Environment environment, AttachmentUpdates state) {

		// don't lock if the queue is empty
		if (state.queued.isEmpty()) return;

		ArticleManager articleManager = environment.getArticleManager();
		// first acquire lock
		articleManager.open();
		Set<QueuedAttachment> attachmentsToCompile;
		try {
			// then copy, so we get attachments queued while waiting for the lock
			attachmentsToCompile = new HashSet<>(state.queued);
			if (attachmentsToCompile.isEmpty()) {
				return; // maybe another thread cleared the queue
			}
			state.queued.removeAll(attachmentsToCompile);
			for (QueuedAttachment update : attachmentsToCompile) {
				String parentName = update.path.substring(0, update.path.indexOf(PATH_SEPARATOR));
				String fileName = update.path.substring(update.path.indexOf("/") + 1);
				try {
					environment.getWikiConnector()
							.storeAttachment(parentName, fileName, "SYSTEM", update.attachment, update.versioning);
				}
				catch (IOException e) {
					LOGGER.error("Exception while storing attachment {}/{}", parentName, fileName, e);
				}
			}
		}
		finally {
			articleManager.commit();
		}
		LOGGER.info("Committed {} queued {} for compilation: {}", attachmentsToCompile.size(),
				Strings.pluralOf(attachmentsToCompile.size(), "attachment", false), attachmentsToCompile.stream()
						.map(QueuedAttachment::path)
						.collect(Collectors.joining(", ")));
	}

	@Nullable
	public abstract URL getUrl(Section<? extends AttachmentUpdateMarkup> section);

	protected InputStream applyReplacements(Section<? extends AttachmentUpdateMarkup> section, InputStream connectionStream) {
		if (DefaultMarkupType.getAnnotation(section, REPLACEMENT) != null
			|| DefaultMarkupType.getAnnotation(section, REGEX_REPLACEMENT) != null
			|| DefaultMarkupType.getAnnotation(section, PackageManager.PACKAGE_ATTRIBUTE_NAME) != null) {

			String connectionString = Strings.readStream(connectionStream);

			connectionString = applyReplacements(section, connectionString);
			connectionString = applyPackages(section, connectionString);

			connectionStream = new ByteArrayInputStream(connectionString.getBytes(StandardCharsets.UTF_8));
		}
		return connectionStream;
	}

	private static String applyPackages(Section<? extends AttachmentUpdateMarkup> section, String connectionString) {
		@NotNull String[] packageAnnotations = DefaultMarkupType.getAnnotations(section, PackageManager.PACKAGE_ATTRIBUTE_NAME);
		if (packageAnnotations.length > 0) {
			StringBuilder packageAnnotationText = new StringBuilder();
			for (@NotNull String packageAnnotation : packageAnnotations) {
				packageAnnotationText.append("@" + PackageManager.PACKAGE_ATTRIBUTE_NAME + ": ")
						.append(packageAnnotation)
						.append("\n");
			}
			Article tempArticle = Article.createTemporaryArticle(section.getEnvironment(), connectionString, section.getTitle() + "_Import");
			Map<String, String> replacementMap = new HashMap<>();
			for (Section<DefaultMarkupType> markupSection : $(tempArticle).successor(DefaultMarkupType.class)) {

				// clear existing package annotations
				for (Section<AnnotationType> annotationSection : $(markupSection).successor(AnnotationType.class)) {
					if ($(annotationSection).successor(AnnotationNameType.class).anyMatch(
							s -> s.get().getName(s).equals(PackageManager.PACKAGE_ATTRIBUTE_NAME))) {
						replacementMap.put(annotationSection.getID(), "");
					}
				}

				// append new package annotations
				Section<?> closingTag = $(markupSection).children().getLast();
				if (closingTag != null && Strings.trim(closingTag.getText()).equals("%")) {
					replacementMap.put(closingTag.getID(), "\n" + packageAnnotationText + Strings.trimLeft(closingTag.getText()));
				}
			}

			connectionString = Sections.collectTextAndReplace(tempArticle, replacementMap);
		}
		return connectionString;
	}

	private static String applyReplacements(Section<? extends AttachmentUpdateMarkup> section, String connectionString) {
		for (Section<AnnotationContentType> annotationContent : $(section).successor(AnnotationContentType.class)
				.asList()) {

			String replacement = annotationContent.getText();
			if (Strings.isBlank(replacement)) continue;
			String[] parsedReplacement = Strings.parseConcat("->", replacement);
			if (parsedReplacement.length < 2) continue;

			String sourceText = parsedReplacement[0];
			String targetText = parsedReplacement[1].replace("\\n", "\n");
			if (annotationContent.get().getName(annotationContent).equals(REGEX_REPLACEMENT)) {
				if (Pattern.compile(sourceText).matcher(connectionString).find()) {
					connectionString = connectionString.replaceAll(sourceText, targetText);
					Messages.clearMessages(annotationContent, AttachmentMarkup.class);
				}
				else {
					Messages.storeMessage(annotationContent, AttachmentMarkup.class,
							Messages.info("Replacement regex /" + sourceText
										  + "/ does not match to any text in this attachment."));
				}
			}
			else if (annotationContent.get().getName(annotationContent).equals(REPLACEMENT)) {
				if (connectionString.contains(sourceText)) {
					connectionString = connectionString.replace(sourceText, targetText);
					Messages.clearMessages(annotationContent, AttachmentMarkup.class);
				}
				else {
					Messages.storeMessage(annotationContent, AttachmentMarkup.class,
							Messages.info("Replacement pattern '" + sourceText
										  + "' does not match to any text in this attachment."));
				}
			}
		}
		return connectionString;
	}

	protected boolean isVersioning(Section<? extends AttachmentUpdateMarkup> section) {
		return false;
	}

	protected InputStream getConnectionStream(Section<? extends AttachmentUpdateMarkup> section, URLConnection connection) throws IOException {
		return connection.getInputStream();
	}

	private static State needsUpdate(Environment environment, WikiAttachment attachment, URL url) throws IOException {
		if (attachment == null) return AttachmentMarkup.State.OUTDATED;

		URLConnection connection;
		if (url.getProtocol().equals("file")) {
			connection = url.openConnection();
		}
		else {
			HttpURLConnection httpURLConnection = openHttpConnection(url);
			httpURLConnection.setRequestMethod("HEAD");
			connection = httpURLConnection;
		}
		connection.connect();

		Date attachmentSectionDate = environment.getWikiConnector()
				.getLastModifiedDate(attachment.getParentName(), -1);

		LocalDateTime attachmentSectionDateTime = LocalDateTime.ofInstant(attachmentSectionDate.toInstant(), ZoneId.systemDefault());

		LocalDateTime urlDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(connection.getLastModified()),
				ZoneId.systemDefault());

		LocalDateTime attachmentDateTime = LocalDateTime.ofInstant(attachment.getDate().toInstant(),
				ZoneId.systemDefault());

		State state;
		// we only compare seconds, because http header does not transmit milliseconds...
		if (urlDateTime.truncatedTo(ChronoUnit.SECONDS)
				.isAfter(attachmentDateTime.truncatedTo(ChronoUnit.SECONDS))) {
			state = AttachmentMarkup.State.OUTDATED;
		}
		// import-section is newer than the latest version of the attachment, e.g., because replacements have changed
		else if (attachmentSectionDateTime.isAfter(attachmentDateTime)) {
			state = AttachmentMarkup.State.IMPORT_SECTION_CHANGED;
			LOGGER.info("Attachment section is newer than attachment, checking for changes and update attachment...");
		}
		else if (urlDateTime.equals(LocalDateTime.ofInstant(Instant.ofEpochMilli(0), ZoneId.systemDefault()))) {
			// check if urlDateTime is equal to unix time 0
			// if it is, the time was not set (maybe because of server settings)
			state = AttachmentMarkup.State.UNKNOWN;
			LOGGER.warn("Unable to get valid lastModified info from http connection, " +
						"cannot assess changes to resource without downloading it:\n" + url);
		}
		else {
			state = AttachmentMarkup.State.UP_TO_DATE;
		}
		if (connection instanceof HttpURLConnection) {
			((HttpURLConnection) connection).disconnect();
		}
		return state;
	}

	/**
	 * Opens the {@link HttpURLConnection} for the given URL.
	 * <p>
	 * If supplied, username and password will be sent as basic authorization credentials to the server.
	 * Also, loading credentials from the environment is supported by prefixing either the user or password part
	 * with <tt>env+</tt>.
	 * Non-existing environment variables will result in an empty user or password.
	 * <p>
	 * The connection has a connect and a read timeout, so an unresponsive server results in a
	 * {@link java.net.SocketTimeoutException} instead of blocking the calling thread forever.
	 *
	 * @param url URL to open the connection for
	 * @return HttpURLConnection instance
	 */
	public static HttpURLConnection openHttpConnection(URL url) throws IOException {
		final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
		connection.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
		connection.setReadTimeout(READ_TIMEOUT_MILLIS);

		if (url.getUserInfo() != null) {
			final String[] parts = url.getUserInfo().split(":");
			boolean envLoaded = false;

			// iterate through user and password, load from env, or default to empty String
			for (int i = 0; i <= 1; i++) {
				if (parts[i] != null && parts[i].startsWith("env+")) {
					final String envValue = System.getenv(parts[i].substring(4));
					parts[i] = (envValue != null) ? envValue : "";
					envLoaded = true;
				}
			}

			// use env-loaded values instead of provided ones
			final String basicAuth = envLoaded ? String.join(":", parts) : url.getUserInfo();

			connection.setRequestProperty("Authorization", "Basic " +
														   new String(Base64.getEncoder()
																   .encode(basicAuth.getBytes(UTF_8)), UTF_8)
			);
		}
		else {
			final String username = CredentialProviders.match(url.toString(), CredentialProvider.Credential.USERNAME);

			if (username != null) {
				final String password = CredentialProviders.match(url.toString(), CredentialProvider.Credential.PASSWORD);
				connection.setRequestProperty("Authorization", "Basic " +
															   new String(Base64.getEncoder()
																	   .encode((username + ":" + password).getBytes(UTF_8)), UTF_8)
				);
			}
		}

		return connection;
	}

	protected long getInitialDelayMillis(Section<AttachmentUpdateMarkup> section, long interval) {

		long timeSinceLastRun = section.get().timeSinceLastRun(section);
		if (interval < TimeUnit.HOURS.toMillis(1)) {
			// If we have an interval smaller than one hour, we see it as a
			// delay between executions and start at once. If the updater has run before
			// and was only removed and added again because of a full compilation of the
			// article without a change to the updater itself, we continue with
			// the desired interval.
			return Math.max(0, interval - timeSinceLastRun);
		}
		else {
			// Otherwise, we see it as a rate and start at the given start delay, taking
			// again into account if the same updater has run before.
			return timeSinceLastRun == Long.MAX_VALUE ?
					// updater did not run before, just use the given delay
					getStartDelayFromAnnotation(section) :
					// it did run before, delay for the rest of the interval
					Math.max(0, interval - timeSinceLastRun);
		}
	}

	protected long getStartDelayFromAnnotation(Section<? extends AttachmentUpdateMarkup> section) {
		return 0; // be default, just start immediately
	}

	protected long getIntervalMillis(Section<? extends AttachmentUpdateMarkup> section) {
		Section<TimeStampType> timeStampSection = Sections.successor(section, TimeStampType.class);
		if (timeStampSection == null) return Long.MAX_VALUE;
		long timeInMillis = TimeStampType.getTimeInMillis(timeStampSection);
		if (timeInMillis < MIN_INTERVAL) timeInMillis = MIN_INTERVAL;
		return timeInMillis;
	}

	protected boolean usesOwnScheduling(Section<? extends AttachmentUpdateMarkup> section) {
		return true;
	}

	public static @NotNull String getActionFragment() {
		return System.getProperty("knowwe.attachments.update.actionFragment", "_action");
	}

	private static class UpdateTaskRegistrationScript extends DefaultGlobalCompiler.DefaultGlobalScript<AttachmentUpdateMarkup> {
		private static final Logger LOGGER = LoggerFactory.getLogger(UpdateTaskRegistrationScript.class);

		private static final String UPDATE_TASK_KEY = "updateTaskKey";

		@Override
		public void compile(DefaultGlobalCompiler compiler, Section<AttachmentUpdateMarkup> section) {

			if (section.getArticleManager() == null) return;
			if (section.get().getUrl(section) == null) return;
			if (!section.get().usesOwnScheduling(section)) return;
			long interval = section.get().getIntervalMillis(section);
			if (interval == Long.MAX_VALUE) return;

			UpdateTask updateTask = new UpdateTask(section);
			section.storeObject(compiler, UPDATE_TASK_KEY, updateTask);

			updates(section).timer().scheduleAtFixedRate(updateTask, section.get()
					.getInitialDelayMillis(section, interval), interval, TimeUnit.MILLISECONDS);
		}

		@Override
		public void destroy(DefaultGlobalCompiler compiler, Section<AttachmentUpdateMarkup> section) {
			UpdateTask updateTask = section.removeObject(compiler, UPDATE_TASK_KEY);
			if (updateTask != null) {
				updateTask.cancel();
			}
		}
	}

	private static class UpdateTask extends TimerTask {

		private final WeakReference<Section<AttachmentUpdateMarkup>> section;

		private UpdateTask(Section<AttachmentUpdateMarkup> section) {
			this.section = new WeakReference<>(section);
		}

		@Override
		public void run() {
			Section<AttachmentUpdateMarkup> section = this.section.get();
			// clean up this task, if its section no longer exists...
			if (!Sections.isLive(section)) {
				this.cancel();
				return;
			}

			if (!isAutoUpdatingActive(section.getEnvironment())) return;

			// only perform section update if articles are initialized in case we reference articles from this wiki
			ArticleManager articleManager = section.getArticleManager();
			if (articleManager instanceof DefaultArticleManager) {
				((DefaultArticleManager) articleManager).awaitInitialization();
				section.get().performUpdate(section, false, true);
			}
		}
	}

	private static class InactiveWarningScript extends DefaultGlobalCompiler.DefaultGlobalScript<AttachmentUpdateMarkup> {

		@Override
		public void compile(DefaultGlobalCompiler compiler, Section<AttachmentUpdateMarkup> section) throws CompilerMessage {
			if (!isAutoUpdatingActive(compiler.getEnvironment())) {
				Messages.storeMessage(section, this.getClass(), Messages.info("Auto updating is deactivated using the system property " + KNOWWE_ATTACHMENTS_AUTO_UPDATE_ACTIVE_KEY + "=true/false"));
			}
		}
	}
}
