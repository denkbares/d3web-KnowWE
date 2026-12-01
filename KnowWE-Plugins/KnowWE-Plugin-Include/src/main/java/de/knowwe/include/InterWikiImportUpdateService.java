package de.knowwe.include;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletResponse;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.events.Event;
import com.denkbares.events.EventListener;
import com.denkbares.strings.Strings;
import com.denkbares.utils.Stopwatch;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.DefaultArticleManager;
import de.knowwe.core.Environment;
import de.knowwe.core.EnvironmentService;
import de.knowwe.core.ServiceKey;
import de.knowwe.core.action.Action;
import de.knowwe.core.compile.variables.InterWikiVariableMarkup;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.wikiConnector.WikiAttachment;
import de.knowwe.core.wikiConnector.WikiConnector;
import de.knowwe.event.ArticleManagerCommitDoneEvent;
import de.knowwe.event.ArticleUpdateEvent;
import de.knowwe.kdom.attachment.AttachmentUpdateMarkup;
import de.knowwe.core.utils.TimeLimitedInputStream;

import static de.knowwe.core.kdom.parsing.Sections.$;

public final class InterWikiImportUpdateService implements EnvironmentService {

	public static final ServiceKey<InterWikiImportUpdateService> SERVICE = ServiceKey.of(InterWikiImportUpdateService.class, environment -> {
		InterWikiImportUpdateService service = new InterWikiImportUpdateService(environment);
		service.initialize();
		return service;
	});

	private static final Logger LOGGER = LoggerFactory.getLogger(InterWikiImportUpdateService.class);

	private final long pollIntervalMillis = TimeUnit.MINUTES.toMillis(10);
	private final AtomicBoolean initialized = new AtomicBoolean(false);
	private final Set<String> registeredMarkupIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
		private final AtomicLong number = new AtomicLong(1);

		@Override
		public Thread newThread(@NotNull Runnable runnable) {
			Thread thread = new Thread(runnable, "InterWikiImportPoller-" + number.getAndIncrement());
			thread.setDaemon(true);
			return thread;
		}
	});

	private record ImportInfo(String sectionId, String wiki, String page, @Nullable String sectionHeading,
	                          @Nullable Instant latestChange, @Nullable String from, @Nullable String link) {
	}

	private record PollResult(List<InterWikiChanges.Update> updates, boolean notAuthorized, boolean failed,
	                          @Nullable String error) {
		private PollResult {
			updates = List.copyOf(updates);
		}
	}

	private record SourcePoll(String wiki, List<ImportInfo> snapshots, PollResult result) {
	}

	/**
	 * Asks a source wiki for the changes of the given imports. The service only talks to other wikis through this
	 * interface, so tests can stand in for the source wikis.
	 */
	interface ChangeRequester {

		/**
		 * @param wiki             the normalized URL of the source wiki
		 * @param requestedImports the imports to get the changes for, each with the latest change already imported
		 * @return the changes of the source wiki, or null if there is no answer
		 */
		@Nullable
		InterWikiChanges requestChanges(String wiki, List<InterWikiChanges.RequestedImport> requestedImports) throws IOException;
	}

	private volatile ChangeRequester changeRequester = InterWikiImportUpdateService::requestChangesByHttp;

	/** The time of the last check of the imports using a variable, by their attachment path without source wiki. */
	private final Map<String, Long> lastChecks = new ConcurrentHashMap<>();

	/**
	 * The environment of the wiki whose imports this service keeps up to date.
	 */
	private final Environment environment;

	private InterWikiImportUpdateService(@NotNull Environment environment) {
		this.environment = environment;
	}

	/**
	 * Returns the update service of the specified environment, started on first access and closed together with the
	 * environment.
	 */
	public static InterWikiImportUpdateService of(@NotNull Environment environment) {
		return environment.getService(InterWikiImportUpdateService.SERVICE);
	}

	@Override
	public void close() {
		LOGGER.info("Shutting down InterWikiImport update poller.");
		environment.getEventManager().unregister(pageSaveListener);
		poller.shutdownNow();
	}

	public void initialize() {
		if (!initialized.compareAndSet(false, true)) return;
		environment.getEventManager().registerListener(pageSaveListener);

		poller.scheduleWithFixedDelay(this::pollAllSources, 0, pollIntervalMillis,
				TimeUnit.MILLISECONDS);
	}

	/** Titles of saved pages, whose new version has not been committed yet (lower case). */
	private final Set<String> savedTitles = ConcurrentHashMap.newKeySet();

	/**
	 * Saving a page always fetches the source text of its imports again (force update), so changes of
	 * the import markup itself, e.g. added or changed {@code @replacement} / {@code @regexReplacement}
	 * annotations, are applied right away instead of only after the next change in the source wiki.
	 * The byte comparison in {@code updateAttachmentWithSourceText} prevents new attachment versions
	 * for unchanged content.
	 * <p>
	 * The save is fired before the new version is registered, so the update is triggered once the
	 * commit containing the page is done. Startup and recompiles fire no save, so they trigger nothing.
	 */
	private final EventListener pageSaveListener = new EventListener() {
		@Override
		public Collection<Class<? extends Event>> getEvents() {
			return List.of(ArticleUpdateEvent.class, ArticleManagerCommitDoneEvent.class);
		}

		@Override
		public void notify(Event event) {
			if (event instanceof ArticleUpdateEvent updateEvent) {
				String title = updateEvent.getTitle();
				// attachments are reported with their path, they contain no import markups to be updated
				if (title != null && !title.contains("/")) savedTitles.add(title.toLowerCase());
			}
			else if (event instanceof ArticleManagerCommitDoneEvent commitEvent) {
				if (savedTitles.isEmpty()) return;
				List<String> titles = commitEvent.getCommittedTitles().stream()
						.filter(title -> savedTitles.remove(title.toLowerCase()))
						.toList();
				if (titles.isEmpty() || !AttachmentUpdateMarkup.isAutoUpdatingActive(environment)) return;
				ArticleManager articleManager = commitEvent.getArticleManager();
				poller.execute(() -> forceUpdateAfterSave(articleManager, titles));
			}
		}
	};

	private void forceUpdateAfterSave(ArticleManager articleManager, List<String> titles) {
		List<Section<InterWikiImportMarkup>> markups = new ArrayList<>();
		boolean variablesSaved = false;
		for (String title : titles) {
			Article article = articleManager.getArticle(title);
			if (article == null) continue;
			markups.addAll($(article).successor(InterWikiImportMarkup.class).asList());
			variablesSaved |= !$(article).successor(InterWikiVariableMarkup.class).isEmpty();
		}
		try {
			pollMarkups(markups, true);
			// a new value of a variable is a new source wiki for the imports using the variable: fetch its content
			// right away instead of with the next regular poll
			if (variablesSaved) pollMarkups(getRegisteredMarkupsUsingVariables(), false);
		}
		catch (RuntimeException e) {
			LOGGER.warn("Unable to update InterWikiImports after saving pages {}", titles, e);
		}
	}

	private List<Section<InterWikiImportMarkup>> getRegisteredMarkupsUsingVariables() {
		List<Section<InterWikiImportMarkup>> markups = new ArrayList<>();
		for (String markupId : registeredMarkupIds) {
			Section<InterWikiImportMarkup> markup = Sections.get(environment, markupId, InterWikiImportMarkup.class);
			if (Sections.isLive(markup) && markup.get().getWikiVariable(markup) != null) markups.add(markup);
		}
		return markups;
	}

	/**
	 * Replaces the access to the source wikis. For tests, which must not import from a real wiki.
	 */
	void setChangeRequester(@NotNull ChangeRequester changeRequester) {
		this.changeRequester = changeRequester;
	}

	void logLastCheck(String key) {
		lastChecks.put(key, System.currentTimeMillis());
	}

	@Nullable
	Long getLastCheck(String key) {
		return lastChecks.get(key);
	}

	/**
	 * Adds one snapshot for each source wiki of the given import. An import with <code>@wiki</code> has one source
	 * wiki, an import using a variable one for each value of the variable.
	 */
	private void addSnapshots(Section<InterWikiImportMarkup> markup, boolean force, Collection<ImportInfo> snapshots) {
		List<String> wikis = markup.get().getWikis(markup);
		if (wikis.size() > 1) {
			// the local text of a tracking import can only follow one source
			if (markup.get().isTrackingMode(markup)) return;
			// two wikis sharing one attachment would overwrite each other
			if (markup.get().getSourceKeyConflict(markup) != null) return;
		}
		for (String wiki : wikis) {
			Instant latestChange = force ? null : markup.get().getLatestChange(markup, wiki);
			// Without attachment the latest change is of no use: the content has to be fetched whether it has
			// changed since then or not. This happens if the attachment was deleted, e.g. because a variable did
			// not have this wiki as its value for a while.
			if (latestChange != null && !markup.get().hasWikiAttachment(markup, wiki)) latestChange = null;
			snapshots.add(new ImportInfo(
					markup.getID(),
					wiki,
					markup.get().getPageName(markup),
					markup.get().getSectionName(markup),
					latestChange,
					markup.get().getImportSourceLabel(markup),
					markup.get().getImportSourceLink(markup)));
		}
	}

	public void register(Section<InterWikiImportMarkup> markup) {
		if (markup == null) return;
		registeredMarkupIds.add(markup.getID());
	}

	/**
	 * Polls a single markup on demand (used by the manual refresh button), reusing the same
	 * {@code @latestChange}-aware pipeline as the periodic poller. With {@code force=true}
	 * the request is sent with {@code latestChange=null}, so the source always returns the
	 * current text — but the byte comparison in {@code updateAttachmentWithSourceText} still
	 * prevents an unnecessary new attachment version when the content has not changed.
	 */
	public void pollSingleMarkup(Section<InterWikiImportMarkup> markup, boolean force) {
		pollMarkups(List.of(markup), force);
	}

	/**
	 * Polls the given markups together, like {@link #pollSingleMarkup(Section, boolean)}: one request
	 * per source wiki and one page change for all their updates. Polling the markups of a page one by
	 * one would let each update write the page based on its previous text, so the update of one markup
	 * (e.g. its {@code @latestChange}) would be overwritten by the next one.
	 */
	public void pollMarkups(Collection<Section<InterWikiImportMarkup>> markups, boolean force) {
		if (!AttachmentUpdateMarkup.isAutoUpdatingActive(environment) && !force) return;
		List<ImportInfo> snapshots = new ArrayList<>();
		for (Section<InterWikiImportMarkup> markup : markups) {
			if (!Sections.isLive(markup)) continue;
			addSnapshots(markup, force, snapshots);
		}
		Map<String, List<ImportInfo>> snapshotsByWiki = new LinkedHashMap<>();
		for (ImportInfo snapshot : snapshots) {
			snapshotsByWiki.computeIfAbsent(snapshot.wiki(), k -> new ArrayList<>()).add(snapshot);
		}
		if (snapshotsByWiki.isEmpty()) return;

		ArticleManager articleManager = environment.getArticleManager();
		if (articleManager instanceof DefaultArticleManager defaultArticleManager) {
			defaultArticleManager.awaitInitialization();
		}

		applyPollResults(pollSources(snapshotsByWiki));
	}

	public void deregister(Section<InterWikiImportMarkup> markup) {
		if (markup == null) return;
		registeredMarkupIds.remove(markup.getID());
	}

	public long getPollIntervalMillis() {
		return pollIntervalMillis;
	}

	private void pollAllSources() {
		if (!AttachmentUpdateMarkup.isAutoUpdatingActive(environment)) return;
		pollRegisteredMarkups();
	}

	/**
	 * Polls the source wikis of all registered imports once, like the periodic poll does, and removes the attachments
	 * of source wikis no import imports from any more.
	 */
	void pollRegisteredMarkups() {
		ArticleManager articleManager = environment.getArticleManager();
		if (articleManager instanceof DefaultArticleManager defaultArticleManager) {
			defaultArticleManager.awaitInitialization();
		}

		deleteObsoleteAttachments();

		List<ImportInfo> snapshots = getImportSnapshots();
		if (snapshots.isEmpty()) return;

		Map<String, List<ImportInfo>> markupsByWiki = snapshots.stream()
				.collect(Collectors.groupingBy(ImportInfo::wiki));

		List<SourcePoll> polls = pollSources(markupsByWiki);
		int notAuthorizedSources = (int) polls.stream().filter(poll -> poll.result().notAuthorized()).count();
		int failedSources = (int) polls.stream().filter(poll -> poll.result().failed()).count();
		int updatedImports = applyPollResults(polls);

		StringBuilder summary = new StringBuilder("InterWikiImport polling finished for ")
				.append(markupsByWiki.size())
				.append(" source wikis and ")
				.append(snapshots.size())
				.append(" registered imports: ")
				.append(updatedImports)
				.append(" imports updated");
		if (notAuthorizedSources > 0) {
			summary.append(", ").append(notAuthorizedSources).append(" sources were not authorized");
		}
		if (failedSources > 0) {
			summary.append(", ").append(failedSources).append(" sources failed");
		}
		summary.append('.');
		LOGGER.info(summary.toString());
	}

	private List<ImportInfo> getImportSnapshots() {
		List<ImportInfo> snapshots = new ArrayList<>();
		for (String markupId : registeredMarkupIds) {
			Section<InterWikiImportMarkup> markup = Sections.get(environment, markupId, InterWikiImportMarkup.class);
			if (!Sections.isLive(markup)) {
				registeredMarkupIds.remove(markupId);
				continue;
			}

			addSnapshots(markup, false, snapshots);
		}
		return snapshots;
	}

	/**
	 * Deletes the attachments of imports using a variable that belong to a source wiki the variable no longer has as
	 * a value. Their content is not compiled any more. Only attachments named like the ones of these imports are
	 * deleted, and none of imports in tracking mode, as these keep the history of their reference.
	 */
	private void deleteObsoleteAttachments() {
		Map<String, List<Section<InterWikiImportMarkup>>> markupsByTitle = new LinkedHashMap<>();
		for (Section<InterWikiImportMarkup> markup : getRegisteredMarkupsUsingVariables()) {
			markupsByTitle.computeIfAbsent(markup.getTitle(), k -> new ArrayList<>()).add(markup);
		}
		WikiConnector connector = environment.getWikiConnector();
		for (Map.Entry<String, List<Section<InterWikiImportMarkup>>> entry : markupsByTitle.entrySet()) {
			String title = entry.getKey();
			Set<String> prefixes = new LinkedHashSet<>();
			Set<String> usedPaths = new LinkedHashSet<>();
			for (Section<InterWikiImportMarkup> markup : entry.getValue()) {
				if (markup.get().isTrackingMode(markup)) continue;
				prefixes.add(markup.get().getSourceAttachmentPathPrefix(markup));
			}
			if (prefixes.isEmpty()) continue;
			// whatever any import of the page uses must stay
			for (Section<InterWikiImportMarkup> markup : $(markupsByTitle.get(title).get(0).getArticle()).successor(InterWikiImportMarkup.class)) {
				for (String wiki : markup.get().getWikis(markup)) {
					String path = markup.get().getWikiAttachmentPath(markup, wiki);
					if (path != null) usedPaths.add(path);
				}
			}
			try {
				for (WikiAttachment attachment : connector.getRootAttachments(title)) {
					String path = attachment.getPath();
					if (usedPaths.contains(path) || !path.endsWith(".txt")) continue;
					if (prefixes.stream().noneMatch(path::startsWith)) continue;
					LOGGER.info("Deleting attachment {}, its wiki is no longer a source of the InterWikiImport.", path);
					connector.deleteAttachment(title, attachment.getFileName(), "SYSTEM");
				}
			}
			catch (IOException | RuntimeException e) {
				LOGGER.warn("Unable to delete obsolete InterWikiImport attachments of page {}: {}", title, e.getMessage());
			}
		}
	}

	/**
	 * Sends the change-poll requests to the source wikis. This must happen WITHOUT holding the
	 * ArticleManager lock: a slow or unresponsive source wiki would otherwise block every page save
	 * (and everything else that needs the lock) in this wiki for as long as the request takes.
	 */
	private List<SourcePoll> pollSources(Map<String, List<ImportInfo>> snapshotsByWiki) {
		List<SourcePoll> polls = new ArrayList<>();
		for (Map.Entry<String, List<ImportInfo>> entry : snapshotsByWiki.entrySet()) {
			polls.add(new SourcePoll(entry.getKey(), entry.getValue(), pollSource(entry.getKey(), entry.getValue())));
		}
		return polls;
	}

	/**
	 * Records the outcome of the given polls and applies their updates, all under one ArticleManager
	 * lock, so the updates of all polled markups end up in a single page change per page.
	 *
	 * @return the number of updated imports
	 */
	private int applyPollResults(List<SourcePoll> polls) {
		boolean hasUpdates = polls.stream().anyMatch(poll -> !poll.result().updates().isEmpty());
		ArticleManager articleManager = environment.getArticleManager();
		articleManager.open();
		try {
			for (SourcePoll poll : polls) {
				recordOutcome(poll.snapshots(), poll.result());
			}
			return hasUpdates ? processUpdates(polls) : 0;
		}
		finally {
			articleManager.commit();
		}
	}

	private PollResult pollSource(String wiki, List<ImportInfo> snapshots) {
		if (wiki == null || wiki.isBlank() || snapshots.isEmpty()) {
			return new PollResult(List.of(), false, false, null);
		}

		try {
			Stopwatch stopwatch = new Stopwatch();
			List<InterWikiChanges.RequestedImport> requestedImports = snapshots.stream()
					.map(snapshot -> new InterWikiChanges.RequestedImport(
							snapshot.sectionId(),
							snapshot.page(),
							snapshot.sectionHeading(),
							snapshot.latestChange(),
							snapshot.from(),
							snapshot.link()))
					.toList();
			InterWikiChanges changes = changeRequester.requestChanges(wiki, requestedImports);
			if (changes == null) return new PollResult(List.of(), false, false, null);

			if (changes.getStatus() == InterWikiChanges.Status.not_authorized) {
				LOGGER.warn("Not authorized to poll InterWikiImport changes from {}.", wiki);
				return new PollResult(List.of(), true, false,
						"Source wiki rejected the change-poll request as not authorized.");
			}

			if (changes.getUpdates().isEmpty()) return new PollResult(List.of(), false, false, null);
			stopwatch.log(LOGGER, "Found " + changes.getUpdates()
					.size() + " changed InterWikiImport markups for " + wiki + ": " + changes.getUpdates()
					.stream()
					.map(u -> Sections.get(environment, u.requestingSectionId()))
					.filter(Objects::nonNull)
					.map(Section::getTitle)
					.collect(Collectors.joining(", ")));
			return new PollResult(changes.getUpdates(), false, false, null);
		}
		catch (Exception e) {
			LOGGER.warn("Failed to poll InterWikiImport changes from {}: {}: {}", wiki, e.getClass()
					.getSimpleName(), e.getMessage());
			return new PollResult(List.of(), false, true, e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/**
	 * Records the outcome of a poll attempt on every involved markup, regardless of whether
	 * anything changed: it refreshes the "last check" timestamp and stores a warning message on
	 * failure (so a failing sync is visible in the markup, not silently stuck at "No check yet")
	 * or clears a previous warning on success.
	 */
	private void recordOutcome(List<ImportInfo> snapshots, PollResult result) {
		for (ImportInfo snapshot : snapshots) {
			Section<InterWikiImportMarkup> markup = Sections.get(environment, snapshot.sectionId(), InterWikiImportMarkup.class);
			if (!Sections.isLive(markup)) continue;
			// an import using a variable has several source wikis, so its message has to tell which one failed
			String wiki = markup.get().getWikiVariable(markup) == null ? null : snapshot.wiki();
			markup.get().recordSyncOutcome(markup, snapshot.wiki(), syncFailureMessage(result, wiki));
			markup.get().clearObsoleteSyncMessages(markup);
		}
	}

	@Nullable
	private static String syncFailureMessage(PollResult result, @Nullable String wiki) {
		if (!result.notAuthorized() && !result.failed()) return null;
		String detail = result.error();
		return "Last attempt to check for changes in the source wiki" + (wiki == null ? "" : " " + wiki) + " failed"
				+ (detail == null ? "." : ": " + detail);
	}

	private int processUpdates(List<SourcePoll> polls) {
		Map<String, String> replacements = new LinkedHashMap<>();
		int updatedImports = 0;
		for (SourcePoll poll : polls) {
			String wiki = poll.wiki();
			for (InterWikiChanges.Update update : poll.result().updates()) {
				Section<InterWikiImportMarkup> markup = Sections.get(environment, update.requestingSectionId(), InterWikiImportMarkup.class);
				if (!Sections.isLive(markup)) {
					registeredMarkupIds.remove(update.requestingSectionId());
					continue;
				}

				boolean attachmentChanged = markup.get().updateAttachmentWithSourceText(markup, wiki, update.sourceText());
				if (markup.get().shouldUpdateLatestChange(markup, attachmentChanged)
						&& !update.sourceLatestChange().equals(markup.get().getLatestChange(markup, wiki))) {
					markup.get().collectLatestChangeReplacement(markup, wiki, update.sourceLatestChange(), replacements);
				}
				updatedImports++;
			}
		}
		if (!replacements.isEmpty()) {
			Sections.replaceAsSystem(environment, replacements, "Update after changes in remote wiki");
		}
		return updatedImports;
	}

	private static InterWikiChanges requestChangesByHttp(String wiki, List<InterWikiChanges.RequestedImport> requestedImports) throws IOException {
		String urlString = wiki + AttachmentUpdateMarkup.getActionFragment() + "/GetWikiChangesSinceAction";
		URL url = new URL(urlString);
		HttpURLConnection connection = AttachmentUpdateMarkup.openHttpConnection(url);
		connection.setRequestMethod("POST");
		connection.setRequestProperty("Content-Type", Action.JSON);
		connection.setDoOutput(true);

		byte[] requestBytes = InterWikiChanges.toRequestJson(requestedImports).getBytes(StandardCharsets.UTF_8);
		// should we optimize the request size?
		LOGGER.info("Polling {} InterWikiImport changes from {} with request payload of {} kB.", requestedImports.size(), wiki,
				String.format("%.1f", requestBytes.length / 1024.0));
		try (OutputStream outputStream = connection.getOutputStream()) {
			outputStream.write(requestBytes);
			outputStream.flush();
		}

		int responseCode = connection.getResponseCode();
		if (responseCode != HttpServletResponse.SC_OK) {
			throw new IOException("Unexpected response " + responseCode + " while polling " + url);
		}

		// the read timeout applies to each read only, the whole response gets a time limit too
		try (InputStream inputStream = new TimeLimitedInputStream(connection.getInputStream(),
				TimeLimitedInputStream.DOWNLOAD_TIME_LIMIT_MILLIS, "Polling " + url)) {
			return InterWikiChanges.fromJson(Strings.readStream(inputStream));
		}
		finally {
			connection.disconnect();
		}
	}
}
