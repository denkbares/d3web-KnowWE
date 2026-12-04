/*
 * Copyright (C) 2013 University Wuerzburg, Computer Science VI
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
package de.knowwe.ontology.kdom;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.rdf4j.model.impl.SimpleNamespace;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.repository.RepositoryException;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.RDFParseException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.semanticcore.config.RepositoryConfigs;
import com.denkbares.strings.Identifier;
import com.denkbares.strings.Strings;
import de.knowwe.core.compile.terminology.TerminologyManager;
import de.knowwe.core.kdom.basicType.AttachmentType;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.report.Message;
import de.knowwe.core.report.Messages;
import de.knowwe.core.utils.KnowWEUtils;
import de.knowwe.core.wikiConnector.WikiAttachment;
import de.knowwe.core.wikiConnector.WikiConnector;
import de.knowwe.kdom.defaultMarkup.AnnotationContentType;
import de.knowwe.kdom.defaultMarkup.DefaultMarkupType;
import de.knowwe.ontology.compile.OntologyCompiler;
import de.knowwe.ontology.compile.OntologyHandler;
import de.knowwe.ontology.compile.OntologyMarkup;
import de.knowwe.ontology.kdom.namespace.AbbreviationDefinition;
import de.knowwe.ontology.kdom.objectproperty.Property;
import de.knowwe.ontology.kdom.resource.Resource;
import de.knowwe.rdf2go.Rdf2GoCore;
import de.knowwe.rdf2go.utils.Rdf2GoUtils;
import de.knowwe.core.Environment;
import de.knowwe.core.utils.TimeLimitedInputStream;

/**
 * Adds the all the terms of the statements that are in the repository by default or are added via import to the {@link
 * TerminologyManager}
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 23.04.2015
 */
public class InitTerminologyHandler extends OntologyHandler<OntologyMarkup> {
	private static final Logger LOGGER = LoggerFactory.getLogger(InitTerminologyHandler.class);

	// timeouts for ontologies imported from a URL, the same as for the attachment updates from a URL
	// (AttachmentUpdateMarkup.openHttpConnection)
	static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = (int) TimeUnit.SECONDS.toMillis(30);
	static final int DEFAULT_READ_TIMEOUT_MILLIS = (int) TimeUnit.SECONDS.toMillis(60);
	private static volatile int connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MILLIS;
	private static volatile int readTimeoutMillis = DEFAULT_READ_TIMEOUT_MILLIS;
	private static volatile long downloadTimeLimitMillis = TimeLimitedInputStream.DOWNLOAD_TIME_LIMIT_MILLIS;

	private static final Map<String, TermCache> importCache = new HashMap<>();
	/**
	 * The repository config of the cores that find the terms of an import. The queries need rdfs reasoning, an in-memory
	 * store is enough and much cheaper to create than a GraphDB repository. GraphDB additionally finds a few terms of
	 * the rdf, owl and xsd vocabularies, but they are all part of the base terminology registered anyway.
	 */
	private static final String TERMINOLOGY_CONFIG = "RDFS_RDF4J_OPTIMIZED";
	private final AtomicLong threadCount = new AtomicLong(1);
	private final ExecutorService executorService = Executors.newFixedThreadPool(2, r -> {
		Thread t = new Thread(r, "InitTerminologyHandler-" + threadCount.getAndIncrement());
		t.setDaemon(true);
		return t;
	});

	private static final String[] RESOURCE_TERMS = new String[] {
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#Alt",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#Bag",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#List",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#ObjectProperty",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#PlainLiteral",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#Property",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#Seq",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#Statement",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#XMLLiteral",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#nil",
			"http://www.w3.org/2000/01/rdf-schema#Class",
			"http://www.w3.org/2000/01/rdf-schema#Container",
			"http://www.w3.org/2000/01/rdf-schema#ContainerMembershipProperty",
			"http://www.w3.org/2000/01/rdf-schema#Datatype",
			"http://www.w3.org/2000/01/rdf-schema#Literal",
			"http://www.w3.org/2000/01/rdf-schema#Resource",
			"http://www.w3.org/2001/XMLSchema#NCName",
			"http://www.w3.org/2001/XMLSchema#NMTOKEN",
			"http://www.w3.org/2001/XMLSchema#Name",
			"http://www.w3.org/2001/XMLSchema#anyURI",
			"http://www.w3.org/2001/XMLSchema#base64Binary",
			"http://www.w3.org/2001/XMLSchema#boolean",
			"http://www.w3.org/2001/XMLSchema#byte",
			"http://www.w3.org/2001/XMLSchema#date",
			"http://www.w3.org/2001/XMLSchema#dateTime",
			"http://www.w3.org/2001/XMLSchema#dateTimeStamp",
			"http://www.w3.org/2001/XMLSchema#decimal",
			"http://www.w3.org/2001/XMLSchema#double",
			"http://www.w3.org/2001/XMLSchema#float",
			"http://www.w3.org/2001/XMLSchema#hexBinary",
			"http://www.w3.org/2001/XMLSchema#int",
			"http://www.w3.org/2001/XMLSchema#integer",
			"http://www.w3.org/2001/XMLSchema#language",
			"http://www.w3.org/2001/XMLSchema#long",
			"http://www.w3.org/2001/XMLSchema#negativeInteger",
			"http://www.w3.org/2001/XMLSchema#nonNegativeInteger",
			"http://www.w3.org/2001/XMLSchema#nonPositiveInteger",
			"http://www.w3.org/2001/XMLSchema#normalizedString",
			"http://www.w3.org/2001/XMLSchema#positiveInteger",
			"http://www.w3.org/2001/XMLSchema#short",
			"http://www.w3.org/2001/XMLSchema#string",
			"http://www.w3.org/2001/XMLSchema#token",
			"http://www.w3.org/2001/XMLSchema#unsignedByte",
			"http://www.w3.org/2001/XMLSchema#unsignedInt",
			"http://www.w3.org/2001/XMLSchema#unsignedLong",
			"http://www.w3.org/2001/XMLSchema#unsignedShort",
			"http://www.w3.org/2002/07/owl#AllDifferent",
			"http://www.w3.org/2002/07/owl#AllDisjointClasses",
			"http://www.w3.org/2002/07/owl#AllDisjointProperties",
			"http://www.w3.org/2002/07/owl#Annotation",
			"http://www.w3.org/2002/07/owl#AnnotationProperty",
			"http://www.w3.org/2002/07/owl#AsymmetricProperty",
			"http://www.w3.org/2002/07/owl#Axiom",
			"http://www.w3.org/2002/07/owl#Class",
			"http://www.w3.org/2002/07/owl#DataRange",
			"http://www.w3.org/2002/07/owl#DatatypeProperty",
			"http://www.w3.org/2002/07/owl#DeprecatedClass",
			"http://www.w3.org/2002/07/owl#DeprecatedProperty",
			"http://www.w3.org/2002/07/owl#FunctionalProperty",
			"http://www.w3.org/2002/07/owl#InverseFunctionalProperty",
			"http://www.w3.org/2002/07/owl#IrreflexiveProperty",
			"http://www.w3.org/2002/07/owl#NamedIndividual",
			"http://www.w3.org/2002/07/owl#NegativePropertyAssertion",
			"http://www.w3.org/2002/07/owl#Nothing",
			"http://www.w3.org/2002/07/owl#ObjectProperty",
			"http://www.w3.org/2002/07/owl#Ontology",
			"http://www.w3.org/2002/07/owl#OntologyProperty",
			"http://www.w3.org/2002/07/owl#ReflexiveProperty",
			"http://www.w3.org/2002/07/owl#Restriction",
			"http://www.w3.org/2002/07/owl#SymmetricProperty",
			"http://www.w3.org/2002/07/owl#Thing",
			"http://www.w3.org/2002/07/owl#TransitiveProperty",
			"http://www.w3.org/2002/07/owl#distinctmembers",
			"http://www.w3.org/2002/07/owl#rational",
			"http://www.w3.org/2002/07/owl#real"
	};

	private static final String[] PROPERTY_TERMS = new String[] {
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#_1",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#first",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#langRange",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#object",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#predicate",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#rest",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#subject",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#type",
			"http://www.w3.org/1999/02/22-rdf-syntax-ns#value",
			"http://www.w3.org/2000/01/rdf-schema#comment",
			"http://www.w3.org/2000/01/rdf-schema#domain",
			"http://www.w3.org/2000/01/rdf-schema#isDefinedBy",
			"http://www.w3.org/2000/01/rdf-schema#label",
			"http://www.w3.org/2000/01/rdf-schema#member",
			"http://www.w3.org/2000/01/rdf-schema#range",
			"http://www.w3.org/2000/01/rdf-schema#seeAlso",
			"http://www.w3.org/2000/01/rdf-schema#subClassOf",
			"http://www.w3.org/2000/01/rdf-schema#subPropertyOf",
			"http://www.w3.org/2001/XMLSchema#length",
			"http://www.w3.org/2001/XMLSchema#maxExclusive",
			"http://www.w3.org/2001/XMLSchema#maxInclusive",
			"http://www.w3.org/2001/XMLSchema#maxLength",
			"http://www.w3.org/2001/XMLSchema#minExclusive",
			"http://www.w3.org/2001/XMLSchema#minInclusive",
			"http://www.w3.org/2001/XMLSchema#minLength",
			"http://www.w3.org/2001/XMLSchema#pattern",
			"http://www.w3.org/2002/07/owl#allValuesFrom",
			"http://www.w3.org/2002/07/owl#annotatedProperty",
			"http://www.w3.org/2002/07/owl#annotatedSource",
			"http://www.w3.org/2002/07/owl#annotatedTarget",
			"http://www.w3.org/2002/07/owl#assertionProperty",
			"http://www.w3.org/2002/07/owl#backwardCompatibleWith",
			"http://www.w3.org/2002/07/owl#bottomDataProperty",
			"http://www.w3.org/2002/07/owl#bottomObjectProperty",
			"http://www.w3.org/2002/07/owl#cardinality",
			"http://www.w3.org/2002/07/owl#complementOf",
			"http://www.w3.org/2002/07/owl#datatypeComplementOf",
			"http://www.w3.org/2002/07/owl#deprecated",
			"http://www.w3.org/2002/07/owl#differentFrom",
			"http://www.w3.org/2002/07/owl#disjointUnionOf",
			"http://www.w3.org/2002/07/owl#disjointWith",
			"http://www.w3.org/2002/07/owl#distinctMembers",
			"http://www.w3.org/2002/07/owl#equivalentClass",
			"http://www.w3.org/2002/07/owl#equivalentProperty",
			"http://www.w3.org/2002/07/owl#hasKey",
			"http://www.w3.org/2002/07/owl#hasSelf",
			"http://www.w3.org/2002/07/owl#hasValue",
			"http://www.w3.org/2002/07/owl#imports",
			"http://www.w3.org/2002/07/owl#incompatibleWith",
			"http://www.w3.org/2002/07/owl#intersectionOf",
			"http://www.w3.org/2002/07/owl#inverseOf",
			"http://www.w3.org/2002/07/owl#maxCardinality",
			"http://www.w3.org/2002/07/owl#maxQualifiedCardinality",
			"http://www.w3.org/2002/07/owl#members",
			"http://www.w3.org/2002/07/owl#minCardinality",
			"http://www.w3.org/2002/07/owl#minQualifiedCardinality",
			"http://www.w3.org/2002/07/owl#onClass",
			"http://www.w3.org/2002/07/owl#onDataRange",
			"http://www.w3.org/2002/07/owl#onDatatype",
			"http://www.w3.org/2002/07/owl#onProperties",
			"http://www.w3.org/2002/07/owl#onProperty",
			"http://www.w3.org/2002/07/owl#oneOf",
			"http://www.w3.org/2002/07/owl#priorVersion",
			"http://www.w3.org/2002/07/owl#propertyChainAxiom",
			"http://www.w3.org/2002/07/owl#propertyDisjointWith",
			"http://www.w3.org/2002/07/owl#qualifiedCardinality",
			"http://www.w3.org/2002/07/owl#sameAs",
			"http://www.w3.org/2002/07/owl#someValuesFrom",
			"http://www.w3.org/2002/07/owl#sourceIndividual",
			"http://www.w3.org/2002/07/owl#targetIndividual",
			"http://www.w3.org/2002/07/owl#targetValue",
			"http://www.w3.org/2002/07/owl#topDataProperty",
			"http://www.w3.org/2002/07/owl#topObjectProperty",
			"http://www.w3.org/2002/07/owl#unionOf",
			"http://www.w3.org/2002/07/owl#versionIRI",
			"http://www.w3.org/2002/07/owl#versionInfo",
			"http://www.w3.org/2002/07/owl#withRestrictions"
	};

	@Override
	public Collection<Message> create(OntologyCompiler compiler, Section<OntologyMarkup> section) {
		registerBaseTerminology(compiler, section);

		handleImports(compiler, DefaultMarkupType.getAnnotationContentSections(section, OntologyMarkup.ANNOTATION_IMPORT), false);
		handleImports(compiler, DefaultMarkupType.getAnnotationContentSections(section, OntologyMarkup.ANNOTATION_SILENT_IMPORT), true);

		return Messages.noMessage();
	}

	private void registerBaseTerminology(OntologyCompiler compiler, Section<OntologyMarkup> section) {
		compiler.getRdf2GoCore()
				.addNamespaces(new SimpleNamespace("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#"),
						new SimpleNamespace("rdfs", "http://www.w3.org/2000/01/rdf-schema#"),
						new SimpleNamespace("xsd", "http://www.w3.org/2001/XMLSchema#"),
						new SimpleNamespace("owl", "http://www.w3.org/2002/07/owl#"),
						new SimpleNamespace("d3web", "http://www.d3web.de/"),
						new SimpleNamespace("skos", "http://www.w3.org/2004/02/skos/core#"));
		for (String resourceTerm : RESOURCE_TERMS) {
			registerTerm(compiler, compiler.getRdf2GoCore(), section, resourceTerm, Resource.class);
		}

		for (String resourceTerm : PROPERTY_TERMS) {
			registerTerm(compiler, compiler.getRdf2GoCore(), section, resourceTerm, Property.class);
		}
	}

	private void handleImports(OntologyCompiler compiler, List<Section<? extends AnnotationContentType>> annotationContentSections, boolean silent) {
		for (Section<? extends AnnotationContentType> annotationContentSection : annotationContentSections) {
			String importString = Strings.trimQuotes(annotationContentSection.getText());
			URL url = null;
			try {
				url = new URL(importString);
			}
			catch (Exception ignore) {
				// we will know when url == null...
			}
			if (url == null) {
				importAttachment(compiler, annotationContentSection, importString, silent);
			}
			else {
				String attachmentName = cacheOntology(compiler, annotationContentSection, url, importString);
				// without attachment, caching has already stored the error
				if (attachmentName != null) {
					importAttachment(compiler, annotationContentSection, attachmentName, silent);
				}
			}
		}
	}

	private String cacheOntology(OntologyCompiler compiler, Section<? extends AnnotationContentType> section, URL url, String importString) {
		String attachmentName = importString.replaceAll("^https?://", "").replaceAll("\\W", "-").replaceAll("-$", "");

		WikiAttachment attachment = null;
		try {
			Collection<WikiAttachment> attachments = KnowWEUtils.getAttachments(section.getEnvironment(), section.getTitle(), attachmentName + ".*");
			if (!attachments.isEmpty()) {
				attachment = attachments.iterator().next();
				attachmentName = attachment.getFileName();
			}
		}
		catch (IOException e) {
			Messages.storeMessage(compiler, section, this.getClass(), Messages.error("Error while retrieving attachment '"
					+ importString + "': " + e.getMessage()));
			return null;
		}
		if (attachment == null) {
			WikiConnector wc = section.getEnvironment().getWikiConnector();
			Path download = null;
			try {
				// The download runs on the compile thread, so it must not wait for the server without limit. And it goes
				// into a temporary file first: storing an attachment blocks all other attachment writes of the wiki, so
				// the stored stream must be a local one, not the one of a (possibly slow) server.
				download = Files.createTempFile("ontology-import-", ".tmp");
				String location = download(url, download);
				// first try to use the Content-Location field, i.e. support content negotiation,
				// if content-location is not defined, we probably access a file directly...
				String fileName = location != null ? location : new File(importString).getName();
				attachmentName = attachmentName + getExtension(fileName);
				try (InputStream stream = Files.newInputStream(download)) {
					wc.storeAttachment(section.getTitle(), attachmentName, "SYSTEM", stream);
				}
			}
			catch (Exception e) {
				Messages.storeMessage(compiler, section, this.getClass(), Messages.error("Unable to cache ontology file from '"
						+ importString + "': " + e.getMessage()));
				return null;
			}
			finally {
				deleteQuietly(download);
			}
		}
		return attachmentName;
	}

	/**
	 * Downloads the content of the specified URL into the specified file, with connect and read timeouts and a time
	 * limit for the whole download, so an unresponsive or a slowly sending server results in an exception instead of
	 * blocking the calling thread forever.
	 *
	 * @return the Content-Location of the response, null if the server sent none
	 */
	@Nullable
	private static String download(URL url, Path target) throws IOException {
		if (!(url.openConnection() instanceof HttpURLConnection connection)) {
			throw new IOException("only http and https URLs are supported");
		}
		connection.setConnectTimeout(connectTimeoutMillis);
		connection.setReadTimeout(readTimeoutMillis);
		try (InputStream stream = new TimeLimitedInputStream(connection.getInputStream(), downloadTimeLimitMillis, "Downloading " + url)) {
			Files.copy(stream, target, StandardCopyOption.REPLACE_EXISTING);
			// header names are case-insensitive, unlike the keys of getHeaderFields()
			return connection.getHeaderField("Content-Location");
		}
		finally {
			connection.disconnect();
		}
	}

	private static void deleteQuietly(@Nullable Path file) {
		if (file == null) return;
		try {
			Files.deleteIfExists(file);
		}
		catch (IOException e) {
			LOGGER.warn("Unable to delete temporary file {}", file, e);
		}
	}

	/**
	 * Sets the connect and read timeouts for downloading ontologies imported from a URL. For tests, which cannot wait
	 * for the default timeouts.
	 */
	static void setDownloadTimeouts(int connectTimeoutMillis, int readTimeoutMillis) {
		setDownloadTimeouts(connectTimeoutMillis, readTimeoutMillis, TimeLimitedInputStream.DOWNLOAD_TIME_LIMIT_MILLIS);
	}

	/**
	 * Sets the connect and read timeouts and the time limit for the whole download of ontologies imported from a URL.
	 * For tests, which cannot wait for the defaults.
	 */
	static void setDownloadTimeouts(int connectTimeoutMillis, int readTimeoutMillis, long downloadTimeLimitMillis) {
		InitTerminologyHandler.connectTimeoutMillis = connectTimeoutMillis;
		InitTerminologyHandler.readTimeoutMillis = readTimeoutMillis;
		InitTerminologyHandler.downloadTimeLimitMillis = downloadTimeLimitMillis;
	}

	@NotNull
	private String getExtension(String fileName) {
		return fileName.substring(Math.max(0, fileName.lastIndexOf(".")));
	}

	private void importAttachment(OntologyCompiler compiler, Section<? extends AnnotationContentType> section, String attachmentFile, boolean silent) {
		long start = System.currentTimeMillis();
		Section<AttachmentType> importSection = Sections.successor(section, AttachmentType.class);
		String path = createPath(section, attachmentFile);
		WikiAttachment attachment;
		try {
			attachment = section.getEnvironment().getWikiConnector().getAttachment(path);
		}
		catch (IOException e) {
			Messages.storeMessage(compiler, section, this.getClass(), Messages.error("Error while retrieving attachment '"
					+ attachmentFile + "': " + e.getMessage()));
			return;
		}
		Rdf2GoCore core = compiler.getRdf2GoCore();
		if (core == null) {
			Messages.storeMessage(compiler, section, this.getClass(), Messages.error("No ontology repository found '"
					+ section.getText() + "'"));
			return;
		}
		if (attachment == null) {
			Messages.storeMessage(compiler, section, this.getClass(), Messages.error("Attachment '"
					+ section.getText().trim() + "' not found"));
			return;
		}

		String fileName = attachment.getFileName();
		RDFFormat syntax = Rdf2GoUtils.syntaxForFileName(fileName);
		Future<?> mainReadFuture = executorService.submit(() -> readFrom(compiler, section, core, attachment, syntax));
		if (!silent) {
			// register the terminology of the import, found once per attachment version and cached
			TermCache terms = getImportedTerms(compiler, section, attachment, syntax);
			registerTerminology(compiler, terms, importSection);
		}
		try {
			mainReadFuture.get();
		}
		catch (InterruptedException | ExecutionException e) {
			handleException(compiler, section, attachment.getPath(), e);
		}
		long duration = System.currentTimeMillis() - start;
		if (duration > TimeUnit.SECONDS.toMillis(1)) {
			LOGGER.info("Loaded ontology from attachment " + path + " in " + duration + "ms");
		}
	}

	/**
	 * Returns the terms defined by the given attachment. They are found once per attachment version: the attachment is
	 * read into a separate in-memory core with rdfs reasoning, which is needed for the queries, and the core is closed
	 * right afterwards. Only the terms and the namespaces are cached, a core per import would stay in the heap for
	 * nothing.
	 */
	private TermCache getImportedTerms(OntologyCompiler compiler, Section<? extends AnnotationContentType> section, WikiAttachment attachment, RDFFormat syntax) {
		TermCache cache;
		String key = attachment.getPath() + "_" + attachment.getDate();
		synchronized (importCache) {
			cache = importCache.computeIfAbsent(key, k -> {
				Rdf2GoCore dummy = new Rdf2GoCore(compiler.getEnvironment(), compiler.getName() + "-InitTerminology", null, RepositoryConfigs.find(TERMINOLOGY_CONFIG));
				try {
					readFrom(compiler, section, dummy, attachment, syntax);
					return new TermCache(queryTerms(dummy), new LinkedHashMap<>(dummy.getNamespacesMap()),
							attachment.getPath(), attachment.getDate());
				}
				finally {
					dummy.close();
				}
			});
			cache.referencingSections.add(section.getID());
			importCache.values()
					.removeIf(rCache -> noLongerReferenced(compiler, rCache) || attachmentOutDated(compiler, rCache));
		}
		return cache;
	}

	private boolean attachmentOutDated(OntologyCompiler compiler, TermCache rCache) {
		try {
			WikiAttachment rAttachment = compiler.getEnvironment().getWikiConnector().getAttachment(rCache.annotationPath);
			// remove if attachment no longer exists
			if (rAttachment == null) {
				return true;
			}
			// or date has changed
			else if (!rAttachment.getDate().equals(rCache.lastModified)) {
				return true;
			}
		}
		catch (IOException ignore) {
			// or exception occurs.
			return true;
		}
		return false;
	}

	private boolean noLongerReferenced(OntologyCompiler compiler, TermCache rCache) {
		Environment environment = compiler.getEnvironment();
		return rCache.referencingSections.stream().noneMatch(sectionId -> Sections.get(environment, sectionId) != null);
	}

	/**
	 * A term defined by an imported ontology: its uri and whether it is a resource or a property.
	 */
	private record ImportedTerm(String uri, Class<? extends Resource> termClass) {
	}

	private static class TermCache {
		final Set<String> referencingSections = new HashSet<>();
		final List<ImportedTerm> terms;
		/** the namespaces of the import by their abbreviation, in the order of the core */
		final Map<String, String> namespaces;
		final String annotationPath;
		final Date lastModified;

		public TermCache(List<ImportedTerm> terms, Map<String, String> namespaces, String annotationPath, Date lastModified) {
			this.terms = terms;
			this.namespaces = namespaces;
			this.annotationPath = annotationPath;
			this.lastModified = lastModified;
		}
	}

	private void readFrom(OntologyCompiler compiler, Section<? extends AnnotationContentType> section, Rdf2GoCore core, WikiAttachment attachment, RDFFormat syntax) {
		try {
			// Copy attachment to byte array stream first, so we avoid IO errors in case the attachment
			// changes (e.g. through %%Attachment markup) during slow import to core
			ByteArrayInputStream copy;
			try (InputStream attachmentStream = attachment.getInputStream()) {
				copy = new ByteArrayInputStream(attachmentStream.readAllBytes());
			}
			core.readFrom(copy, syntax);
		}
		catch (IOException | RepositoryException | RDFParseException e) {
			handleException(compiler, section, attachment.getPath(), e);
		}
	}

	private void handleException(OntologyCompiler compiler, Section<? extends AnnotationContentType> section, String attachmentPath, Exception e) {
		LOGGER.error("Exception while importing ontology " + attachmentPath, e);
		Messages.storeMessage(compiler, section, this.getClass(), Messages.error("Error while importing ontology from '"
				+ attachmentPath + "': " + e.getMessage()));
	}

	private String createPath(Section<?> section, String attachment) {
		String fileName = attachment.trim();
		if (!fileName.contains("/")) {
			return section.getTitle() + "/" + fileName;
		}
		return fileName;
	}

	private void registerTerminology(OntologyCompiler compiler, TermCache terms, Section<?> section) {
		for (ImportedTerm term : terms.terms) {
			registerTerm(compiler, terms.namespaces, section, term.uri(), term.termClass());
		}
	}

	/**
	 * The terms defined in the given core: resources and classes, then properties.
	 */
	private List<ImportedTerm> queryTerms(Rdf2GoCore rdf2GoCore) {
		List<ImportedTerm> terms = new ArrayList<>();
		String query = "SELECT ?resource \n" +
				"WHERE {\n" +
				"\t{ ?resource rdf:type rdfs:Resource } \n" +
				"\t\tUNION { ?resource rdf:type rdfs:Class }\n" +
				"\t\tUNION { ?resource rdf:type owl:Class }\n" +
				"\tMINUS { ?resource rdf:type rdf:Property } .\n" +
				"\tFILTER (!isBlank(?resource)) .\n" +
				"}";
		collectQueryResult(rdf2GoCore, query, Resource.class, terms);

		query = "SELECT ?resource  WHERE {\n" +
				"\t{ ?resource rdf:type rdf:Property } \n" +
				"\t\tUNION { ?resource rdf:type owl:ObjectProperty }\n" +
				"\t\tUNION { ?resource rdf:type rdfs:subPropertyOf } .\n" +
				"\tFILTER (!isBlank(?resource)) .\n" +
				"}";
		query = Rdf2GoUtils.createSparqlString(rdf2GoCore, query);
		collectQueryResult(rdf2GoCore, query, Property.class, terms);
		return terms;
	}

	private void collectQueryResult(Rdf2GoCore core, String query, Class<? extends Resource> termClass, List<ImportedTerm> terms) {
		for (BindingSet row : core.sparqlSelect(query).getBindingSets()) {
			terms.add(new ImportedTerm(row.getValue("resource").stringValue(), termClass));
		}
	}

	public void registerQueryResult(OntologyCompiler compiler, Rdf2GoCore core, Section<?> section, String query, Class<? extends Resource> termClass) {
		for (BindingSet row : core.sparqlSelect(query).getBindingSets()) {
			String value = row.getValue("resource").stringValue();
			registerTerm(compiler, core, section, value, termClass);
		}
	}

	public void registerTerm(OntologyCompiler compiler, Rdf2GoCore core, Section<?> section, String uri, Class<?> termClass) {
		registerTerm(compiler, core.getNamespacesMap(), section, uri, termClass);
	}

	private void registerTerm(OntologyCompiler compiler, Map<String, String> namespaces, Section<?> section, String uri, Class<?> termClass) {
		String abbreviation = null;
		String resource = null;
		for (Map.Entry<String, String> entry : namespaces.entrySet()) {
			if (Strings.isBlank(entry.getKey())) continue;
			if (uri.startsWith(entry.getValue())) {
				abbreviation = entry.getKey();
				resource = uri.substring(entry.getValue().length());
				break;
			}
		}
		if (abbreviation == null) {
			LOGGER.debug("No matching namespace found for URI '" + uri + "', skipping term registration.");
			return;
		}
		TerminologyManager terminologyManager = compiler.getTerminologyManager();
		Identifier abbrResourceIdentifier = new Identifier(abbreviation, resource);
		Identifier abbrIdentifier = new Identifier(abbreviation);
		// rdfs identifiers will be part in every import (because we use RDFS reasoning in the model)
		// so we skip the stuff that is already defined...
		if (!terminologyManager.isDefinedTerm(abbrIdentifier)) {
			terminologyManager.registerTermDefinition(compiler, section, AbbreviationDefinition.class, abbrIdentifier);
		}
		if (!terminologyManager.isDefinedTerm(abbrResourceIdentifier)) {
			terminologyManager.registerTermDefinition(compiler, section, termClass, abbrResourceIdentifier);
		}
	}

	@Override
	public void destroy(OntologyCompiler compiler, Section<OntologyMarkup> section) {
		// no need to remove something, we get a new TerminologyManager
		// anyway...
	}
}
