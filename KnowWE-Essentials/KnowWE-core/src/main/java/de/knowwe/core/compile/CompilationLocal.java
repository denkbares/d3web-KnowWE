/*
 * Copyright (C) 2020 denkbares GmbH, Germany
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

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.events.Event;
import com.denkbares.events.EventListener;
import com.denkbares.utils.Pair;
import com.denkbares.utils.Stopwatch;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.event.ArticleManagerCommitDoneEvent;

/**
 * A container for a variable that is only valid during one compilation cycle. The variable is discarded as soon as a
 * new compilations starts, so it will be retrieved and cached again as soon as it is first accessed in the new
 * compilation cycle.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 10.02.2020
 */
public final class CompilationLocal<E> {

	private final Supplier<E> supplier;
	private volatile E variable = null;
	/**
	 * The compilation local caches of one {@link CompilerManager}: per compiler of the manager, and for the manager
	 * itself. Owned by the manager, so the caches die with it.
	 */
	public static final class Cache {
		private final Map<Compiler, Map<Object, CompilationLocal<?>>> byCompiler = new ConcurrentHashMap<>();
		private final Map<Object, CompilationLocal<?>> byManager = new ConcurrentHashMap<>();

		/**
		 * Drops all cached values.
		 */
		public void clear() {
			byCompiler.clear();
			byManager.clear();
		}
	}

	private static Cache cache(@NotNull Compiler compiler) {
		CompilerManager compilerManager = compiler.getCompilerManager();
		if (compilerManager == null) {
			throw new IllegalStateException("Compiler " + compiler + " is not attached to a compiler manager, no cache available");
		}
		return compilerManager.getCompilationLocals();
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(CompilationLocal.class);

	/**
	 * Creates the listener that keeps the caches of the compiler managers of an environment up to date. The environment
	 * registers it at its event manager.
	 */
	@NotNull
	public static EventListener createCacheListener() {
		return new EventListener() {
			@Override
			public Collection<Class<? extends Event>> getEvents() {
				return List.of(
						CompilerRemovedEvent.class,
						CompilationStartEvent.class,
						ScriptCompilerCompilePhaseStartEvent.class,
						ArticleManagerCommitDoneEvent.class);
			}

			@Override
			public void notify(Event event) {
				if (event instanceof CompilerRemovedEvent compilerRemovedEvent) {
					clearCache(compilerRemovedEvent.getCompiler());
				}
				else if (event instanceof @SuppressWarnings("rawtypes")ScriptCompilerCompilePhaseStartEvent scriptCompilerCompilePhaseStartEvent) {
					clearCache(scriptCompilerCompilePhaseStartEvent.getCompiler());
				}
				else if (event instanceof CompilationStartEvent compilationStartEvent) {
					CompilerManager compilerManager = compilationStartEvent.getCompilerManager();
					Cache cache = compilerManager.getCompilationLocals();
					cache.byManager.clear();
					// make sure we don't have stale caches
					cache.byCompiler.keySet().removeIf(c -> !compilerManager.contains(c));
				}
				else if (event instanceof ArticleManagerCommitDoneEvent doneEvent && doneEvent.changesCommitted()) {
					Cache cache = doneEvent.getArticleManager().getCompilerManager().getCompilationLocals();
					CompletableFuture.runAsync(() -> cleanupStaleSectionCaches(cache));
				}
			}
		};
	}

	/**
	 * Get the object provided by the supplier either freshly generated, or if still valid, from the cache. Use this
	 * method, if the object is dependent on a section. The section, together with the cacheKey, will be used to store
	 * the object in the cache. The object is available/valid during the given compilers current compile phase and, in
	 * case of an incremental compiler, also during destroy phase of the next compilation. It will be cleared, as soon
	 * as the compiler is removed/destroyed or the compiler start the compile phase of the next compilation.
	 * Use method {@link #removeCache(Compiler, Section, Object)} to remove the cached object even sooner.
	 *
	 * @param compiler the compiler the cache refers to
	 * @param section  the section by which the supplier/result is cached
	 * @param cacheKey the object by which the supplier/result is cached
	 * @param supplier the supplier generating the object to be cached
	 * @param <L>      the type of the object to be generated
	 * @return a cached or newly generated instance of the object provided by the supplier
	 */
	public static <L> L getCached(@NotNull Compiler compiler, @NotNull Section<?> section, @NotNull Object cacheKey, @NotNull Supplier<L> supplier) {
		return getCached(compiler, new Pair<>(section, cacheKey), supplier);
	}

	/**
	 * Get the object provided by the supplier either freshly generated, or if still valid, from the cache. It will
	 * only be stored in the cache if the provided condition of the boolean supplier is true. Use this
	 * method, if the object is dependent on a section. The section, together with the cacheKey, will be used to store
	 * the object in the cache. The object is available/valid during the given compilers current compile phase and, in
	 * case of an incremental compiler, also during destroy phase of the next compilation. It will be cleared, as soon
	 * as the compiler is removed/destroyed or the compiler start the compile phase of the next compilation.
	 * Use method {@link #removeCache(Compiler, Section, Object)} to remove the cached object even sooner.
	 *
	 * @param compiler the compiler the cache refers to
	 * @param section  the section by which the supplier/result is cached
	 * @param cacheKey the object by which the supplier/result is cached
	 * @param supplier the supplier generating the object to be cached
	 * @param <L>      the type of the object to be generated
	 * @return a cached or newly generated instance of the object provided by the supplier
	 */
	public static <L> L getCachedIf(@NotNull Compiler compiler, @NotNull Section<?> section, @NotNull Object cacheKey, @NotNull Supplier<L> supplier, @NotNull BooleanSupplier condition) {
		return getCachedIf(compiler, new Pair<>(section, cacheKey), supplier, condition);
	}

	/**
	 * Get the object provided by the supplier either freshly generated, or if still valid, from the cache. The object
	 * is available/valid during the given compilers current compile phase and, in case of an incremental compiler,
	 * also during destroy phase of the next compilation. It will be cleared, as soon as the compiler is
	 * removed/destroyed or the compiler start the compile phase of the next compilation.
	 * Use method {@link #removeCache(Compiler, Object)} to remove the cached object even sooner.
	 *
	 * @param compiler the compiler the cache refers to
	 * @param cacheKey the object by which the supplier/result is cached
	 * @param supplier the supplier generating the object to be cached
	 * @param <L>      the type of the object to be generated
	 * @return a cached or newly generated instance of the object provided by the supplier
	 */
	public static <L> L getCached(@NotNull Compiler compiler, @NotNull Object cacheKey, @NotNull Supplier<L> supplier) {
		//noinspection unchecked
		return (L) cache(compiler).byCompiler.computeIfAbsent(compiler, cm -> new ConcurrentHashMap<>())
				.computeIfAbsent(cacheKey, ck -> new CompilationLocal<>(supplier)).get();
	}

	/**
	 * Get the object provided by the supplier either freshly generated, or if still valid, from the cache. It will
	 * only be stored in the cache if the provided condition of the boolean supplier is true. The object is
	 * available/valid during the given compilers current compile phase and, in case of an incremental compiler,
	 * also during destroy phase of the next compilation. It will be cleared, as soon as the compiler is
	 * removed/destroyed or the compiler start the compile phase of the next compilation.
	 * Use method {@link #removeCache(Compiler, Object)} to remove the cached object even sooner.
	 *
	 * @param compiler  the compiler the cache refers to
	 * @param cacheKey  the object by which the supplier/result is cached
	 * @param supplier  the supplier generating the object to be cached
	 * @param condition the condition when the object provided by the supplier should be stored in the cache
	 * @param <L>       the type of the object to be generated
	 * @return a cached or newly generated instance of the object provided by the supplier
	 */
	public static <L> L getCachedIf(@NotNull Compiler compiler, @NotNull Object cacheKey, @NotNull Supplier<L> supplier, @NotNull BooleanSupplier condition) {
		if (condition.getAsBoolean()) {
			return getCached(compiler, cacheKey, supplier);
		}
		else {
			return getComputedOrUncached(cache(compiler).byCompiler.getOrDefault(compiler, Map.of()), cacheKey, supplier);
		}
	}

	/**
	 * Get the object provided by the supplier either freshly generated, or if still valid, from the cache. It will
	 * only be stored in the cache if the provided condition of the boolean supplier is true. Use this method, if the
	 * object should be cached independently of a specific compiler. It will be available/valid during the current
	 * compilation of the given CompilerManager. It will be cleared, as soon as the CompilerManager starts the next
	 * compilation. Use method {@link #removeCache(CompilerManager, Object)} to remove the cached object even sooner.
	 *
	 * @param compilerManager the CompilerManager the cache refers to
	 * @param cacheKey        the object by which the supplier/result is cached
	 * @param supplier        the supplier generating the object to be cached
	 * @param condition       the condition when the object provided by the supplier should be stored in the cache
	 * @param <L>             the type of the object to be generated
	 * @return a cached or newly generated instance of the object provided by the supplier
	 */
	public static <L> L getCachedIf(@NotNull CompilerManager compilerManager, @NotNull Object cacheKey, @NotNull Supplier<L> supplier, @NotNull BooleanSupplier condition) {
		if (condition.getAsBoolean()) {
			return getCached(compilerManager, cacheKey, supplier);
		}
		else {
			return getComputedOrUncached(compilerManager.getCompilationLocals().byManager, cacheKey, supplier);
		}
	}

	/**
	 * The value already computed for the key, otherwise a value computed by the supplier without storing it: not even in
	 * an entry another thread has created but not computed yet.
	 */
	private static <L> L getComputedOrUncached(Map<Object, CompilationLocal<?>> cache, Object cacheKey, Supplier<L> supplier) {
		CompilationLocal<?> local = cache.get(cacheKey);
		Object value = local == null ? null : local.variable;
		//noinspection unchecked
		return value == null ? supplier.get() : (L) value;
	}

	/**
	 * Get the object provided by the supplier either freshly generated, or if still valid, from the cache. Use this
	 * method, if the object should be cached independently of a specific compiler. It will be available/valid during
	 * the current compilation of the given CompilerManager. It will be cleared, as soon as the CompilerManager starts
	 * the next compilation. Use method {@link #removeCache(CompilerManager, Object)} to remove the cached object even
	 * sooner.
	 *
	 * @param <L>             the type of the object to be generated
	 * @param compilerManager the CompilerManager the cache refers to
	 * @param cacheKey        the object by which the supplier/result is cached
	 * @param supplier        the supplier generating the object to be cached
	 * @return a cached or newly generated instance of the object provided by the supplier
	 */
	public static <L> L getCached(@NotNull CompilerManager compilerManager, @NotNull Object cacheKey, @NotNull Supplier<L> supplier) {
		//noinspection unchecked
		return (L) compilerManager.getCompilationLocals().byManager
				.computeIfAbsent(cacheKey, ck -> new CompilationLocal<>(supplier)).get();
	}

	/**
	 * Removes the object cached by the given cacheKey and CompilerManager from the cache. Use this to clear up memory.
	 *
	 * @param compilerManager the CompilerManager the cache refers to
	 * @param cacheKey        the object by which the supplier/result is cached
	 */
	public static void removeCache(@NotNull CompilerManager compilerManager, @NotNull Object cacheKey) {
		compilerManager.getCompilationLocals().byManager.remove(cacheKey);
	}

	/**
	 * Removes the object cached by the given cacheKey and compiler from the cache. Use this to clear up memory.
	 *
	 * @param cacheKey the object by which the supplier/result is cached
	 * @param compiler the Compiler the cache refers to
	 */
	public static void removeCache(@NotNull Compiler compiler, @NotNull Object cacheKey) {
		cache(compiler).byCompiler.getOrDefault(compiler, Collections.emptyMap()).remove(cacheKey);
	}

	/**
	 * Clears the cache of the given compiler, meaning all cached objects and keys are removed.
	 *
	 * @param compiler the compile for which the cache should be cleared
	 */
	public static void clearCache(@NotNull Compiler compiler) {
		CompilerManager compilerManager = compiler.getCompilerManager();
		if (compilerManager != null) compilerManager.getCompilationLocals().byCompiler.remove(compiler);
	}

	/**
	 * Removes the object cached by the given cacheKey and compiler from the cache. Use this to clear up memory.
	 *
	 * @param cacheKey the object by which the supplier/result is cached
	 * @param compiler the Compiler the cache refers to
	 */
	public static void removeCache(@NotNull Compiler compiler, Section<?> section, @NotNull Object cacheKey) {
		removeCache(compiler, new Pair<>(section, cacheKey));
	}

	private CompilationLocal(@NotNull Supplier<E> supplier) {
		this.supplier = supplier;
	}

	/**
	 * Provides the desired cached variable checked for validity for the current compilation cycle.
	 */
	private E get() {
		if (variable == null) {
			synchronized (this) {
				if (variable == null) {
					variable = supplier.get();
				}
			}
		}
		return variable;
	}

	private static void cleanupStaleSectionCaches(Cache cache) {
		Stopwatch stopwatch = new Stopwatch();
		int counter = 0;
		counter += cleanupStaleSectionCaches(cache.byCompiler.values());
		counter += cleanupStaleSectionCaches(List.of(cache.byManager));
		stopwatch.log(LOGGER, "Cleaned up stale section caches: " + counter);
	}

	private static int cleanupStaleSectionCaches(Collection<Map<Object, CompilationLocal<?>>> caches) {
		int counter = 0;
		for (Map<Object, CompilationLocal<?>> cache : caches) {
			Iterator<Object> iterator = cache.keySet().iterator();
			while (iterator.hasNext()) {
				Object key = iterator.next();
				Section<?> section = getSectionFromCacheKey(key);
				if (!Sections.isLive(section)) {
					iterator.remove();
					counter++;
				}
			}
		}
		return counter;
	}

	private static Section<?> getSectionFromCacheKey(Object key) {
		if (key instanceof Section<?> section) {
			return section;
		}
		if (key instanceof Pair<?, ?> pair) {
			if (pair.getA() instanceof Section<?> section) {
				return section;
			}
			if (pair.getB() instanceof Section<?> section) {
				return section;
			}
		}
		return null;
	}
}
