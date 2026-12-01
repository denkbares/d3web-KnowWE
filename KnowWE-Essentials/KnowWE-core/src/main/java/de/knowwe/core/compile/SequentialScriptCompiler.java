package de.knowwe.core.compile;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import org.apache.commons.lang3.ArrayUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.events.EventManager;
import com.denkbares.utils.Pair;
import de.knowwe.core.kdom.Type;
import de.knowwe.core.utils.KnowWEUtils;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sections;
import de.knowwe.core.report.CompilerMessage;
import de.knowwe.core.report.Messages;

/**
 * For the given {@link Section}s and {@link Compiler} it gets all {@link CompileScript}s and then compiles all Sections
 * in the order, given by Priority of the scripts and position in the KDOM (Article). The ScriptCompiler acts like a
 * set, so you can add combinations of Sections and CompileScripts multiple times, but after the first time, it no
 * longer has any effect and each combination will only be compiled once to avoid loops.
 *
 * @param <C> the Compiler for which we want to compile
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 13.12.2013
 */
public class SequentialScriptCompiler<C extends Compiler> implements ScriptCompiler<C> {
	private static final Logger LOGGER = LoggerFactory.getLogger(SequentialScriptCompiler.class);

	private final TreeMap<Priority, Deque<CompilePair>> compileSetMap;
	private final Set<CompilePair> pairSet = new HashSet<>();

	private final C compiler;
	/** resolved lazily: the compiler joins its compiler manager (and thus its environment) after construction */
	private ScriptManager<C> scriptManager;
	private final Class<?>[] typeFilter;
	private final boolean reverseOrder;
	private final Comparator<Priority> comparator;
	private Iterator<Priority> priorityIterator;

	private Priority currentPriority;
	@SuppressWarnings("rawtypes")
	private final Set<Class<? extends CompileScript>> compileScriptsNotSupportingIncrementalCompilation = new HashSet<>();
	private final ExecutorService threadPool;
	private final List<Future<?>> futures = new ArrayList<>();

	public SequentialScriptCompiler(C compiler, Class<?>... typeFilter) {
		this(compiler, false, typeFilter);
	}

	public SequentialScriptCompiler(C compiler, boolean reverseOrder, Class<?>... typeFilter) {
		this.compiler = compiler;
		this.threadPool = CompilerManager.createExecutorService(Compilers.getCompilerName(compiler));
		this.reverseOrder = reverseOrder;
		this.typeFilter = typeFilter;
		// the natural order for priority is from high priority to low priority, which in numbers is from low to high numbers
		this.comparator = reverseOrder ? Comparator.naturalOrder() : Comparator.<Priority>naturalOrder().reversed();
		this.compileSetMap = new TreeMap<>(comparator);
		for (Priority p : Priority.getRegisteredPriorities()) {
			compileSetMap.put(p, new ArrayDeque<>(100));
		}
		this.priorityIterator = compileSetMap.keySet().iterator();
		this.currentPriority = priorityIterator.next();
	}

	@Override
	public C getCompiler() {
		return compiler;
	}

	/**
	 * Adds a single section to the iterator. Successors of the section are not added.<br/> Optionally you can add a
	 * filter to only add scripts of the given classes. If no filter is given, all scripts available for the type of the
	 * section and the compiler are added.<p> You can use this method while the article of this iterator is compiled.
	 * The iterator will continue iterating over its sections in the correct order also considering the newly added.<p>
	 * The ScriptCompiler acts like a set, so you can add combinations of Sections and CompileScripts multiple times,
	 * but after the first time, it no longer has any effect and each combination will only be compiled once to avoid
	 * loops.
	 *
	 * @param section      the section you want to add
	 * @param scriptFilter the classes of the scripts you want to add
	 * @created 27.07.2012
	 */
	public boolean addSection(Section<?> section, Class<?>... scriptFilter) {
		Section<Type> typeSection = Sections.cast(section, Type.class);
		Map<Priority, List<CompileScript<C, Type>>> scripts = scriptManager().getScripts(section.get());
		boolean added = false;
		for (Entry<Priority, List<CompileScript<C, Type>>> entry : scripts.entrySet()) {
			Priority priority = entry.getKey();
			Deque<CompilePair> compileSet = compileSetMap.get(priority);
			for (CompileScript<C, Type> script : entry.getValue()) {
				if (scriptFilter.length > 0 && !ArrayUtils.contains(scriptFilter, script.getClass())) {
					continue;
				}
				if (!isIncrementalCompilationPossible(typeSection, script)) {
					this.compileScriptsNotSupportingIncrementalCompilation.add(script.getClass());
				}
				CompilePair pair = new CompilePair(typeSection, script);
				// we only add pairs that are not already added before (e.g. during incremental compilation)
				if (pairSet.add(pair)) {
					added = true;
					if (reverseOrder) {
						compileSet.addFirst(pair);
					}
					else {
						compileSet.addLast(pair);
					}
					// we reset the priority in case we added during compilation
					if (comparator.compare(priority, currentPriority) < 0) {
						priorityIterator = resetPriorityIteratorTo(priority);
						currentPriority = priority;
					}
				}
			}
		}
		return added;
	}

	/**
	 * Runs the given script in parallel. The method will return immediately, but we wait for all scripts to finished
	 * before the compilation is finished. This can be useful for parts of the compilation that are resource intensive,
	 * but no other scripts/work depend on their output.
	 *
	 * @param section the section to store possible compiler messages for
	 * @param script  the script to execute in parallel
	 */
	public void runInParallel(Section<?> section, ParallelScript script) {
		CompileScriptWatchdog watchdog = compiler.getCompilerManager().getScriptWatchdog();
		this.futures.add(threadPool.submit(() -> {
			CompileScriptWatchdog.Slot slot = watchdog.slot();
			slot.started(() -> CompileScriptWatchdog.describe(compiler, "parallel part", section, script));
			try {
				script.run();
			}
			catch (CompilerMessage e) {
				Messages.storeMessages(this.compiler, section, ParallelScript.class, e.getMessages());
			}
			finally {
				slot.ended();
			}
		}));
	}

	private void awaitParallelScripts() {
		// all futures will be added at this point, just make sure all have finished
		for (Future<?> future : futures) {
			try {
				future.get();
			}
			catch (InterruptedException e) {
				LOGGER.warn("Parallel script execution was interrupted", e);
			}
			catch (ExecutionException e) {
				LOGGER.error("Parallel script execution failed", e);
			}
		}
		// cleanup
		futures.clear();
	}

	private Iterator<Priority> resetPriorityIteratorTo(Priority priority) {
		Iterator<Priority> iterator = compileSetMap.keySet().iterator();
		Priority currentPriority = iterator.next();
		while (iterator.hasNext() && currentPriority != priority) {
			currentPriority = iterator.next();
		}
		return iterator;
	}

	public boolean isIncrementalCompilationPossible() {
		return compileScriptsNotSupportingIncrementalCompilation.isEmpty();
	}

	protected <T extends Type> boolean isIncrementalCompilationPossible(Section<T> section, CompileScript<C, T> script) {
		return script instanceof DestroyScript;
	}

	@SuppressWarnings("rawtypes")
	public Set<Class<? extends CompileScript>> getCompileScriptsNotSupportingIncrementalCompilation() {
		return Collections.unmodifiableSet(this.compileScriptsNotSupportingIncrementalCompilation);
	}

	/**
	 * Adds the given root section and all its successors to the iterator.<br/> You can use this method while the
	 * article of this iterator is compiled. The iterator will continue iterating over its sections in the correct order
	 * also considering the newly added.<p> Optionally you can add a filter to only add scripts of the given classes. If
	 * no filter is given, all scripts available for the type of the sections and the compiler are added.<p> The
	 * ScriptCompiler acts like a set, so you can add combinations of Sections and CompileScripts multiple times, but
	 * after the first time, it no longer has any effect and each combination will only be compiled once to avoid
	 * loops.
	 *
	 * @param section      the section and its successors you want to add
	 * @param scriptFilter the classes of the scripts you want to add
	 */
	public Sections<?> addSubtree(Section<?> section, Class<?>... scriptFilter) {
		//noinspection DuplicatedCode
		Sections<?> added = Sections.empty();
		if (scriptManager().canHaveScriptsForSubtree(section.get())) {
			if (typeFilter.length == 0 || Sections.canHaveSuccessor(section, typeFilter)) {
				for (Section<?> child : section.getChildren()) {
					added.append(addSubtree(child, scriptFilter));
				}
			}
			if (addSection(section, scriptFilter)) added.append(section);
		}
		return added;
	}

	private boolean hasNext() {
		if (compileSetMap.isEmpty()) return false;
		if (!compileSetMap.get(currentPriority).isEmpty()) return true;

		// switch to lower priority if possible
		while (priorityIterator.hasNext()) {
			currentPriority = priorityIterator.next();
			if (!compileSetMap.get(currentPriority).isEmpty()) return true;
		}

		return false;
	}

	private CompilePair next() {
		return compileSetMap.get(currentPriority).removeFirst();
	}

	@Override
	public void compile() {
		KnowWEUtils.getEventManager(compiler).fireEvent(new ScriptCompilerCompilePhaseStartEvent<>(this));
		// all scripts run in this thread
		CompileScriptWatchdog.Slot slot = compiler.getCompilerManager().getScriptWatchdog().slot();
		phase = "compile";
		Priority lastPriority = Priority.INIT;
		while (hasNext()) {
			// get next script and section, and update the current compile priority, if required
			CompilePair pair = next();
			if (currentPriority != lastPriority) {
				lastPriority = currentPriority;
				awaitParallelScripts();
				compiler.getCompilerManager().setCurrentCompilePriority(compiler, currentPriority);
			}

			Section<Type> section = pair.getA();
			CompileScript<C, Type> script = pair.getB();
			slot.started(pair);
			try {
				script.compile(compiler, section);
			}
			catch (CompilerMessage cm) {
				Messages.storeMessages(compiler, section, script.getClass(), cm.getMessages());
			}
			catch (Throwable e) {
				String msg = "Unexpected internal exception while compiling with script " + script + ": " + e;
				Messages.storeMessage(compiler, section, script.getClass(), Messages.error(msg));
				LOGGER.error(msg, e);
			}
			finally {
				slot.ended();
			}
		}
		awaitParallelScripts();
		compiler.getCompilerManager().setCurrentCompilePriority(compiler, Priority.DONE);
	}

	@Override
	public void destroy() {
		KnowWEUtils.getEventManager(compiler).fireEvent(new ScriptCompilerDestroyPhaseStartEvent<>(this));
		// all scripts run in this thread
		CompileScriptWatchdog.Slot slot = compiler.getCompilerManager().getScriptWatchdog().slot();
		phase = "destroy";
		while (hasNext()) {
			CompilePair pair = next();
			CompileScript<C, Type> destroyScript = pair.getB();
			if (destroyScript instanceof DestroyScript) {
				slot.started(pair);
				try {
					//noinspection unchecked
					((DestroyScript<C, Type>) destroyScript).destroy(compiler, pair.getA());
				}
				catch (Throwable e) {
					String msg = "Unexpected internal exception while destroying with script " + destroyScript;
					LOGGER.error(msg, e);
				}
				finally {
					slot.ended();
				}
			}
		}
	}

	public void shutDown() {
		this.threadPool.shutdown();
	}

	@FunctionalInterface
	public interface ParallelScript {
		void run() throws CompilerMessage;
	}

	/**
	 * whether the scripts are compiled or destroyed, for the description of a script that takes long
	 */
	private volatile String phase = "compile";

	private class CompilePair extends Pair<Section<Type>, CompileScript<C, Type>> implements CompileScriptWatchdog.Watched {

		public CompilePair(Section<Type> a, CompileScript<C, Type> b) {
			super(a, b);
		}

		@Override
		public String describe() {
			return CompileScriptWatchdog.describe(compiler, phase, getA(), getB());
		}
	}

	private ScriptManager<C> scriptManager() {
		if (scriptManager == null) {
			//noinspection unchecked
			scriptManager = CompilerManager.getScriptManager(compiler);
		}
		return scriptManager;
	}

}
