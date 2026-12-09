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
package de.knowwe.core.compile;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.apache.commons.lang3.ClassUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.strings.Identifier;
import com.denkbares.strings.NumberAwareComparator;
import com.denkbares.strings.Strings;
import de.knowwe.core.ArticleManager;
import de.knowwe.core.compile.packaging.PackageCompileType;
import de.knowwe.core.compile.packaging.PackageManager;
import de.knowwe.core.compile.terminology.TermCompiler;
import de.knowwe.core.kdom.Article;
import de.knowwe.core.kdom.Type;
import de.knowwe.core.kdom.objects.IncrementalTerm;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.report.CompilerMessage;
import de.knowwe.core.report.Messages;
import de.knowwe.core.user.UserContext;
import de.knowwe.core.utils.KnowWEUtils;

import static de.knowwe.core.kdom.parsing.Sections.$;

/**
 * Utility methods needed while compiling.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 17.11.2013
 */
public class Compilers {
	private static final Logger LOGGER = LoggerFactory.getLogger(Compilers.class);

	private static final String DEFAULT_COMPILERS = "default-compilers";

	/**
	 * Null safe comparator for compilers.
	 * For {@link NamedCompiler}s, name will be used.
	 * For {@link PackageCompiler}
	 */
	public static final Comparator<Compiler> COMPARATOR = Comparator.nullsFirst(Comparator.comparing(Compilers::getCompilerName));

	/**
	 * Compiles the given {@link Section} for the given {@link Compiler} (by calling the {@link CompileScript}s of the
	 * {@link Compiler} for the {@link Type} of the {@link Section} and applying them to the {@link Section}).
	 *
	 * @created 07.01.2014
	 */
	public static <C extends Compiler, T extends Type> void compile(C compiler, Section<T> section) {

		ScriptManager<C> scriptManager = CompilerManager.getScriptManager(compiler);
		Map<Priority, List<CompileScript<C, T>>> scripts = scriptManager.getScripts(section.get());
		for (List<CompileScript<C, T>> scriptList : scripts.values()) {
			for (CompileScript<C, T> compileScript : scriptList) {
				try {
					compileScript.compile(compiler, section);
				}
				catch (CompilerMessage cm) {
					Messages.storeMessages(compiler, section, compileScript.getClass(),
							cm.getMessages());
				}
			}
		}
	}

	/**
	 * Destroys the given {@link Section} for the given {@link Compiler} (by calling the {@link CompileScript}s of the
	 * {@link Compiler} for the {@link Type} of the {@link Section} and applying them to the {@link Section}).
	 *
	 * @created 07.01.2014
	 */
	@SuppressWarnings("unchecked")
	public static <C extends Compiler, T extends Type> void destroy(C compiler, Section<T> section) {

		ScriptManager<C> scriptManager = CompilerManager.getScriptManager(compiler);
		Map<Priority, List<CompileScript<C, T>>> scripts = scriptManager.getScripts(section.get());
		for (List<CompileScript<C, T>> scriptList : scripts.values()) {
			for (CompileScript<C, T> compileScript : scriptList) {
				if (!(compileScript instanceof DestroyScript)) continue;
				try {
					((DestroyScript<C, T>) compileScript).destroy(compiler, section);
				}
				catch (Exception e) {
					String msg = "Unexpected internal exception while destroying with script "
								 + section;
					LOGGER.error(msg, e);
				}
			}
		}
	}

	/**
	 * Returns the first {@link PackageCompiler} of the given compiler class, that compiles a {@link Section} of the
	 * type {@link PackageCompileType} on the given article.
	 *
	 * @param master        the master article for which we want the {@link Compiler}
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return the first {@link Compiler} that compiles the given section.
	 * @created 15.11.2013
	 */
	@Deprecated
	public static <C extends PackageCompiler> C getCompiler(Article master, Class<C> compilerClass) {
		Collection<C> compilers = getCompilers(master.getArticleManager(), compilerClass);
		for (C compiler : compilers) {
			if (compiler.getCompileSection().getArticle().equals(master)) {
				return compiler;
			}
		}
		return null;
	}

	/**
	 * Returns the first {@link Compiler} of all compilers that compiles  the packages of the given section, that is of
	 * the specified compiler class, or which extends or implements the specified compiler class. If no such compiler
	 * exists, null is returned.
	 *
	 * @param section       the section for which we want the {@link Compiler}s
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return the first {@link Compiler} that compiles the given section or null, if the section is not compiled by a
	 * compiler with the given class
	 * @created 15.11.2013
	 */
	@Nullable
	public static <C extends Compiler> C getCompiler(@NotNull Section<?> section, Class<C> compilerClass) {
		Collection<C> compilers = getCompilers(null, section, compilerClass);
		if (compilers.isEmpty()) {
			return null;
		}
		else {
			return compilers.iterator().next();
		}
	}

	/**
	 * Returns the first {@link Compiler} of a given ArticleManager and compiler class.
	 *
	 * @param manager       the {@link ArticleManager} for which we want the {@link Compiler}s
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return the first {@link Compiler}s of a given ArticleManager and Class.
	 * @created 15.11.2013
	 */
	@Nullable
	public static <C extends Compiler> C getCompiler(ArticleManager manager, Class<C> compilerClass) {
		Collection<C> compilers = getCompilers(null, manager, compilerClass, true);
		if (compilers.isEmpty()) {
			return null;
		}
		else {
			return compilers.iterator().next();
		}
	}

	/**
	 * Returns the first {@link Compiler} of a given ArticleManager and compiler class with the given name.
	 *
	 * @param manager       the {@link ArticleManager} for which we want the {@link Compiler}s
	 * @param compilerName  the name of the compiler
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return the first {@link Compiler}s of a given ArticleManager and Class.
	 * @created 15.11.2013
	 */
	@Nullable
	public static <C extends Compiler> C getCompiler(ArticleManager manager, String compilerName, Class<C> compilerClass) {
		return getCompilers(null, manager, compilerClass, false).stream()
				.filter(c -> getCompilerName(c).equals(compilerName))
				.findFirst()
				.orElse(null);
	}

	@NotNull
	public static DefaultGlobalCompiler getGlobalCompiler(Section<?> section) {
		return getGlobalCompiler(KnowWEUtils.getArticleManager(section));
	}

	@NotNull
	public static DefaultGlobalCompiler getGlobalCompiler(ArticleManager manager) {
		for (Compiler compiler : manager.getCompilerManager().getCompilers()) {
			if (compiler.getClass() == DefaultGlobalCompiler.class) {
				return (DefaultGlobalCompiler) compiler;
			}
		}
		throw new IllegalStateException("Invalid state: no global compiler");
	}

	@NotNull
	public static PackageRegistrationCompiler getPackageRegistrationCompiler(Section<?> section) {
		return getPackageRegistrationCompiler(KnowWEUtils.getArticleManager(section));
	}

	@NotNull
	public static PackageRegistrationCompiler getPackageRegistrationCompiler(ArticleManager manager) {
		for (Compiler compiler : manager.getCompilerManager().getCompilers()) {
			if (compiler.getClass() == PackageRegistrationCompiler.class) {
				return (PackageRegistrationCompiler) compiler;
			}
		}
		throw new IllegalStateException("invalid state: no package registration compiler");
	}

	@NotNull
	public static PackageUnregistrationCompiler getPackageUnregistrationCompiler(Section<?> section) {
		return getPackageUnregistrationCompiler(KnowWEUtils.getArticleManager(section));
	}

	@NotNull
	public static PackageUnregistrationCompiler getPackageUnregistrationCompiler(ArticleManager manager) {
		for (Compiler compiler : manager.getCompilerManager().getCompilers()) {
			if (compiler.getClass() == PackageUnregistrationCompiler.class) {
				return (PackageUnregistrationCompiler) compiler;
			}
		}
		throw new IllegalStateException("invalid state: no package unregistration compiler");
	}

	/**
	 * Returns a {@link Compiler} that compiles the packages of the given section, and is an instance of the given
	 * compiler class. If no such compiler exists, null is returned.
	 * <br>
	 * If multiple compilers exist, we check the given user context, if one of the compilers was marked as the default
	 * compiler using @link {@link #markAsDefaultCompiler(UserContext, Compiler)}
	 *
	 * @param context       the user context for this call
	 * @param section       the section for which we want the {@link Compiler}s
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return all {@link Compiler}s compiling the given section
	 * @created 15.11.2013
	 */
	@Nullable
	public static <C extends Compiler> C getCompiler(UserContext context, @NotNull Section<?> section, Class<C> compilerClass) {
		if (context == null) return getCompiler(section, compilerClass);

		Collection<C> compilers = getCompilers(context, section, compilerClass);
		if (compilers.isEmpty()) return null;
		return compilers.iterator().next();
	}

	/**
	 * Mark the given compiler as the default compiler for the given user context, for cases where multiple compilers
	 * are present and we need to select one.
	 *
	 * @param context  the user context where the compiler should be marked as the default
	 * @param compiler the compiler to mark as the default
	 */
	public static void markAsDefaultCompiler(@NotNull UserContext context, @NotNull Compiler compiler) {
		String compilerName = getCompilerName(compiler);
		Set<Class<? extends Compiler>> compilerClasses = new HashSet<>();
		compilerClasses.add(compiler.getClass());
		addCompilerClasses(compilerClasses, ClassUtils.getAllInterfaces(compiler.getClass()));
		addCompilerClasses(compilerClasses, ClassUtils.getAllSuperclasses(compiler.getClass()));
		for (Class<? extends Compiler> compilerClass : compilerClasses) {
			List<String> defaultCompilers = getDefaultCompilers(context, compilerClass);
			defaultCompilers.remove(compilerName); // remove if already present
			defaultCompilers.add(0, compilerName); // add at first place
		}
	}

	private static void addCompilerClasses(Set<Class<? extends Compiler>> allClasses, List<Class<?>> classesToAdd) {
		//noinspection unchecked
		classesToAdd.stream()
				.filter(Compiler.class::isAssignableFrom)
				.map(c -> (Class<? extends Compiler>) c)
				.forEach(allClasses::add);
	}

	/**
	 * Marks the given grouping compiler and all its children compilers as default compilers for
	 * the given user.
	 *
	 * @param context  the user context
	 * @param compiler the grouping compiler to mark it and its children compilers as default
	 */
	public static void markSelfAndChildrenCompilersAsDefault(@NotNull UserContext context, @NotNull GroupingCompiler compiler) {
		compiler.getChildCompilers().forEach(c -> Compilers.markAsDefaultCompiler(context, c));
		Compilers.markAsDefaultCompiler(context, compiler);
	}

	@NotNull
	private static List<String> getDefaultCompilers(@NotNull UserContext context, @NotNull Class<? extends Compiler> compilerClass) {
		return getDefaultCompilers(context, compilerClass, false);
	}

	@NotNull
	private static List<String> getDefaultCompilers(@NotNull UserContext context, @NotNull Class<? extends Compiler> compilerClass, boolean doCleanup) {
		if (context.getSession() == null) {
			// hotfix for NPE
			return Collections.emptyList();
		}

		//noinspection unchecked
		Map<Class<?>, List<String>> defaultCompilerNamesMap = (Map<Class<?>, List<String>>) context.getSession()
				.getAttribute(DEFAULT_COMPILERS);
		if (defaultCompilerNamesMap == null) {
			defaultCompilerNamesMap = new ConcurrentHashMap<>();
			context.getSession().setAttribute(DEFAULT_COMPILERS, defaultCompilerNamesMap);
		}

		List<String> defaultCompilerNamesOfClass = defaultCompilerNamesMap.computeIfAbsent(compilerClass, s -> new ArrayList<>());
		if (defaultCompilerNamesOfClass.isEmpty()) {
			getFallbackDefaultCompiler(context, compilerClass).ifPresent(defaultCompilerNamesOfClass::add);
		}
		else if (doCleanup) {
			Set<String> validCompilerNamesForClass = getCompilers(context.getArticleManager(), compilerClass).stream()
					.map(Compilers::getCompilerName)
					.collect(Collectors.toSet());
			defaultCompilerNamesOfClass.removeIf(c -> !validCompilerNamesForClass.contains(c));
		}
		return defaultCompilerNamesOfClass;
	}

	/**
	 * Returns if a compiler is the default compiler for its compiler class in the specific user context
	 *
	 * @param context  the user context
	 * @param compiler the compiler to check if it's the default compiler
	 * @return true, if it is the default compiler for the user context or none default is set, otherwise false
	 */
	public static boolean isDefaultCompiler(@NotNull UserContext context, @NotNull Compiler compiler) {
		List<String> defaultCompilers = getDefaultCompilers(context, compiler.getClass());

		// if no compiler is set and we also don't find a fallback, every compiler is the default compiler per definition
		if (defaultCompilers.isEmpty()) return true;

		// of course, if the name matches, we have a default compiler
		String compilerName = getCompilerName(compiler);
		if (defaultCompilers.get(0).equals(compilerName)) return true;

		// try again with cleaned up version... if empty, we also have the default compiler
		defaultCompilers = getDefaultCompilers(context, compiler.getClass(), true);
		return defaultCompilers.isEmpty();
	}

	/**
	 * Gets the fallback default compiler. It takes all compilers with the given type, sort them by their name and
	 * takes the first one. If some of the compilers are grouped into a grouped compiler, they also get priority over
	 * the ones that are not.
	 * This should only be used when no default compiler is set (e.g. after a server restart)
	 *
	 * @param context       the user context
	 * @param compilerClass the tye of the compiler we want to get the fallback for
	 * @return the fallback compiler with the specific type
	 */
	private static Optional<String> getFallbackDefaultCompiler(@NotNull UserContext context, @NotNull Class<? extends Compiler> compilerClass) {
		Set<Compiler> childCompilers = Compilers.getCompilers(context.getArticleManager(), GroupingCompiler.class)
				.stream()
				.flatMap(c -> c.getChildCompilers().stream())
				.collect(Collectors.toSet());
		return Compilers.getCompilers(context.getArticleManager(), compilerClass)
				.stream()
				.sorted((Comparator<Compiler>) (c1, c2) -> {
					if (childCompilers.contains(c1) && !childCompilers.contains(c2)) {
						return -1;
					}
					else if (!childCompilers.contains(c1) && childCompilers.contains(c2)) {
						return 1;
					}
					return NumberAwareComparator.CASE_INSENSITIVE
							.compare(Compilers.getCompilerName(c1), Compilers.getCompilerName(c2));
				})
				.map(Compilers::getCompilerName)
				.findFirst();
	}

	/**
	 * Provides a name for the given compiler
	 *
	 * @param compiler the compiler to get a name for
	 * @return the name of the given compiler
	 */
	@NotNull
	public static String getCompilerName(@Nullable Compiler compiler) {
		if (compiler instanceof NamedCompiler) {
			return ((NamedCompiler) compiler).getName();
		}
		else if (compiler == null) {
			return "null";
		}
		else {
			return compiler.getClass().getSimpleName();
		}
	}

	/**
	 * Returns the name of the compiler without the prefix and suffix shared by the names of all compilers of the same
	 * class (e.g. "city" for "ssm-city", if the names of all these compilers start with "ssm-"), to list compilers
	 * concisely. See {@link #trimSharedAffixes(Collection)}.
	 *
	 * @param compiler the compiler to get the short name for
	 * @return the short name of the compiler
	 */
	@NotNull
	public static String getShortCompilerName(@Nullable Compiler compiler) {
		String name = getCompilerName(compiler);
		if (compiler == null || compiler.getCompilerManager() == null) return name;
		List<String> names = compiler.getCompilerManager().getCompilers().stream()
				.filter(other -> other.getClass() == compiler.getClass())
				.map(Compilers::getCompilerName)
				.toList();
		return trimSharedAffixes(names).getOrDefault(name, name);
	}

	/**
	 * Removes the prefix and the suffix shared by all the given names, e.g. "ssm-city", "ssm-ebike" become "city",
	 * "ebike". Only whole parts are removed: the prefix ends and the suffix starts with a character that is no letter or
	 * digit. The names stay unchanged if there are less than two different names or if a name would become blank.
	 *
	 * @param names the names to shorten
	 * @return the short name of each of the names, in the order of the names
	 */
	@NotNull
	public static Map<String, String> trimSharedAffixes(Collection<String> names) {
		List<String> distinct = new ArrayList<>(new LinkedHashSet<>(names));
		Map<String, String> result = new LinkedHashMap<>();
		distinct.forEach(name -> result.put(name, name));
		if (distinct.size() < 2) return result;

		String prefix = Strings.getSharedPrefix(distinct);
		int prefixLength = prefix.length();
		while (prefixLength > 0 && Character.isLetterOrDigit(prefix.charAt(prefixLength - 1))) prefixLength--;
		String suffix = Strings.getSharedSuffix(distinct);
		int suffixStart = 0;
		while (suffixStart < suffix.length() && Character.isLetterOrDigit(suffix.charAt(suffixStart))) suffixStart++;
		int suffixLength = suffix.length() - suffixStart;
		if (prefixLength == 0 && suffixLength == 0) return result;

		Map<String, String> trimmed = new LinkedHashMap<>();
		for (String name : distinct) {
			if (name.length() <= prefixLength + suffixLength) return result;
			String shortName = name.substring(prefixLength, name.length() - suffixLength);
			if (Strings.isBlank(shortName)) return result;
			trimmed.put(name, shortName);
		}
		return trimmed;
	}

	/**
	 * Returns all {@link Compiler}s with the given type that compile the packages of the given section.
	 *
	 * @param section       the section for which we want the {@link Compiler}s
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return all {@link Compiler}s compiling the given section
	 * @created 15.11.2013
	 */
	@NotNull
	public static <C extends Compiler> Collection<C> getCompilers(@NotNull Section<?> section, Class<C> compilerClass) {
		return getCompilers(null, section, compilerClass);
	}

	/**
	 * Returns all {@link Compiler}s with the given class that compile the given section. The returned list of compiler
	 * will be sorted according to the following priorities:
	 *
	 * <ul>
	 *     <li>If the given section is a successor of a compile section, the compiler(s) of the compile section will be
	 *     the first to be returned, as long as they match the desired compiler class.</li>
	 *     <li>If a UserContext is given and matching default compilers are specified for it, the default compiler(s)
	 *     will be the first ones returned</li>
	 *     <li>Otherwise or in case there are multiple compilers of the variants described above, the compilers are
	 *     sorted by name</li>
	 * </ul>
	 *
	 * @param context       the user context to get the default compilers
	 * @param section       the section for which we want the {@link Compiler}s
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return all {@link Compiler}s compiling the given section
	 * @created 15.11.2013
	 */
	@NotNull
	public static <C extends Compiler> Collection<C> getCompilers(@Nullable UserContext context, @NotNull Section<?> section, Class<C> compilerClass) {

		// GET ALL COMPILERS
		// temporary articles (preview) have no article manager of their own, use the one of the environment
		ArticleManager articleManager = KnowWEUtils.getArticleManager(section);
		List<Compiler> allCompilers = articleManager.getCompilerManager().getCompilers();

		// FILTER TO CORRECT TYPE
		List<C> compilers = new ArrayList<>();
		for (Compiler compiler : allCompilers) {
			if (compilerClass.isInstance(compiler) && compiler.isCompiling(section)) {
				compilers.add(compilerClass.cast(compiler));
			}
		}

		// SORTING
		if (context != null) {
			// sort by order of default compilers, as far as possible/available, otherwise, sort by name
			sortByDefaultCompilersAndName(compilers, context, compilerClass);
		}
		else {
			// make return value consistent, sort by name
			compilers.sort(Comparator.comparing(Compilers::getCompilerName, NumberAwareComparator.CASE_INSENSITIVE));
		}

		// if we have a section that is a successor of a compile type (e.g. %%Ontology or %%KnowledgeBase), then we sort
		// the compiler of that section to the start of the list, because very likely we want exactly that one
		// especially if we just want one compiler
		Section<PackageCompileType> compileSection = $(section).closest(PackageCompileType.class).getFirst();
		if (compileSection != null) {
			List<C> packageCompilers = new ArrayList<>();
			for (PackageCompiler c : compileSection.get().getPackageCompilers(compileSection)) {
				if (compilerClass.isInstance(c)) {
					packageCompilers.add((compilerClass.cast(c)));
				}
			}
			packageCompilers.sort(Comparator.comparing(Compilers::getCompilerName, NumberAwareComparator.CASE_INSENSITIVE));
			compilers.removeAll(packageCompilers);
			compilers.addAll(0, packageCompilers);
		}

		return compilers;
	}

	private static <C extends Compiler> void sortByDefaultCompilersAndName(List<C> compilers, @NotNull UserContext context, Class<C> compilerClass) {
		Map<String, Integer> compilerOrder = new HashMap<>();
		@NotNull List<String> defaultCompilers = getDefaultCompilers(context, compilerClass);
		for (int i = 0; i < defaultCompilers.size(); i++) {
			compilerOrder.put(defaultCompilers.get(i), i);
		}
		compilers.sort((o1, o2) -> {
			String n1 = getCompilerName(o1);
			String n2 = getCompilerName(o2);
			int compare = compilerOrder.getOrDefault(n1, Integer.MAX_VALUE)
					.compareTo(compilerOrder.getOrDefault(n2, Integer.MAX_VALUE));
			if (compare == 0) {
				compare = n1.compareTo(n2);
			}
			return compare;
		});
	}

	/**
	 * Returns all {@link Compiler}s with the given type that compile the packages of the given section and also have
	 * compile scripts attached to the type of the given section.
	 *
	 * @param section       the section for which we want the {@link Compiler}s
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return all {@link Compiler}s compiling the given section
	 * @created 15.11.2013
	 */
	@NotNull
	public static <C extends Compiler> Collection<C> getCompilersWithCompileScript(@NotNull Section<?> section, Class<C> compilerClass) {
		Collection<C> compilers = getCompilers(null, section, compilerClass);
		ArrayList<C> filteredCompilers = new ArrayList<>(compilers.size());
		for (C compiler : compilers) {
			if (!CompilerManager.getScriptManager(compiler).getScripts(section.get()).isEmpty()) {
				filteredCompilers.add(compiler);
			}
		}
		return filteredCompilers;
	}

	/**
	 * Returns all {@link Compiler}s of a given ArticleManager and class. If a context is given, the default compiler
	 * will be the first element in the returned list.
	 *
	 * @param context       the user context to get the default compilers
	 * @param manager       the {@link ArticleManager} for which we want the {@link Compiler}
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return all {@link AbstractPackageCompiler}s compiling the given section
	 * @created 15.11.2013
	 */
	@NotNull
	public static <C extends Compiler> List<C> getCompilers(UserContext context, ArticleManager manager, Class<C> compilerClass) {
		return getCompilers(context, manager, compilerClass, false);
	}

	/**
	 * Returns all {@link Compiler}s of a given ArticleManager and class.
	 *
	 * @param manager       the {@link ArticleManager} for which we want the {@link Compiler}
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return all {@link AbstractPackageCompiler}s compiling the given section
	 * @created 15.11.2013
	 */
	@NotNull
	public static <C extends Compiler> List<C> getCompilers(@NotNull ArticleManager manager, Class<C> compilerClass) {
		return getCompilers(null, manager, compilerClass, false);
	}

	/**
	 * Returns the {@link Compiler}s of the user's ArticleManager and the given class that the user may view, see
	 * {@link KnowWEUtils#canView(Compiler, UserContext)} — e.g. the variants the user may choose from. Counts as a read
	 * check for actions (see the enforcer rule in the parent pom of KnowWE): what is not returned is not visible.
	 *
	 * @param context       the user context to check the access rights for
	 * @param compilerClass the type of the {@link Compiler} we want
	 * @return the visible compilers of the given type
	 */
	@NotNull
	public static <C extends Compiler> List<C> getVisibleCompilers(@NotNull UserContext context, Class<C> compilerClass) {
		return getCompilers(context.getArticleManager(), compilerClass).stream()
				.filter(compiler -> KnowWEUtils.canView(compiler, context))
				.toList();
	}

	private static <C extends Compiler> List<C> getCompilers(@Nullable UserContext context, ArticleManager manager, Class<C> compilerClass, boolean firstOnly) {
		List<Compiler> allCompilers = manager.getCompilerManager().getCompilers();
		List<C> compilers = new ArrayList<>();
		for (Compiler compiler : allCompilers) {
			if (compilerClass.isInstance(compiler)) {
				compilers.add(compilerClass.cast(compiler));
				if (firstOnly) break;
			}
		}
		if (context != null) {
			sortByDefaultCompilersAndName(compilers, context, compilerClass);
		}
		return compilers;
	}

	/**
	 * @created 15.11.2013
	 * @deprecated Helper method while we transition to new compiler framework
	 */
	@Deprecated
	@NotNull
	public static Collection<Article> getCompilingArticleObjects(Section<?> section) {
		Collection<Article> articles = new ArrayList<>();
		ArticleManager articleManager = section.getArticleManager();
		if (articleManager == null) return Collections.emptyList();
		PackageManager packageManager = KnowWEUtils.getPackageManager(articleManager);
		Set<String> referringArticleTitles = packageManager.getCompilingArticles(section);
		for (String title : referringArticleTitles) {
			Article article = articleManager.getArticle(title);
			if (article == null) continue;
			articles.add(article);
		}
		return articles;
	}

	/**
	 * Returns all master articles that compile the given Section. If no master article compiles the Section, at least
	 * the article of the Section itself is returned, so the Collection always at least contains one article.
	 *
	 * @param section is the Section for which you want to know the compiling articles
	 * @return a non empty Collection of articles that compile the given Section
	 * @created 16.02.2012
	 * @deprecated Helper method while we transition to new compiler framework
	 */
	@Deprecated
	@NotNull
	public static Collection<Article> getCompilingArticles(Section<?> section) {
		Collection<Article> articles = getCompilingArticleObjects(section);
		if (articles.isEmpty()) articles.add(section.getArticle());
		return articles;
	}

	/**
	 * Returns the default {@link CompilerManager} of the given web.
	 *
	 * @param web the web we want the {@link CompilerManager} from
	 * @created 07.01.2014
	 */

	public static void destroyAndRecompileSubtree(IncrementalCompiler compiler, Section<?> section, Class<?>... scriptFilter) {
		if (!compiler.isIncrementalBuild()) return;
		Sections<?> destroyedSections = compiler.addSubtreeToDestroy(section, scriptFilter);
		destroyDependencies(compiler, destroyedSections, scriptFilter);
		if (Sections.isLive(section)) {
			// the sections that have not been removed from the wiki are also compiled again
			Sections<?> compiledSections = compiler.addSubtreeToCompile(section, scriptFilter);
			recompileDependencies(compiler, compiledSections, scriptFilter);
		}
	}

	public static void destroyAndRecompileRegistrations(IncrementalCompiler compiler, Identifier identifier, Class<?>... scriptFilter) {
		if (!compiler.isIncrementalBuild()) return;
		Sections.registrations((TermCompiler) compiler, identifier)
				.forEach(s -> destroyAndRecompileSection(compiler, s, scriptFilter));
	}

	public static void destroyAndRecompileReferences(IncrementalCompiler compiler, Identifier identifier, Class<?>... scriptFilter) {
		if (!compiler.isIncrementalBuild()) return;
		Sections.references((TermCompiler) compiler, identifier)
				.forEach(s -> destroyAndRecompileSection(compiler, s, scriptFilter));
	}

	public static void destroyAndRecompileSection(IncrementalCompiler compiler, Section<?> section, Class<?>... scriptFilter) {
		if (!compiler.isIncrementalBuild()) return;
		destroySection(compiler, section, scriptFilter);
		if (Sections.isLive(section)) {
			recompileSection(compiler, section, scriptFilter);
		}
	}

	public static void recompileRegistrations(IncrementalCompiler compiler, Identifier identifier, Class<?>... scriptFilter) {
		if (!compiler.isIncrementalBuild()) return;
		Sections.registrations((TermCompiler) compiler, identifier)
				.forEach(s -> recompileSection(compiler, s, scriptFilter));
	}

	public static void recompileReferences(IncrementalCompiler compiler, Identifier identifier, Class<?>... scriptFilter) {
		if (!compiler.isIncrementalBuild()) return;
		Sections.references((TermCompiler) compiler, identifier)
				.forEach(s -> recompileSection(compiler, s, scriptFilter));
	}

	public static void recompileSection(IncrementalCompiler compiler, Section<?> section, Class<?>... scriptFilter) {
		if (!compiler.isIncrementalBuild()) return;
		compiler.addSectionToCompile(section, scriptFilter);
		recompileDependencies(compiler, $(section), scriptFilter);
	}

	private static void recompileDependencies(IncrementalCompiler compiler, Sections<?> sections, Class<?>... scriptFilter) {
		sections.filter(IncrementalTerm.class)
				.flatMapTo(s -> s.get().getDependingSectionsToCompile(compiler, s))
				.forEach(section -> recompileDependency(compiler, section, scriptFilter));
	}

	private static void recompileDependency(IncrementalCompiler compiler, Section<?> section, Class<?>... scriptFilter) {
		if (Sections.isLive(section)) {
			if (compiler.addSectionToCompile(section, scriptFilter)) {
				recompileDependencies(compiler, $(section), scriptFilter);
			}
		}
	}

	private static void destroySection(IncrementalCompiler compiler, Section<?> section, Class<?>... scriptFilter) {
		compiler.addSectionToDestroy(section, scriptFilter);
		destroyDependencies(compiler, $(section), scriptFilter);
	}

	private static void destroyDependencies(IncrementalCompiler compiler, Sections<?> sections, Class<?>... scriptFilter) {
		sections.filter(IncrementalTerm.class)
				.flatMapTo(s -> s.get().getDependingSectionsToDestroy(compiler, s))
				.forEach(section -> destroyDependency(compiler, section, scriptFilter));
	}

	private static void destroyDependency(IncrementalCompiler compiler, Section<?> section, Class<?>... scriptFilter) {
		if (compiler.addSectionToDestroy(section, scriptFilter)) {
			destroyDependencies(compiler, $(section), scriptFilter);
		}
	}

	/**
	 * Waits for the CompilerManager to finish and handles the InterruptException by logging it.
	 *
	 * @param manager the manager for which you want to await termination
	 */
	public static void awaitTermination(CompilerManager manager) {
		try {
			manager.awaitTermination();
		}
		catch (InterruptedException e) {
			LOGGER.warn("Interrupted while waiting for compiler to finish", e);
		}
	}
}
