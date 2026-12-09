/*
 * Copyright (C) 2014 denkbares GmbH, Germany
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

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.events.EventManager;
import com.denkbares.strings.Identifier;
import com.denkbares.strings.Strings;
import com.denkbares.utils.Pair;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.AttachmentManager;
import de.knowwe.core.Attributes;
import de.knowwe.core.DefaultArticleManager;
import de.knowwe.core.Environment;
import de.knowwe.core.action.UserActionContext;
import de.knowwe.core.compile.Compiler;
import de.knowwe.core.compile.Compilers;
import de.knowwe.core.compile.PackageCompiler;
import de.knowwe.core.compile.PackageRegistrationCompiler;
import de.knowwe.core.compile.packaging.PackageManager;
import de.knowwe.core.compile.terminology.TermCompiler;
import de.knowwe.core.compile.terminology.TerminologyManager;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.basicType.AttachmentCompileType;
import de.knowwe.core.kdom.objects.Term;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.kdom.rendering.RenderResult;
import de.knowwe.core.user.UserContext;
import de.knowwe.core.wikiConnector.NotAuthorizedException;
import de.knowwe.core.wikiConnector.WikiAttachment;
import de.knowwe.core.wikiConnector.WikiAttachmentInfo;
import de.knowwe.core.wikiConnector.WikiConnector;
import de.knowwe.core.wikiConnector.WikiObjectInfo;
import de.knowwe.core.wikiConnector.WikiPageInfo;
import de.knowwe.event.ArticleRenamedEvent;
import de.knowwe.plugin.Plugins;
import de.knowwe.plugin.StatusProvider;

public class KnowWEUtils {
	private static final Logger LOGGER = LoggerFactory.getLogger(KnowWEUtils.class);

	public static final List<String> JSPWIKI_TOKENS = Arrays.asList("[", "]", "----", "{{{", "}}}", "{{", "}}", "%%", "\\", "__", "''", "||", "|");

	private static void mask(final StringBuilder buffer, final String toReplace) {
		int index = buffer.indexOf(toReplace);
		while (index >= 0) {
			// string starts with substring which should be replaced
			// or the char before the substring is not ~
			if (index == 0 || !"~".equals(buffer.substring(index - 1, index))) {
				buffer.replace(index, index + toReplace.length(), "~" + toReplace);
			}
			index = buffer.indexOf(toReplace, index + 1);
		}
	}

	private static void unmask(final StringBuilder buffer, final String toReplace) {
		int index = buffer.indexOf(toReplace);
		while (index >= 0) {
			// string does not start with substring which should be replaced
			// or the char before the substring is ~
			if (index != 0 || "~".equals(buffer.substring(index - 1, index))) {
				buffer.replace(index - 1, index + toReplace.length(), toReplace);
			}
			index = buffer.indexOf(toReplace, index + 1);
		}
	}

	/**
	 * Returns the value of the given configuration property. The property is looked up in the wiki properties
	 * (jspwiki[-custom].properties) first, then in the Java system properties under the same key, and finally in the
	 * environment variables under the key transformed to environment variable style (upper case, dots and dashes
	 * replaced by underscores, e.g. "key.sub-key" becomes "KEY_SUB_KEY"). Returns null if the property is not set
	 * anywhere.
	 *
	 * @param property the property key to get the value for
	 * @return the property value or null if not set
	 */

	public static String getProperty(@NotNull Environment environment, String property) {
		String value = environment.getWikiConnector().getWikiProperty(property);
		if (value == null) {
			value = System.getProperty(property);
		}
		if (value == null) {
			value = System.getenv(environmentVariableOf(property));
		}
		return value;
	}

	/**
	 * The environment variable a property is read from, as environment variables cannot carry dots or dashes.
	 */
	private static String environmentVariableOf(String property) {
		return property.toUpperCase().replace('.', '_').replace('-', '_');
	}

	/**
	 * Returns the value of the given configuration property, looked up as in {@link #getProperty(String)}, or
	 * the given default value if the property is not set anywhere.
	 *
	 * @param property     the property key to get the value for
	 * @param defaultValue the value to return if the property is not set
	 * @return the property value or the default value
	 */
	@NotNull
	public static String getProperty(@NotNull Environment environment, String property, @NotNull String defaultValue) {
		String value = getProperty(environment, property);
		return value == null ? defaultValue : value;
	}

	/**
	 * Returns the boolean value of the given configuration property, looked up in the same places and the same order
	 * as {@link #getProperty(String)}. Returns true if the property is set to "true" (ignoring case and surrounding
	 * whitespace), the given default value if it is set nowhere, and false otherwise.
	 * <p>
	 * A flag given on the command line or in the environment counts as set even without a value, because
	 * {@code -Dsome.flag} and {@code SOME_FLAG=} are how a flag is stated there and both yield an empty value. In the
	 * wiki properties an empty value means the opposite, that the key is present but says nothing, as a settings file
	 * can always write the value out.
	 *
	 * @param property     the property key to get the value for
	 * @param defaultValue the value to return if the property is set nowhere
	 * @return the boolean property value or the default value
	 */
	public static boolean getPropertyFlag(@NotNull Environment environment, String property, boolean defaultValue) {
		String configured = environment.getWikiConnector().getWikiProperty(property);
		if (configured != null && !configured.isBlank()) {
			return "true".equalsIgnoreCase(configured.trim());
		}
		String given = System.getProperty(property);
		if (given == null) {
			given = System.getenv(environmentVariableOf(property));
		}
		if (given == null) return defaultValue;
		return given.isBlank() || "true".equalsIgnoreCase(given.trim());
	}

	/**
	 * Masks [, ], ----, {{{, }}} and %% so that JSPWiki will render and not interpret them, if the characters are
	 * already escaped, it will do nothing
	 *
	 * @created 03.03.2011
	 */
	public static String maskJSPWikiMarkup(final String string) {
		if (string == null) return null;
		final StringBuilder temp = new StringBuilder(string);
		maskJSPWikiMarkup(temp);
		return temp.toString();
	}

	/**
	 * Masks JSPWiki links (like [ArticleName]), but only if the link is invalid. A link is invalid, if there is no
	 * article with the given name and the links is also no to an external site or an attachment. This method can be
	 * used to gracefully handle rendering of copy&pasted texts containing [ and ].
	 */
	public static String maskInvalidJSPWikiLinks(final ArticleManager articleManager, final String text) {
		final Pattern linkFinder = Pattern.compile("\\[(?:[^]|]+\\|)?([^]]+)]");
		final Matcher matcher = linkFinder.matcher(text);
		final List<Pair<Integer, Integer>> escapeIndices = new ArrayList<>();
		while (matcher.find()) {
			final String link = matcher.group(1);
			if (articleManager.getArticle(link.replaceAll("#.*$", "")) == null
					&& !link.startsWith("http")
					&& !link.startsWith("file")
					&& !link.startsWith("attach")) {
				escapeIndices.add(new Pair<>(matcher.start(), matcher.end()));
			}
		}
		return insertEscapeIndices(text, escapeIndices);
	}

	private static @NotNull String insertEscapeIndices(String text, List<Pair<Integer, Integer>> escapeIndices) {
		final StringBuilder builder = new StringBuilder(text);
		int shift = 0;
		for (final Pair<Integer, Integer> indices : escapeIndices) {
			final int start = indices.getA();
			final int end = indices.getB();
			builder.insert(indices.getA() + shift++, "~");
			// also escape opening brackets after the first one, but before the closing one
			// if they are not escaped, JSPWiki will also make links for these accidental link subsections
			final char[] chars = new char[end - start - 1];
			builder.getChars(start + shift + 1, end + shift, chars, 0);
			for (int i = 0; i < chars.length; i++) {
				final char aChar = chars[i];
				if (aChar == '[') {
					builder.insert(start + i + 1 + shift++, "~");
				}
			}
		}
		return builder.toString();
	}

	/**
	 * Unmasks [, ], ----, {{{, }}} and %% so that tests of error messages run properly.
	 *
	 * @param string the string to be unmasked
	 * @created 28.09.2012
	 */
	public static String unmaskJSPWikiMarkup(final String string) {
		final StringBuilder temp = new StringBuilder(string);
		unmaskJSPWikiMarkup(temp);
		return temp.toString();
	}

	/**
	 * Masks [, ], ----, {{{, }}} and %% so that JSPWiki will render and not interpret them, if the characters are
	 * already escaped, it will do nothing
	 *
	 * @param builder the builder to destructively mask its contents
	 * @created 03.03.2011
	 */
	public static void maskJSPWikiMarkup(final StringBuilder builder) {
		maskJSPWikiTokens(JSPWIKI_TOKENS, builder);
	}

	/**
	 * Specifically mask the given JSPWiki tokens, so they are not interpreted
	 *
	 * @param jspWikiTokens the tokens to escape
	 * @param builder       the builder to destructively mask its contents
	 */
	public static void maskJSPWikiTokens(Collection<String> jspWikiTokens, StringBuilder builder) {
		for (String token : jspWikiTokens) {
			mask(builder, token);
		}
	}

	/**
	 * Unmasks [, ], ----, {{{, }}} and %% so that tests of error messages run properly.
	 *
	 * @param builder the builder to destructively unmask its contents
	 * @created 28.09.2012
	 */
	public static void unmaskJSPWikiMarkup(final StringBuilder builder) {
		for (String token : JSPWIKI_TOKENS) {
			unmask(builder, token);
		}
	}

	public static void appendToFile(final String path, final String entry) {

		try {
			final OutputStreamWriter writer = new OutputStreamWriter(
					new FileOutputStream(path, true),
					StandardCharsets.UTF_8.newEncoder()
			);
			final BufferedWriter out = new BufferedWriter(writer);
			out.write(entry);
			out.close();
		}
		catch (final Exception e) {
			LOGGER.warn("Unable to append to File", e);
		}
	}

	public static String convertUmlaut(final String text) {
		if (text == null) {
			return null;
		}
		String result = text;
		result = result.replace("Ä", "&Auml;");
		result = result.replace("Ö", "&Ouml;");
		result = result.replace("Ü", "&Uuml;");
		result = result.replace("ä", "&auml;");
		result = result.replace("ö", "&ouml;");
		result = result.replace("ü", "&uuml;");
		result = result.replace("ß", "&szlig;");
		return result;
	}

	/**
	 * Creates a unique anchor name for the section to link to. See method {@link #getWikiLinkPart(Section)} for more
	 * details on how to use this method.
	 *
	 * @param section the section to create the anchor for.
	 * @return the unique anchor name
	 */
	public static String getAnchor(final Section<?> section) {
		return "section-" + section.getID();
	}

	/**
	 * Renders a unique anchor name for the section to link to. See method {@link #getWikiLinkPart(Section)} and {@link
	 * #getURLLink(Section)} for more details on how to use this method.
	 *
	 * @param section the section to create the anchor for
	 * @param result  the output target to be written to
	 * @created 16.08.2013
	 */
	public static void renderAnchor(final Section<?> section, final RenderResult result) {
		final String anchorName = KnowWEUtils.getAnchor(section);
		result.appendHtml("<a class='anchor' name='" + anchorName + "'></a>");
	}

	/**
	 * Returns the ConnectorAttachment for a specified filename on a specified article. Either the title matches the
	 * article and the fileName matches the filename of the attachment or the filename matches the complete path for the
	 * attachment.
	 *
	 * @param title    the title of the article of the attachment
	 * @param fileName the filename of the attachment
	 * @return {@link WikiAttachment} fulfilling the specified parameters or null, if no such attachment exists
	 * @created 27.01.2012
	 */

	public static WikiAttachment getAttachment(@NotNull Environment environment, final String title, final String fileName) throws IOException {
		WikiAttachment actualAttachment = environment
				.getWikiConnector().getAttachment(title + "/" + fileName);
		if (actualAttachment != null) {
			return actualAttachment;
		}
		final Collection<WikiAttachment> attachments = environment
				.getWikiConnector()
				.getAttachments();
		for (final WikiAttachment attachment : attachments) {
			if ((attachment.getFileName().equals(fileName)
					&& attachment.getParentName().equals(title))
					|| attachment.getPath().equals(fileName)) {
				actualAttachment = attachment;
				break;
			}
		}
		return actualAttachment;
	}

	/**
	 * Returns all {@link WikiAttachment}s which full name fits to the regex or which filename matches to the regexp and
	 * which parent has the specified title
	 *
	 * @param title the title of the article
	 * @param regex regular expression the attachments should match to
	 * @return Collection of {@link WikiAttachment}s
	 * @created 09.02.2012
	 */

	public static Collection<WikiAttachment> getAttachments(@NotNull Environment environment, final String title, final String regex) throws IOException {
		final Collection<WikiAttachment> result = new LinkedList<>();
		final Collection<WikiAttachment> attachments = environment
				.getWikiConnector().getAttachments();
		Pattern pattern;
		try {
			pattern = Pattern.compile(regex);
		}
		catch (final PatternSyntaxException e) {
			pattern = Pattern.compile(Pattern.quote(regex));
		}
		for (final WikiAttachment attachment : attachments) {
			// we return the attachment if:
			// the regex argument directly equals the path
			if (!regex.equals(attachment.getPath())) {
				// or the pattern matches the path
				if (!pattern.matcher(attachment.getPath()).matches()) {
					// or we have the correct title and
					if (!attachment.getParentName().equals(title)) {
						continue;
					}
					// the regex either directly equals the file name
					if (!regex.equals(attachment.getFileName())) {
						// or the pattern matches the filename
						if (!pattern.matcher(attachment.getFileName()).matches()) {
							continue;
						}
					}
				}
			}
			result.add(attachment);
		}
		return result;
	}

	public static ResourceBundle getConfigBundle() {
		return ResourceBundle.getBundle("KnowWE_config");
	}

	// public static String repairUmlauts(String s) {
	// // then replace special characters
	// s = s.replaceAll("&szlig;","ß");
	// s = s.replaceAll("&auml;","ä");
	// s = s.replaceAll("&uuml;","ü");
	// s = s.replaceAll("&ouml;","ö");
	// s = s.replaceAll("&Auml;","Ä");
	// s = s.replaceAll("&Uuml;","Ü");
	// s = s.replaceAll("&Ouml;","Ö");
	// s = s.replaceAll("&deg;","°");
	// s = s.replaceAll("&micro;","µ");
	// s = s.replaceAll("&apos;", "'");
	// return(s);
	// }

	public static String getKnowWEExtensionPath(@NotNull Environment environment) {
		return environment.getWikiConnector().getKnowWEExtensionPath();
	}

	public static String getApplicationRootPath(@NotNull Environment environment) {
		return environment.getWikiConnector().getApplicationRootPath();
	}

	/**
	 * Returns if the user has the rights to create new pages
	 *
	 * @param context the user context
	 * @return true if the user has the rights to create new articles
	 * @created 29.11.2013
	 */
	public static boolean canCreatePages(final UserContext context) {
		return context.getEnvironment().getWikiConnector().userCanCreateArticles(context);
	}

	/**
	 * Returns if the user has the read access rights to the specified article.
	 *
	 * @param article the article to check the access rights for
	 * @param context the user context
	 * @return true if the user has the read access rights to the article
	 * @created 29.11.2013
	 */
	public static boolean canView(final Article article, final UserContext context) {
		return canView(article.getTitle(), context);
	}

	/**
	 * Returns if the user has the read access rights to the specified article. Use this instead of {@link
	 * #canView(Article, UserContext)} if only the title is known, e.g. because it stems from a request parameter.
	 *
	 * @param articleTitle the title of the article to check the access rights for
	 * @param context      the user context
	 * @return true if the user has the read access rights to the article
	 */
	public static boolean canView(final String articleTitle, final UserContext context) {
		if (Strings.isBlank(articleTitle)) return false;
		final WikiConnector connector = context.getEnvironment().getWikiConnector();
		// try nine times with catching unexpected exception from AuthorizationManager
		for (int i = 0; i < 9; i++) {
			try {
				return connector.userCanViewArticle(articleTitle, context);
			}
			catch (final ConcurrentModificationException e) {
				// do nothing a few times, because we have no influence here
				Thread.yield();
			}
		}
		// finally, if not passed successfully,
		// try last time throwing the exception
		return connector.userCanViewArticle(articleTitle, context);
	}

	/**
	 * Returns if the user has the read access rights to all of the specified articles.
	 *
	 * @param articles the articles to check the access rights for
	 * @param context  the user context
	 * @return true if the user has the read access rights to all of the articles
	 * @created 29.11.2013
	 */
	private static boolean canView(final Set<Article> articles, final UserContext context) {
		for (final Article article : articles) {
			if (!canView(article, context)) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Returns if the user has the read access rights to the specified section. To be more specific, it checks if the
	 * user has the read access rights to the article that contains the specified section.
	 *
	 * @param section the section to check the access rights for
	 * @param context the user context
	 * @return true if the user has the read access rights to the section
	 * @created 29.11.2013
	 */
	public static boolean canView(final Section<?> section, final UserContext context) {
		return section != null && canView(section.getArticle(), context);
	}

	/**
	 * Returns if the user may view the given compiler, e.g. choose it as a variant: the user has the read access
	 * rights to the markup the compiler compiles. A compiler without such a markup has nothing to check against and
	 * is visible to signed-in (or asserted) users only.
	 *
	 * @param compiler the compiler to check the access rights for
	 * @param context  the user context
	 * @return true if the user may view the compiler
	 */
	public static boolean canView(final Compiler compiler, final UserContext context) {
		return compiler instanceof PackageCompiler packageCompiler
				? canView(packageCompiler.getCompileSection(), context)
				: context.userIsAsserted();
	}

	/**
	 * Returns if the user has the read access rights to all of the specified sections. To be more specific, it checks
	 * if the user has the read access rights to the set of all articles that contain the specified sections.
	 *
	 * @param sections the sections to check the access rights for
	 * @param context  the user context
	 * @return true if the user has the read access rights to all of the sections
	 * @created 29.11.2013
	 */
	public static boolean canView(final Collection<Section<?>> sections, final UserContext context) {
		return canView(Sections.collectArticles(sections), context);
	}

	/**
	 * Checks whether the user has read access rights to the specified section. To be more specific, it checks if the
	 * user has the read access rights to the article that contains the specified section. If not, a {@link
	 * NotAuthorizedException} is thrown.
	 *
	 * @param section the section to check the access rights for
	 * @param context the user context
	 * @throws NotAuthorizedException is thrown if the user has no view rights to the article of the section
	 */
	public static void assertCanView(final Section<?> section, final UserContext context) throws NotAuthorizedException {
		assertSectionGiven(section);
		if (!canView(section, context)) {
			throw new NotAuthorizedException("No view access for section '" + section.getID() + "'.");
		}
	}

	/**
	 * Checks whether the user has read access rights to the specified article. If not, a {@link
	 * NotAuthorizedException} is thrown, which the action dispatcher answers with 403.
	 *
	 * @param articleTitle the title of the article to check the access rights for
	 * @param context      the user context
	 * @throws NotAuthorizedException is thrown if the user has no view rights to the article
	 */
	public static void assertCanView(final String articleTitle, final UserContext context) throws NotAuthorizedException {
		assertTitleGiven(articleTitle);
		if (!canView(articleTitle, context)) {
			throw new NotAuthorizedException("No view access for article '" + articleTitle + "'.");
		}
	}

	/**
	 * Refuses a permission check that has no section to check, rather than failing on the missing section while
	 * building the refusal. A request whose section is gone cannot be granted access to it.
	 *
	 * @param section the section the check was asked for
	 * @throws NotAuthorizedException if no section was given
	 */
	private static void assertSectionGiven(final Section<?> section) throws NotAuthorizedException {
		if (section == null) {
			throw new NotAuthorizedException("The section the request works on does not exist, so its access cannot " +
					"be checked. The page content is probably outdated, please reload.");
		}
	}

	/**
	 * Refuses a permission check that has no page to check, rather than letting it fail deep inside the wiki
	 * connector. A request that does not name the page it works on cannot be granted access to it, so the message
	 * names the parameters a caller may use to name it.
	 *
	 * @param articleTitle the title the check was asked for
	 * @throws NotAuthorizedException if no title was given
	 */
	private static void assertTitleGiven(final String articleTitle) throws NotAuthorizedException {
		if (Strings.isBlank(articleTitle)) {
			throw new NotAuthorizedException("The request does not name the page it works on, so its access cannot " +
					"be checked. Send the page as '" + Attributes.TOPIC + "', 'page' or 'title'.");
		}
	}

	/**
	 * Checks whether the user is authenticated. If not, a {@link NotAuthorizedException} is thrown, which the action
	 * dispatcher answers with 403. Actions that declare {@code Access.AUTH} should call this, so the authentication
	 * requirement is enforced by the action itself and not only by the dispatcher.
	 *
	 * @param context the user context
	 * @throws NotAuthorizedException is thrown if no user is authenticated
	 */
	public static void assertUserAuth(final UserContext context) throws NotAuthorizedException {
		if (!context.userIsAsserted()) {
			throw new NotAuthorizedException("No authenticated user.");
		}
	}

	/**
	 * Returns if the user has the write access rights to the specified article.
	 *
	 * @param articleTitle the title of the article to check the access rights for
	 * @param user         the user context
	 * @return true if the user has the write access rights to the article
	 * @created 29.11.2013
	 */
	public static boolean canWrite(final String articleTitle, final UserContext user) {
		if (Strings.isBlank(articleTitle)) return false;
		return user.getEnvironment().getWikiConnector().userCanEditArticle(
				articleTitle, user);
	}

	/**
	 * Returns if the user has the write access rights to the specified article.
	 *
	 * @param article the article to check the access rights for
	 * @param user    the user context
	 * @return true if the user has the write access rights to the article
	 * @created 29.11.2013
	 */
	public static boolean canWrite(final Article article, final UserContext user) {
		return user.getEnvironment().getWikiConnector().userCanEditArticle(
				article.getTitle(), user);
	}

	/**
	 * Returns if the user has permission to attach files to the specified article.
	 *
	 * @param article the article to check the access rights for
	 * @param user    the user context
	 * @return true if the user has the upload permissions
	 * @created 29.11.2013
	 */
	public static boolean canUpload(final Article article, final UserContext user) {
		return canUpload(article.getTitle(), user);
	}

	/**
	 * Returns if the user has permission to attach files to the specified article. Use this instead of {@link
	 * #canUpload(Article, UserContext)} if the attachment is stored by article title, because attachments can also be
	 * added to wiki pages that are not (yet) an {@link Article}.
	 *
	 * @param articleTitle the title of the article to check the access rights for
	 * @param user         the user context
	 * @return true if the user has the upload permissions
	 */
	public static boolean canUpload(final String articleTitle, final UserContext user) {
		if (Strings.isBlank(articleTitle)) return false;
		return user.getEnvironment().getWikiConnector().userCanUploadAttachment(articleTitle, user);
	}

	/**
	 * Checks whether the user has permission to attach files to the specified article. If not, a {@link
	 * NotAuthorizedException} is thrown, which the action dispatcher answers with 403.
	 *
	 * @param articleTitle the title of the article to check the access rights for
	 * @param context      the user context
	 * @throws NotAuthorizedException is thrown if the user is not allowed to attach files to the article
	 */
	public static void assertCanUpload(final String articleTitle, final UserContext context) throws NotAuthorizedException {
		assertTitleGiven(articleTitle);
		if (!canUpload(articleTitle, context)) {
			throw new NotAuthorizedException("No upload access for article '" + articleTitle + "'.");
		}
	}

	private static boolean canWrite(final Set<Article> articles, final UserContext user) {
		for (final Article article : articles) {
			if (!canWrite(article, user)) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Returns if the user has the write access rights to the specified section. To be more specific, it checks if the
	 * user has the write access rights to the article that contains the specified section.
	 *
	 * @param section the section to check the access rights for
	 * @param user    the user context
	 * @return true if the user has the write access rights to the section
	 * @created 29.11.2013
	 */
	public static boolean canWrite(final Section<?> section, final UserContext user) {
		return section != null && canWrite(section.getArticle(), user);
	}

	/**
	 * Checks whether the user has write access rights to the specified section. To be more specific, it checks if the
	 * user has the write access rights to the article that contains the specified section. If not, a {@link
	 * NotAuthorizedException} is thrown.
	 *
	 * @param section the section to check the access rights for
	 * @param context the user context
	 * @throws NotAuthorizedException is thrown if the user has no view rights to the article of the section
	 */
	public static void assertCanWrite(final Section<?> section, final UserContext context) throws NotAuthorizedException {
		assertSectionGiven(section);
		if (!canWrite(section, context)) {
			throw new NotAuthorizedException("No write access for section '" + section.getID() + "'.");
		}
	}

	/**
	 * Checks whether the user has write access rights to the specified article. If not, a {@link
	 * NotAuthorizedException} is thrown, which the action dispatcher answers with 403.
	 *
	 * @param articleTitle the title of the article to check the access rights for
	 * @param context      the user context
	 * @throws NotAuthorizedException is thrown if the user has no write rights to the article
	 */
	public static void assertCanWrite(final String articleTitle, final UserContext context) throws NotAuthorizedException {
		assertTitleGiven(articleTitle);
		if (!canWrite(articleTitle, context)) {
			throw new NotAuthorizedException("No write access for article '" + articleTitle + "'.");
		}
	}

	/**
	 * Checks whether the user has the rights to create new pages. If not, a {@link NotAuthorizedException} is thrown,
	 * which the action dispatcher answers with 403.
	 *
	 * @param context the user context
	 * @throws NotAuthorizedException is thrown if the user is not allowed to create new pages
	 */
	public static void assertCanCreatePages(final UserContext context) throws NotAuthorizedException {
		if (!canCreatePages(context)) {
			throw new NotAuthorizedException("No permission to create new articles.");
		}
	}

	/**
	 * Checks whether the user is in a given wiki group.
	 *
	 * @param groupName the group name to check for
	 * @param user      the user to check the group for
	 * @return true, if the user is member of the group, false else
	 */
	public static boolean isInGroup(final String groupName, final UserContext user) {
		return user.getEnvironment()
				.getWikiConnector()
				.userIsMemberOfGroup(groupName, user);
	}

	/**
	 * Checks whether the given article (or article with the given title) is compiled as an article (e.g.
	 * %%InterWikiImport or %%Attachment-Markup with @compile: true)
	 * the @compile: true flag.
	 *
	 * @param title the article to check
	 * @return true if the given article is an attachment article, false otherwise
	 */
	public static boolean isAttachmentArticle(ArticleManager articleManager, String title) {
		if (!(articleManager instanceof DefaultArticleManager)) return false;
		AttachmentManager attachmentManager = ((DefaultArticleManager) articleManager).getAttachmentManager();
		return attachmentManager.isAttachmentArticle(title);
	}

	/**
	 * Checks whether the given article is compiled as an article (e.g. %%InterWikiImport or %%Attachment-Markup with
	 *
	 * @param article the article to check
	 * @return true if the given article is an attachment article, false otherwise
	 */
	public static boolean isAttachmentArticle(Article article) {
		ArticleManager articleManager = article.getArticleManager();
		if (!(articleManager instanceof DefaultArticleManager defaultArticleManager)) return false;
		return defaultArticleManager.getAttachmentManager().isAttachmentArticle(article);
	}

	/**
	 * Checks whether the given user is a wiki admin.
	 *
	 * @param user the user to check
	 * @return true, if the user is an admin, false else
	 */
	public static boolean isAdmin(final UserContext user) {
		return user.userIsAdmin();
	}

	/**
	 * Returns if the user has the write access rights to all of the specified sections. To be more specific, it checks
	 * if the user has the write access rights to the set of all articles that contain the specified sections.
	 *
	 * @param sections the sections to check the access rights for
	 * @param user     the user context
	 * @return true if the user has the write access rights to all of the sections
	 * @created 29.11.2013
	 */
	public static boolean canWrite(final Collection<Section<?>> sections, final UserContext user) {
		return canWrite(Sections.collectArticles(sections), user);
	}

	public static String getRealPath(@NotNull Environment environment, String varPath) {
		if (varPath.contains("$root_path$")) {
			String rootPath = environment.getWikiConnector()
					.getApplicationRootPath();
			rootPath = rootPath.replace('\\', '/');
			rootPath = rootPath.replaceAll("/+$", "");
			varPath = varPath.replace("$root_path$", rootPath);
		}
		return varPath;
	}

	/**
	 * Returns the term identifier if the given Section has the type SimpleTerm, the text of the Section else.
	 *
	 * @param section the Section which should implement the interface SimpleTerm
	 * @created 08.02.2012
	 */
	public static Identifier getTermIdentifier(final Section<?> section) {
		if (section.get() instanceof Term) {
			final Section<Term> termSection = Sections.cast(section, Term.class);
			return termSection.get().getTermIdentifier(termSection);
		}
		else {
			return new Identifier(Strings.trimQuotes(section.getText()));
		}
	}

	/**
	 * Returns the term identifier if the given Section has the type SimpleTerm, the text of the Section else.
	 *
	 * @param termSection the Section which should implement the interface SimpleTerm
	 * @created 06.05.2012
	 */
	public static String getTermName(final Section<?> termSection) {
		if (termSection.get() instanceof Term) {
			final Section<Term> simpleSection = Sections.cast(termSection, Term.class);
			return simpleSection.get().getTermName(simpleSection);
		}
		else {
			return Strings.trimQuotes(termSection.getText());
		}
	}

	/**
	 * Will convert the given link to an absolute URL by pre-fixing the base-url configured in the wiki-properties under
	 * 'jspwiki.baseURL'.
	 *
	 * @param relativeLink The relative link to convert to an absolute link such as "Wiki.jsp?page=ABC", is allowed to
	 *                     either start with or without a leading slash
	 * @return an absolute URL such as "http://localhost:8080/KnowWE/Wiki.jsp?page=ABC"
	 */

	public static String getAsAbsoluteLink(@NotNull Environment environment, String relativeLink) {
		final String baseUrl = StringUtils.stripEnd(environment.getWikiConnector().getBaseUrl(), "/");
		relativeLink = StringUtils.stripStart(relativeLink, "/");
		return baseUrl + "/" + relativeLink;
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article.
	 *
	 * @param article the article title to create the link for
	 * @return the created link
	 * @see #getURLLink(Section)
	 * @see #getWikiLinkPart(Section)
	 */
	public static String getLinkHTMLToArticle(final Article article) {
		return getLinkHTMLToArticle(article, article.getTitle());
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article. Attachment articles are linked to the article
	 * compiling them.
	 *
	 * @param article  the article to create the link for
	 * @param linkText the text for the link
	 * @return the created link
	 * @see #getURLLink(Article)
	 */
	public static String getLinkHTMLToArticle(final Article article, final String linkText) {
		return getLinkHTMLToURL(getURLLink(article), linkText);
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article. Attachment articles are linked to the article
	 * compiling them.
	 *
	 * @param manager the article manager to resolve attachment articles with
	 * @param title   the article title to create the link for
	 * @return the created link
	 * @see #getURLLink(ArticleManager, String)
	 */
	public static String getLinkHTMLToArticle(@NotNull ArticleManager manager, final String title) {
		return getLinkHTMLToArticle(manager, title, title);
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article. Attachment articles are linked to the article
	 * compiling them.
	 *
	 * @param manager  the article manager to resolve attachment articles with
	 * @param title    the article title to create the link for
	 * @param linkText the text for the link
	 * @return the created link
	 * @see #getURLLink(ArticleManager, String)
	 */
	public static String getLinkHTMLToArticle(@NotNull ArticleManager manager, final String title, final String linkText) {
		return getLinkHTMLToURL(getURLLink(manager, title), linkText);
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article.
	 *
	 * @param title the article title to create the link for
	 * @return the created link
	 * @see #getURLLink(Section)
	 * @see #getWikiLinkPart(Section)
	 * @deprecated attachment articles are not redirected to the article compiling them, use
	 * {@link #getLinkHTMLToArticle(ArticleManager, String)} or {@link #getLinkHTMLToArticle(Article)} instead
	 */
	@Deprecated
	public static String getLinkHTMLToArticle(final String title) {
		return getLinkHTMLToURL(buildURLLink(title), title);
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article.
	 *
	 * @param title    the article title to create the link for
	 * @param linkText the text for the link
	 * @return the created link
	 * @see #getURLLink(Section)
	 * @see #getWikiLinkPart(Section)
	 * @deprecated attachment articles are not redirected to the article compiling them, use
	 * {@link #getLinkHTMLToArticle(ArticleManager, String, String)} or {@link #getLinkHTMLToArticle(Article, String)}
	 * instead
	 */
	@Deprecated
	public static String getLinkHTMLToArticle(final String title, final String linkText) {
		return getLinkHTMLToURL(buildURLLink(title), linkText);
	}

	private static String getLinkHTMLToURL(String url, String linkText) {
		return "<a href='" + url + "' >" + Strings.encodeHtml(linkText) + "</a>";
	}

	/**
	 * Creates a url link that can be placed e.g. into a &lt;a href="..."&gt; tag to reference the specified article.
	 *
	 * @param title the article title to create the link for
	 * @return the created link
	 * @see #getURLLink(Section)
	 * @see #getWikiLinkPart(Section)
	 */
	public static String getURLLink(ArticleManager manager, final String title) {
		return getURLLink(manager, title, -1);
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article in the specified version.
	 *
	 * @param title   the article title to create the link for
	 * @param version the article version to link to
	 * @return the created link
	 * @see #getURLLink(Section)
	 * @see #getWikiLinkPart(Section)
	 */
	public static String getURLLink(ArticleManager manager, String title, final int version) {
		title = fixAttachmentArticleLinks(manager, title);
		return "Wiki.jsp?page=" + Strings.encodeURL(title) + (version == -1 ? "" : "&version=" + version);
	}

	/**
	 * Creates an url link with GET parameters that can be placed into a &lt;a href="..."&gt; tag to reference
	 * the specified article, e.g., <code>Wiki.jsp?page=MyPage&foo=1&bar=baz</code>. Attachment articles are linked to
	 * the article compiling them.
	 * Note, that both parameter keys and values will be URL encoded by this method.
	 *
	 * @param manager    the article manager to resolve attachment articles with
	 * @param title      the article title to create the link for
	 * @param parameters the set of GET parameters, where the first entry is the key and the second entry the value
	 * @return the link with GET parameters
	 */
	@SafeVarargs
	public static String getURLLink(@NotNull ArticleManager manager, String title, Pair<String, String>... parameters) {
		return buildURLLink(fixAttachmentArticleLinks(manager, title), parameters);
	}

	/**
	 * Creates an url link with GET parameters that can be placed into a &lt;a href="..."&gt; tag to reference
	 * the specified article, e.g., <code>Wiki.jsp?page=MyPage&foo=1&bar=baz</code>.
	 * Note, that both parameter keys and values will be URL encoded by this method.
	 *
	 * @param title      the article title to create the link for
	 * @param parameters the set of GET parameters, where the first entry is the key and the second entry the value
	 * @return the link with GET parameters
	 * @deprecated attachment articles are not redirected to the article compiling them, use
	 * {@link #getURLLink(ArticleManager, String, Pair[])} or {@link #getURLLink(Article)} instead
	 */
	@Deprecated
	@SafeVarargs
	public static String getURLLink(String title, Pair<String, String>... parameters) {
		return buildURLLink(title, parameters);
	}

	@SafeVarargs
	private static String buildURLLink(String title, Pair<String, String>... parameters) {
		StringBuilder builder = new StringBuilder();
		builder.append("Wiki.jsp?page=")
				.append(Strings.encodeURL(title));
		for (Pair<String, String> parameter : parameters) {
			builder.append("&")
					.append(Strings.encodeURL(parameter.getA()))
					.append("=")
					.append(Strings.encodeURL(parameter.getB()));
		}
		return builder.toString();
	}

	private static String fixAttachmentArticleLinks(@NotNull ArticleManager manager, String title) {
		Article article = manager.getArticle(title);
		if (article != null) {
			title = getArticleCompilingAttachmentArticle(article).getTitle();
		}
		return title;
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified article.
	 *
	 * @param article the article to create the link for
	 * @return the created link
	 * @see #getURLLink(Section)
	 * @see #getWikiLinkPart(Section)
	 */
	public static String getURLLink(final Article article) {
		if (article.getArticleManager() != null) {
			return getURLLink(article.getArticleManager(), article.getTitle());
		}
		return buildURLLink(article.getTitle());
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified attachment of the specified article.
	 *
	 * @param article    the article to create the link for
	 * @param attachment the attachment to create the link for
	 * @return the created link
	 */
	public static String getURLLink(final Article article, final String attachment) {
		return "attach/" + article.getTitle() + "/" + attachment;
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the specified attachment of the specified article.
	 *
	 * @param attachment the attachment to create the link for
	 * @return the created link
	 */
	public static String getURLLink(final WikiAttachment attachment) {
		return "attach/" + attachment.getPath();
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to this section. The created link navigates the user to the article of
	 * the section. If the section is rendered with an anchor (see method {@link #getAnchor(Section)}) the page is also
	 * scrolled to the section.
	 *
	 * @param section the section to create the link for
	 * @return the created link
	 * @see #getURLLink(Article)
	 * @see #getWikiLinkPart(Section)
	 */
	public static String getLinkHTMLToSection(final Section<?> section) {
		return "<a href='" + getURLLink(section) + "'>" + section
				.getTitle() + "</a>";
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to this section. The created link navigates the user to the article of
	 * the section. If the section is rendered with an anchor (see method {@link #getAnchor(Section)}) the page is also
	 * scrolled to the section.
	 *
	 * @param section the section to create the link for
	 * @return the created link
	 * @see #getURLLink(Article)
	 * @see #getWikiLinkPart(Section)
	 */
	public static String getURLLink(final Section<?> section) {
		String title = getArticleCompilingAttachmentArticle(section.getArticle()).getTitle();
		return "Wiki.jsp?page=" + Strings.encodeURL(title) + "#" + getAnchor(section);
	}

	/**
	 * If the article is an attachment article, return the article containing the section compiling that article. If it
	 * is not an attachment article, the given article is returned.
	 */
	@NotNull
	public static Article getArticleCompilingAttachmentArticle(Article article) {
		final ArticleManager articleManager = article.getArticleManager();
		if (articleManager instanceof DefaultArticleManager) {
			final Set<Section<AttachmentCompileType>> compilingAttachmentSections = ((DefaultArticleManager) articleManager).getAttachmentManager()
					.getCompilingAttachmentSections(article);
			if (!compilingAttachmentSections.isEmpty()) {
				Article compilingArticle = compilingAttachmentSections.iterator().next().getArticle();
				if (compilingArticle != null) {
					return compilingArticle;
				}
			}
		}
		return article;
	}

	/**
	 * Creates a &lt;a href="..."&gt; styled link to the diff of the specified article. Usually, version1 is the newer
	 * version and version2 the older one.
	 *
	 * @param title    the article title to create the link for
	 * @param version1 the version containing the changes
	 * @param version2 the base version
	 * @return the created link
	 * @see #getURLLink(Section)
	 * @see #getWikiLinkPart(Section)
	 */
	public static String getDiffURLLink(final String title, final int version1, final int version2) {
		return "Diff.jsp?page=" + title + "&r1=" + version1 + "&r2=" + version2;
	}

	public static String getURLLinkToObjectInfoPage(final Identifier identifier) {
		return "javascript:KNOWWE.plugin.compositeEditTool.openCompositeEditDialog(&quot;" + Strings.unquote(identifier.toExternalForm()) + "&quot;);";
	}

	/**
	 * Returns the String stored as a cookies with the given name from the UserContext. If no cookie exists, null is
	 * returned.
	 *
	 * @param name    the name of the cookie
	 * @param context the user context
	 * @return the stored cookie or null, if no cookie with the given name exists
	 * @created 11.02.2013
	 */
	public static String getCookie(final String name, final UserContext context) {
		final Cookie[] cookies = context.getCookies();
		for (final Cookie cookie : cookies) {
			if (cookie.getName().equals(name)) {
				return cookie.getValue();
			}
		}
		return null;
	}

	/**
	 * Cleans cookies for Sections that do no longer exist. This only works, if the section is sometime called from
	 * within an ajax Action (like RerenderContentPartAction), because an ActionContext is needed.
	 *
	 * @param cookieNamePattern a pattern that matches the name for the cookie to be cleaned up exactly
	 * @param sectionIdGroup    the capture group in the pattern that contains the section id.
	 */
	public static void cleanupSectionCookies(final UserContext context, final Pattern cookieNamePattern, final int sectionIdGroup) {
		if (!(context instanceof UserActionContext)) {
			return;
		}
		final HttpServletRequest request = context.getRequest();
		if (request == null) {
			return;
		}
		final Cookie[] cookies = request.getCookies();
		if (cookies != null) {
			for (final Cookie cookie : cookies) {
				final String name = cookie.getName();
				final Matcher matcher = cookieNamePattern.matcher(name);
				if (!matcher.find()) {
					continue;
				}
				final String sectionId = matcher.group(sectionIdGroup);
				try {
					final Section<?> section = Sections.get(context, sectionId);
					if (section != null) {
						continue;
					}
				}
				catch (final NumberFormatException ignore) {
					// if the parse section id is not a valid section id, we also clean up the cookie
				}
				cookie.setMaxAge(0);
				((UserActionContext) context).getResponse().addCookie(cookie);
			}
		}
	}

	/**
	 * Convenience method to get the value of the cookie. This method does the same as the Method {@link
	 * KnowWEUtils#getCookie(String, UserContext)}, but never returns null, except null is given as the default value.
	 * The default value will not be set as the cookie, but returned, if no cookie is given yet (for example with new
	 * users).
	 *
	 * @param name         the name of the cookie
	 * @param defaultValue the value to be returned, if the cookie could not be found
	 * @param context      the user context
	 * @return the stored cookie or null, if no cookie with the given name exists
	 * @created 11.02.2013
	 */
	public static String getCookie(final String name, final String defaultValue, final UserContext context) {
		String cookie = getCookie(name, context);
		if (cookie == null) {
			cookie = defaultValue;
		}
		return cookie;
	}

	/**
	 * Returns the version of the article at the given date or the version saved closest before the given date. If there
	 * is no such version or article, -1 is returned. In JSPWiki -1 represents the latest version of an article.
	 */
	public static int getArticleVersionAtDate(@NotNull Environment environment, final String title, final Date date) throws IOException {
		final WikiPageInfo articleVersionInfoAtDate = getArticleVersionInfoAtDate(environment, title, date);
		return articleVersionInfoAtDate == null ? -1 : articleVersionInfoAtDate.getVersion();
	}

	/**
	 * Returns an info object representing the version of the article that was saved at the given date or the version
	 * saved closest and before the given date. If there is no such version or the article does not exist, null is
	 * returned.
	 *
	 * @return an info object of the article for the given date
	 */

	public static WikiPageInfo getArticleVersionInfoAtDate(@NotNull Environment environment, final String title, final Date date) throws IOException {
		return getObjectInfoAtDate(environment.getWikiConnector().getArticleHistory(title), date);
	}

	/**
	 * Returns an info object representing the version of the attachment that was saved at the given date or the version
	 * saved closest and before the given date. If there is no such version or the attachment does not exist, null is
	 * returned.
	 *
	 * @return an info object of the attachment for the given date
	 */

	public static WikiAttachmentInfo getAttachmentVersionInfoAtDate(@NotNull Environment environment, final String title, final Date date) throws IOException {
		return getObjectInfoAtDate(environment.getWikiConnector().getAttachmentHistory(title), date);
	}

	/**
	 * Returns the version of the attachment at the given date or the version saved closest before the given date. If
	 * there is no such version or article, -1 is returned. In JSPWiki -1 represents the latest version of an
	 * attachment.
	 */
	public static int getAttachmentVersionAtDate(@NotNull Environment environment, final String title, final Date date) throws IOException {
		final WikiAttachmentInfo attachmentVersionInfoAtDate = getAttachmentVersionInfoAtDate(environment, title, date);
		return attachmentVersionInfoAtDate == null ? -1 : attachmentVersionInfoAtDate.getVersion();
	}

	private static <T extends WikiObjectInfo> T getObjectInfoAtDate(final List<T> objectHistory, final Date date) {
		return objectHistory.stream()
				// get the first that was saved before or equal to the given date
				.filter(pageInfo -> pageInfo.getSaveDate().before(date) || pageInfo.getSaveDate().equals(date))
				.findFirst()
				.orElse(null);
	}

	/**
	 * Create a JSPWiki markup link for the article of the given section
	 *
	 * @param section the section  we want to link to
	 * @return the link string compatible with JSPWiki
	 */
	public static String getWikiLink(Section<?> section) {
		return getWikiLink(getArticleManager(section), getWikiLinkPart(section));
	}

	/**
	 * Create a JSPWiki markup link for the given article
	 *
	 * @param article the article we want to link to
	 * @return the link string compatible with JSPWiki
	 */
	public static String getWikiLink(Article article) {
		String title = article.getTitle();
		title = fixAttachmentArticleLinks(getArticleManager(article), title);
		return "[" + title + "]";
	}

	/**
	 * Create a JSPWiki markup link for the given article title
	 *
	 * @param title the article title we want to link to
	 * @return the link string compatible with JSPWiki
	 */
	public static String getWikiLink(ArticleManager manager, String title) {
		title = fixAttachmentArticleLinks(manager, title);
		return "[" + title + "]";
	}

	/**
	 * Create a JSPWiki markup link with the given label and article
	 *
	 * @param label   the label of the link
	 * @param section the title of the article
	 * @return the link string compatible with JSPWiki
	 */
	public static String getWikiLink(String label, Section<?> section) {
		return getWikiLink(getArticleManager(section), label, getWikiLinkPart(section));
	}

	/**
	 * Create a JSPWiki markup link with the given label and article
	 *
	 * @param label        the label of the link
	 * @param articleTitle the title of the article
	 * @return the link string compatible with JSPWiki
	 */
	public static String getWikiLink(ArticleManager manager, String label, String articleTitle) {
		String title = fixAttachmentArticleLinks(manager, articleTitle);
		// append section id if the section is not the root section
		if (label == null || label.equals(articleTitle)) {
			return "[" + title + "]";
		}
		return "[" + label + "|" + title + "]";
	}

	/**
	 * Creates a wiki-markup-styled link to this section. The created link navigates the user to the article of the
	 * section. If the section is rendered with an anchor (see method {@link #getAnchor(Section)}) the page is also
	 * scrolled to the section.
	 * <p>
	 * Please note that the link will only work if it is put into "[" ... "]" brackets and rendered through the wiki
	 * rendering pipeline.
	 *
	 * @param section the section to create the link for
	 * @return the created link
	 * @see #getWikiLink(Section)
	 * @see #getURLLink(Section)
	 * @see #getURLLink(Article)
	 */
	public static String getWikiLinkPart(final Section<?> section) {
		String link = section.getTitle();
		if (link != null) { // for links to compiled attachments, we link to the parent article
			link = fixAttachmentArticleLinks(getArticleManager(section), link);
		}
		// append section id if the section is not the root section
		if (section.getParent() != null) {
			link += "#" + section.getID();
		}
		return link;
	}

	public static String cleanWikiPageName(String name) {
		return name.replace("+", "_").replaceAll("[\\\\/:]+", "-");
	}

	public static String readFile(final String fileName) {
		try {
			return Strings.readFile(fileName);
		}
		catch (final IOException e) {
			LOGGER.error("Unable to read File", e);
			return "";
		}
	}

	public static String readStream(final InputStream inputStream) {
		return Strings.readStream(inputStream);
	}

	public static void writeFile(final String path, final String content) {
		try {
			Strings.writeFile(path, content);
		}
		catch (final Exception e) {
			LOGGER.error("Unable to write file", e);
		}
	}

	/**
	 * Returns the TerminologyManagers of the {@link TermCompiler}s compiling the give compile Section.
	 *
	 * @param section the section to get the TerminologyManagers for
	 * @return the {@link TerminologyManager}s of the given section
	 * @created 15.11.2013
	 */
	public static Collection<TerminologyManager> getTerminologyManagers(final Section<?> section) {
		final Collection<TermCompiler> compilers = Compilers.getCompilers(section, TermCompiler.class);
		return KnowWEUtils.getTerminologyManagers(compilers);
	}

	/**
	 * Returns all TerminologyManagers of the given {@link ArticleManager}.
	 *
	 * @param manager the {@link ArticleManager} to get the TerminologyManagers for
	 * @return the {@link TerminologyManager}s of the given manager
	 * @created 15.11.2013
	 */
	public static Collection<TerminologyManager> getTerminologyManagers(final ArticleManager manager) {
		final Collection<TermCompiler> compilers = Compilers.getCompilers(manager, TermCompiler.class);
		return KnowWEUtils.getTerminologyManagers(compilers);
	}

	/**
	 * Returns all TerminologyManagers of the given {@link ArticleManager} that are from {@link Compiler} of the given
	 * compiler class.
	 *
	 * @param manager       the {@link ArticleManager} to get the TerminologyManagers for
	 * @param compilerClass the type of the {@link Compiler}s we want the {@link TerminologyManager}s from
	 * @return the {@link TerminologyManager}s of the given manager
	 * @created 15.11.2013
	 */
	public static Collection<TerminologyManager> getTerminologyManagers(final ArticleManager manager, final Class<? extends TermCompiler> compilerClass) {
		final Collection<? extends TermCompiler> compilers = Compilers.getCompilers(manager,
				compilerClass);
		return KnowWEUtils.getTerminologyManagers(compilers);
	}

	private static Collection<TerminologyManager> getTerminologyManagers(final Collection<? extends TermCompiler> compilers) {
		return compilers.stream()
				.map(TermCompiler::getTerminologyManager)
				.collect(Collectors.toList());
	}

	/**
	 * Returns the article manager responsible for the section. Temporary articles (e.g. previews) have no article
	 * manager of their own; for them the article manager of their environment is returned.
	 *
	 * @throws IllegalStateException if there is no environment
	 */
	@NotNull
	public static ArticleManager getArticleManager(@NotNull Section<?> section) {
		return getArticleManager(section.getArticle());
	}

	/**
	 * Returns the article manager responsible for the article, see {@link #getArticleManager(Section)}.
	 */
	@NotNull
	public static ArticleManager getArticleManager(@NotNull Article article) {
		ArticleManager manager = article.getArticleManager();
		return manager != null ? manager : article.getEnvironment().getArticleManager();
	}

	/**
	 * Returns the event manager of the environment the section belongs to, see {@link Environment#getEventManager()}.
	 * Sections of articles created without any environment (plain unit tests) use the global event manager.
	 */
	@NotNull
	public static EventManager getEventManager(@NotNull Section<?> section) {
		return eventManagerOf(section.findEnvironment());
	}

	/**
	 * Returns the event manager of the environment the article belongs to, see {@link #getEventManager(Section)}.
	 */
	@NotNull
	public static EventManager getEventManager(@NotNull Article article) {
		return eventManagerOf(article.findEnvironment());
	}

	/**
	 * Returns the event manager of the environment the article manager belongs to, see {@link
	 * #getEventManager(Section)}.
	 */
	@NotNull
	public static EventManager getEventManager(@NotNull ArticleManager manager) {
		return eventManagerOf(manager.findEnvironment());
	}

	/**
	 * Returns the event manager of the environment the compiler belongs to, see {@link #getEventManager(Section)}.
	 */
	@NotNull
	public static EventManager getEventManager(@NotNull Compiler compiler) {
		return eventManagerOf(compiler.findEnvironment());
	}

	@NotNull
	private static EventManager eventManagerOf(@Nullable Environment environment) {
		// objects created without an environment exist only in plain unit tests; they share the global manager
		return environment == null ? EventManager.getInstance() : environment.getEventManager();
	}

	@NotNull
	public static EventManager getEventManager(@NotNull UserContext context) {
		return context.getEnvironment().getEventManager();
	}

	private static Environment requireEnvironment(@Nullable Environment environment, String what) {
		if (environment == null) {
			throw new IllegalStateException("No environment available for " + what);
		}
		return environment;
	}

	/**
	 * Returns the {@link PackageManager} of the given {@link ArticleManager}.
	 *
	 * @param manager the ArticleManager we want the {@link PackageManager} from
	 * @created 07.01.2014
	 */
	@NotNull
	public static PackageManager getPackageManager(final ArticleManager manager) {
		return Objects.requireNonNull(Compilers.getCompiler(manager, PackageRegistrationCompiler.class))
				.getPackageManager();
	}

	/**
	 * Returns the {@link PackageManager} for the given {@link Section}.
	 *
	 * @param section the {@link Section} we want the {@link PackageManager} for
	 * @created 07.01.2014
	 */
	public static PackageManager getPackageManager(final Section<?> section) {
		return getPackageManager(getArticleManager(section));
	}

	public static void storeObject(final Section<?> s, final String key, final Object o) {
		KnowWEUtils.storeObject(null, s, key, o);
	}

	public static void storeObject(final Compiler compiler, final Section<?> s, final String key, final Object o) {
		s.storeObject(compiler, key, o);
	}

	public static Object getStoredObject(final Section<?> section, final String key) {
		return KnowWEUtils.getStoredObject(null, section, key);
	}

	public static Object getStoredObject(final Compiler compiler, final Section<?> section, final String key) {
		return section.getObject(compiler, key);
	}

	/**
	 * Returns an object of the given class from section store using the fully qualified class name as key
	 *
	 * @param clazz the class of the returned object
	 * @return the object stored for the given clazz in the given section
	 */
	public static <T> T getStoredObject(final Section<?> section, final Class<T> clazz) {
		//noinspection unchecked
		return (T) getStoredObject(section, clazz.getName());
	}

	/**
	 * Returns the date the specified article has been modified the last time. This method also works if the specified
	 * article is not the latest one. Therefore this method does NOT (!) return the modification date of the specified
	 * article, but the modification date of the specified article's name within the corresponding article manager.
	 *
	 * @param article the article to get the latest modification date for
	 * @return the last modification date
	 * @created 16.02.2014
	 */
	public static Date getLastModified(final Article article) {
		final WikiConnector connector = article.getEnvironment().getWikiConnector();
		final String title = article.getTitle();
		final int version = connector.getVersion(title);
		return connector.getLastModifiedDate(title, version);
	}

	/**
	 * Returns the latest @{@link WikiPageInfo instance from the given article's history.
	 * <p>
	 *
	 * @param article Required
	 * @return null if no history exists
	 */
	public static WikiPageInfo getLatestArticleHistory(final Article article) {
		final WikiConnector connector = article.getEnvironment().getWikiConnector();
		final String title = article.getTitle();

		try {
			final List<WikiPageInfo> articleHistory = connector.getArticleHistory(title);
			return (articleHistory != null && !articleHistory.isEmpty()) ? articleHistory.get(0) : null;
		}
		catch (final IOException e) {
			LOGGER.warn("Error fetching article history for " + article, e);
			return null;
		}
	}

	/**
	 * Returns the version number of the latest version of the specified article. This method also works if the
	 * specified article is not the latest instance. Therefore this method does NOT (!) return the version of the
	 * specified article, but the latest version of the specified article's name within the corresponding article
	 * manager.
	 *
	 * @param article the article to get the latest version for
	 * @return the latest version
	 * @created 16.02.2014
	 */
	public static int getLatestVersion(final Article article) {
		final WikiConnector connector = article.getEnvironment().getWikiConnector();
		final String title = article.getTitle();
		return connector.getVersion(title);
	}

	/**
	 * Returns a unique hash or integer for the status of the wiki for a given user. The hash should stay the same as
	 * long as the status does not change, but change if the status changes.
	 *
	 * @param context context of the user
	 * @return current wiki status for a user
	 */
	public static String getOverallStatus(final UserContext context) {
		int overAllStatus = 0;
		for (final StatusProvider statusProvider : Plugins.getStatusProviders()) {
			overAllStatus += statusProvider.getStatus(context);
		}
		return Integer.toHexString(overAllStatus);
	}

	/**
	 * Renames an article in the article manager. Does nothing if no article with the old title is registered.
	 */
	public static void renameArticle(@NotNull Environment environment, final String oldArticleTitle, final String newArticleTitle) {
		final ArticleManager manager = environment.getArticleManager();
		manager.open();
		try {
			final Article oldArticle = manager.getArticle(oldArticleTitle);
			if (oldArticle == null) return;
			manager.deleteArticle(oldArticleTitle);
			// create article with the new content
			Article newArticle = manager.registerArticle(newArticleTitle, oldArticle.getText());
			environment.getEventManager().fireEvent(new ArticleRenamedEvent(oldArticle, newArticle));
		}
		finally {
			manager.commit();
		}
	}

	/**
	 * Returns and array of locales based on sorted by preferred labels given by the browser. This array always contains
	 * at least one element.
	 */
	public static Locale[] getBrowserLocales(final UserContext context) {
		return context.getBrowserLocales();
	}

	/**
	 * Opens a page transaction and a registration frame of the article manager for code that changes several articles
	 * in place. Prefer {@link de.knowwe.core.change.ArticleChangeSet} if the new article texts are known up front.
	 * Persistence is only grouped and rolled back if the page provider supports it, see
	 * {@link WikiConnector#hasRollbackPageProvider()}.
	 */
	public static void openPageTransaction(final UserContext context) {
		// same order as ArticleChangeSet, the page transaction is acquired before the frame
		context.getEnvironment().getWikiConnector().openPageTransaction(context.getUserName());
		try {
			context.getArticleManager().open();
		}
		catch (RuntimeException e) {
			context.getEnvironment().getWikiConnector().rollbackPageTransaction(context.getUserName());
			throw e;
		}
	}

	/**
	 * Commits a transaction opened by {@link #openPageTransaction(UserContext)} and waits until the changed articles
	 * are compiled, so that a following transaction sees their current sections.
	 */
	public static void commitPageTransaction(final UserContext context, final String commitMsg) {
		final ArticleManager articleManager = context.getArticleManager();
		try {
			context.getEnvironment().getWikiConnector().commitPageTransaction(context.getUserName(), commitMsg);
		}
		finally {
			articleManager.commit();
		}
		try {
			articleManager.getCompilerManager().awaitTermination();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			LOGGER.error("awaitTermination was interrupted", e);
		}
	}

	/**
	 * Rolls back a transaction opened by {@link #openPageTransaction(UserContext)}. The registration frame is only
	 * rolled back if persistence could be rolled back as well, otherwise it stays open and the caller has to commit it
	 * with {@link #commitPageTransaction(UserContext, String)}.
	 *
	 * @return whether the transaction was rolled back and closed
	 */
	public static boolean rollbackPageTransaction(final UserContext context) {
		WikiConnector connector = context.getEnvironment().getWikiConnector();
		boolean rollbackFrame = connector.hasRollbackPageProvider();
		try {
			// ArticleManager.rollback() expects the files to be restored already
			connector.rollbackPageTransaction(context.getUserName());
		}
		finally {
			if (rollbackFrame) context.getArticleManager().rollback();
		}
		return rollbackFrame;
	}

	/**
	 * Re-compiles the given articles without changing it. The articles are parsed and compiled again. The method waits
	 * until the compilation is completed.
	 *
	 * @param articles the articles to recompile
	 */
	public static void reCompileArticles(Article... articles) throws InterruptedException {
		if (articles.length == 0) return;
		ArticleManager articleManager = articles[0].getArticleManager();
		if (articleManager == null) return;
		articleManager.open();
		try {
			for (Article article : articles) {
				articleManager.registerArticle(article.getTitle(), article.getText());
			}
		}
		finally {
			articleManager.commit();
		}
		articleManager.getCompilerManager().awaitTermination();
	}

	public static String getThreadDump() {
		try {
			StringBuilder threadDump = new StringBuilder(System.lineSeparator());
			ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
			for (ThreadInfo threadInfo : threadMXBean.dumpAllThreads(true, true)) {
				threadDump.append(threadInfo.toString());
			}
			return threadDump.toString();
		}
		catch (Throwable e) {
			return "Unable to generate thread dump due to exception: " + e.getClass() + ": " + e.getMessage();
		}
	}

	public static String getThreadDumpViaJcmd() {
		File output = null;
		try {
			output = File.createTempFile("thread-dump-", ".txt");
			Process process = new ProcessBuilder("jcmd", Long.toString(ProcessHandle.current()
					.pid()), "Thread.print", "-l")
					.redirectErrorStream(true)
					.redirectOutput(output)
					.start();
			// a dump is taken when something hangs: it must not hang itself
			if (!process.waitFor(JCMD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				LOGGER.warn("jcmd did not finish within {} seconds, taking the thread dump without it", JCMD_TIMEOUT_SECONDS);
				return getThreadDump(); // fallback
			}
			return Files.readString(output.toPath(), StandardCharsets.UTF_8);
		}
		catch (IOException e) {
			LOGGER.warn("Unable to generate thread dump via jcmd: {}: {}", e.getClass(), e.getMessage());
			return getThreadDump(); // fallback
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return getThreadDump(); // fallback
		}
		finally {
			if (output != null && !output.delete()) output.deleteOnExit();
		}
	}

	private static final int JCMD_TIMEOUT_SECONDS = 60;

	/**
	 * Checks whether the given user created the page or attachment within the last hour.
	 * The caller must additionally verify authentication and the edit permission for the object.
	 */
	public static boolean allowDeletionByCreator(
			@NotNull Environment environment,
			String objectName,
			boolean attachment,
			String userName
	) throws IOException {
		WikiConnector connector = environment.getWikiConnector();
		List<? extends WikiObjectInfo> history = attachment
				? connector.getAttachmentHistory(objectName)
				: connector.getArticleHistory(objectName);
		// git backed history names the author by full name, other providers by login name
		return allowDeletionByCreator(history, userName, connector.getUserFullName(userName), System.currentTimeMillis());
	}

	static boolean allowDeletionByCreator(
			List<? extends WikiObjectInfo> history,
			String userName,
			@Nullable String fullName,
			long currentTime
	) {
		if (history == null || history.isEmpty() || StringUtils.isBlank(userName)) return false;
		// The creator and creation time belong to revision 1, regardless of the provider's history order.
		for (WikiObjectInfo revision : history) {
			if (revision.getVersion() != 1) continue;
			boolean isCreator = userName.equals(revision.getAuthor())
					|| (!StringUtils.isBlank(fullName) && fullName.equals(revision.getAuthor()));
			if (!isCreator || revision.getSaveDate() == null) return false;
			long age = currentTime - revision.getSaveDate().getTime();
			return age >= 0 && age <= 60 * 60 * 1000L;
		}
		return false;
	}
}
