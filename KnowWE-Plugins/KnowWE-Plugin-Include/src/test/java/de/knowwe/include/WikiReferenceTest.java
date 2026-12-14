/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 * SPDX-License-Identifier: LGPL-3.0-or-later
 */
package de.knowwe.include;

import connector.DummyConnector;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import de.knowwe.core.ArticleManager;
import de.knowwe.core.Environment;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.RootType;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.jspwiki.types.HeaderType;
import de.knowwe.kdom.defaultMarkup.DefaultMarkup;
import de.knowwe.kdom.defaultMarkup.DefaultMarkupType;

import static de.knowwe.core.kdom.parsing.Sections.$;
import static org.junit.Assert.*;

/**
 * Checks how a reference of <code>%%Include</code> or <code>%%InterWikiImport</code> (sent to the source wiki as
 * reference of {@link GetWikiSectionTextAction}) finds the referenced page, header or named section, especially for
 * page names containing an <code>@</code>, which also separates the page from a named section.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 14.12.2026
 */
public class WikiReferenceTest {

	private Environment environment;
	private ArticleManager manager;

	@Before
	public void setUp() {
		RootType root = new RootType();
		root.addChildType(new IncludeMarkup());
		root.addChildType(new NamedMarkup());
		root.addChildType(new HeaderType());
		environment = Environment.create(new DummyConnector(), root);
		manager = environment.getArticleManager();
	}

	@After
	public void tearDown() {
		environment.close();
	}

	@Test
	public void pageWithAt() {
		Article page = page("Solution AU12@5761-ECU", "!!! Solution\n\nText\n");
		assertSame(page.getRootSection(), resolve("Solution AU12@5761-ECU"));
	}

	@Test
	public void pageWithAtAlthoughThePageBeforeTheAtExists() {
		// e.g. a page emptied by mistake: it is still an article of the wiki
		page("Solution AU12", "");
		Article page = page("Solution AU12@5761-ECU", "!!! Solution\n\nText\n");
		assertSame(page.getRootSection(), resolve("Solution AU12@5761-ECU"));
	}

	@Test
	public void headerOfPageWithAt() {
		page("Solution AU12@5761-ECU", "!!! Solution\n\nText\n\n!!! Details\n\nDetails text\n");
		assertEquals("Details", headerText(resolve("Solution AU12@5761-ECU#Details")));
	}

	@Test
	public void headerOfPageWithAtAlthoughThePageBeforeTheAtExists() {
		page("Solution AU12", "!!! Details\n\nOther details\n");
		Article page = page("Solution AU12@5761-ECU", "!!! Solution\n\nText\n\n!!! Details\n\nDetails text\n");
		Section<?> header = resolve("Solution AU12@5761-ECU#Details");
		assertEquals("Details", headerText(header));
		assertSame(page, header.getArticle());
	}

	@Test
	public void namedSection() {
		page("Codes", "%%Named\nfirst content\n@name: first\n%\n\n%%Named\nsecond content\n@name: second\n%\n");
		assertNamedSection("first", resolve("Codes@first"));
		assertNamedSection("second", resolve("Codes@second"));
	}

	@Test
	public void unknownNamedSection() {
		page("Codes", "%%Named\nfirst content\n@name: first\n%\n");
		assertNull(resolve("Codes@unknown"));
	}

	@Test
	public void unknownPage() {
		assertNull(resolve("Solution AU12@5761-ECU"));
		page("Solution AU12", "");
		assertNull(resolve("Solution AU12@5761-ECU"));
	}

	private Article page(String title, String text) {
		manager.registerArticle(title, text);
		Article article = manager.getArticle(title);
		assertNotNull(article);
		return article;
	}

	/**
	 * Resolves the reference as the source wiki does for an import.
	 */
	private Section<?> resolve(String reference) {
		Article includer = page("Includer", "%%Include\n[" + reference + "]\n%\n");
		Section<WikiReference> section = $(includer).successor(WikiReference.class).getFirst();
		assertNotNull(section);
		return WikiReference.findReferencedSection(section, manager);
	}

	private static String headerText(Section<?> section) {
		assertNotNull(section);
		assertTrue(section.get() instanceof HeaderType);
		return ((HeaderType) section.get()).getHeaderText(Sections.cast(section, HeaderType.class));
	}

	private static void assertNamedSection(String name, Section<?> section) {
		assertNotNull(section);
		assertTrue(section.get() instanceof NamedMarkup);
		assertEquals(name, DefaultMarkupType.getAnnotation(section, "name"));
	}

	private static class NamedMarkup extends DefaultMarkupType {

		private static final DefaultMarkup MARKUP = new DefaultMarkup("Named");

		static {
			MARKUP.addAnnotation("name", false);
		}

		NamedMarkup() {
			super(MARKUP);
		}
	}
}
