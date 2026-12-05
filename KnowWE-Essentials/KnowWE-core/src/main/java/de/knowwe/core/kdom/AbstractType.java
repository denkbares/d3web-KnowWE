/*
 * Copyright (C) 2009 Chair of Artificial Intelligence and Applied Informatics
 * Computer Science VI, University of Wuerzburg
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

package de.knowwe.core.kdom;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.knowwe.core.Environment;
import de.knowwe.core.compile.CompileScript;
import de.knowwe.core.compile.Compiler;
import de.knowwe.core.compile.CompilerManager;
import de.knowwe.core.compile.Priority;
import de.knowwe.core.compile.ScriptManager;
import de.knowwe.core.kdom.basicType.PlainText;
import de.knowwe.core.kdom.parsing.Parser;
import de.knowwe.core.kdom.parsing.Section;
import de.knowwe.core.kdom.parsing.Sectionizable;
import de.knowwe.core.kdom.parsing.Sectionizer;
import de.knowwe.core.kdom.rendering.DelegateRenderer;
import de.knowwe.core.kdom.rendering.Renderer;
import de.knowwe.core.kdom.sectionFinder.SectionFinder;
import de.knowwe.core.report.DefaultMessageRenderer;
import de.knowwe.core.report.Message;
import de.knowwe.core.report.MessageRenderer;

public abstract class AbstractType implements Type, Sectionizable {

	private static final Logger LOGGER = LoggerFactory.getLogger(AbstractType.class);

	/**
	 * the children types of the type. Used to serve the getAllowedChildrenTypes of the Type interface
	 *
	 * @see Type#getChildrenTypes()
	 */
	private final TypePriorityList childrenTypes = new TypePriorityList();

	/**
	 * The compile scripts of this type in registration order. They belong to the type; each environment indexes them in
	 * its {@link ScriptManager}s while decorating its type tree, see {@link #registerCompileScripts(Environment)}.
	 */
	private final List<CompileScriptRegistration> compileScripts = Collections.synchronizedList(new ArrayList<>());

	/**
	 * Whether the compile scripts of this type have been indexed by an environment, see
	 * {@link #registerCompileScripts(Environment)}; later changes to the scripts do not reach the compilers anymore.
	 */
	private volatile boolean indexed = false;

	private record CompileScriptRegistration(Priority priority, CompileScript<?, ?> script) {
	}

	private final List<Type> parents = new ArrayList<>(2);

	/**
	 * Contains all types this type can have as successors. It can be used to faster search for {@link Section}s of a
	 * certain type inside the KDOM. This set will be filled lazily while the KDOM is created. For search speed it would
	 * be better to have this set in every {@link Section} with the actual successor types of this section, but to
	 * reduce the memory overhead of another Set in each individual {@link Section}, we just do this per type. It will
	 * not be much slower to search and we can also reduce the overhead for creating this set (because we don't need
	 * to do it every time a new Section is created).
	 */
	private final Set<Class<?>> successorTypes = new HashSet<>();

	/**
	 * allows to set a custom renderer for a type (at initialization) if a custom renderer is set, it is used to present
	 * the type content in the wiki view
	 */
	private Renderer renderer = DelegateRenderer.getInstance();

	/**
	 * The sectionFinder of this type, used to serve the getSectionFinder-method of the Type interface
	 *
	 * @see #getSectionFinder()
	 */
	private SectionFinder sectionFinder;

	/**
	 * The type of the text of this type's sections that no children type matches, created on first use and shared by
	 * all sections of this type.
	 *
	 * @see #getPlainTextType()
	 */
	private volatile PlainText plainTextType;

	/**
	 * Allows to set a specific sectionFinder for this type
	 */
	@Override
	public void setSectionFinder(SectionFinder sectionFinder) {
		this.sectionFinder = sectionFinder;
	}

	/**
	 * constructor calling init() which is abstract
	 */
	public AbstractType() {
		successorTypes.add(PlainText.class);
	}

	public AbstractType(SectionFinder sectionFinder) {
		this();
		this.setSectionFinder(sectionFinder);
	}

	/**
	 * Removes the compile scripts of the specified class from this type. Like {@link #addCompileScript(CompileScript)}
	 * this configures the type and belongs into its constructor: the scripts are indexed for the compilers of an
	 * environment when the environment builds its type tree ({@link #registerCompileScripts(Environment)}), and that
	 * index is not updated afterwards.
	 *
	 * @param compilerClass the compiler class the scripts to remove belong to
	 * @param scriptClass   the class of the scripts to remove
	 */
	public <C extends Compiler, T extends Type, CS extends CompileScript<C, T>> void removeCompileScript(Class<C> compilerClass, Class<CS> scriptClass) {
		compileScripts.removeIf(registration -> registration.script().getClass().equals(scriptClass));
		warnIfIndexed("removeCompileScript(" + scriptClass.getSimpleName() + ")");
	}

	public <C extends Compiler, T extends Type> void addCompileScript(CompileScript<C, T> script) {
		addCompileScript(null, script);
	}

	/**
	 * Registers the given SubtreeHandlers with the given Priority.
	 */
	public <C extends Compiler, T extends Type> void addCompileScript(Priority priority, CompileScript<C, T> script) {
		if (priority == null) priority = Priority.DEFAULT;
		compileScripts.add(new CompileScriptRegistration(priority, script));
	}

	/**
	 * Indexes the compile scripts of this type in the script managers of the specified environment. Called by the
	 * environment for every type of its type tree while decorating it.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	public void registerCompileScripts(@NotNull Environment environment) {
		indexed = true;
		synchronized (compileScripts) {
			for (CompileScriptRegistration registration : compileScripts) {
				CompileScript script = registration.script();
				ScriptManager manager = environment.getScriptManager(script.getCompilerClass());
				manager.addScript(registration.priority(), this, script);
			}
		}
	}

	/**
	 * Returns the compile scripts registered at this type, in registration order.
	 */
	@NotNull
	public Collection<CompileScript<?, ?>> getCompileScripts() {
		synchronized (compileScripts) {
			List<CompileScript<?, ?>> result = new ArrayList<>(compileScripts.size());
			for (CompileScriptRegistration registration : compileScripts) result.add(registration.script());
			return result;
		}
	}

	@Override
	public Type replaceChildType(Class<? extends Type> typeToBeReplace, Type newType) {
		Type replacedType = childrenTypes.replaceType(typeToBeReplace, newType);
		if (replacedType instanceof AbstractType) {
			removeParentChildLink((AbstractType) replacedType);
		}
		if (newType instanceof AbstractType) {
			addParentChildLink((AbstractType) newType);
		}
		return replacedType;
	}

	/*
	 * (non-Javadoc)
	 *
	 * @see de.d3web.we.kdom.Type#getName()
	 */
	@Override
	public String getName() {
		return this.getClass().getSimpleName();
	}

	/*
	 * (non-Javadoc)
	 *
	 * @see de.d3web.we.kdom.Sectionizable#getSectioFinder()
	 */
	@Override
	public final SectionFinder getSectionFinder() {
		return sectionFinder;
	}

	@Override
	public Parser getParser() {
		return new Sectionizer(this);
	}

	/**
	 * Returns the type of the text of this type's sections that no children type matches. All these sections share
	 * one instance per type, so a large wiki does not create one type instance per section. The type belongs to this
	 * type's tree, so it is not shared between environments.
	 */
	@NotNull
	public PlainText getPlainTextType() {
		PlainText type = plainTextType;
		if (type == null) {
			// a concurrent first call may create a second instance, which is harmless
			type = new PlainText();
			plainTextType = type;
		}
		return type;
	}

	/*
	 * (non-Javadoc)
	 *
	 * @see de.d3web.we.kdom.Type#getAllowedChildrenTypes()
	 */
	@NotNull
	@Override
	public final List<Type> getChildrenTypes() {
		return childrenTypes.getTypes();
	}

	@Override
	@NotNull
	public final Collection<Type> getParentTypes() {
		return Collections.unmodifiableCollection(parents);
	}

	@Override
	public void clearChildrenTypes() {
		checkInitializationStatus();
		for (Type childrenType : childrenTypes.getTypes()) {
			if (childrenType instanceof AbstractType) {
				removeParentChildLink((AbstractType) childrenType);
			}
		}
		this.childrenTypes.clear();
	}

	/**
	 * We assert this on every possibility to change the type tree, because it is a very bad idea to edit a type tree
	 * an environment has already indexed: the compile scripts of new types would not be registered, and it disrupts
	 * a lot of optimizations for KDOM navigation (canHaveSuccessor and so forth). Configure types before the
	 * environment is created.
	 */
	private void checkInitializationStatus() {
		assert !indexed : "type " + getClass().getName() + " must not change after an environment has indexed it";
	}

	/**
	 * Removes all compile scripts from this type. Like {@link #addCompileScript(CompileScript)} this configures the
	 * type and belongs into its constructor, see {@link #removeCompileScript(Class, Class)}.
	 */
	public void clearCompileScripts() {
		compileScripts.clear();
		warnIfIndexed("clearCompileScripts()");
	}

	private void warnIfIndexed(String operation) {
		if (indexed) {
			LOGGER.warn("{} on type {} after its scripts have been indexed by an environment: the compilers of that " +
					"environment keep using the previously registered scripts. Configure compile scripts in the " +
					"constructor of the type.", operation, getClass().getName());
		}
	}

	@Override
	public void addChildType(double priority, Type type) {
		checkInitializationStatus();
		if (type instanceof AbstractType) {
			addParentChildLink((AbstractType) type);
		}
		childrenTypes.addType(priority, type);
	}

	private void addParentChildLink(AbstractType type) {
		type.parents.add(this);
		addSuccessorType(type.getClass());
		for (Class<?> successor : type.successorTypes) {
			addSuccessorType(successor);
		}
	}

	@Override
	public final void addChildType(Type type) {
		addChildType(TypePriorityList.DEFAULT_PRIORITY, type);
	}

	/**
	 * Adds the given typeClass to the potential successor types of this type. The added successor is automatically also
	 * added to all parent types.
	 * <p>
	 * <b>Normally, you don't have to add successor types manually, because
	 * children types are automatically also added as successor types. You should only need this, if you change the type
	 * tree after initialization, which you should only do, if you exactly know what you are doing.</b>
	 *
	 * @param typeClass the class of the successor you want to add
	 * @created 10.12.2013
	 */
	public void addSuccessorType(Class<?> typeClass) {
		if (typeClass != null
				&& Type.class.isAssignableFrom(typeClass)
				&& typeClass != Type.class
				&& typeClass != Object.class) {
			if (successorTypes.add(typeClass)) {
				for (Type parent : parents) {
					if (parent instanceof AbstractType) {
						((AbstractType) parent).addSuccessorType(typeClass);
					}
				}
			}
			addSuccessorType(typeClass.getSuperclass());
			for (Class<?> interfaze : typeClass.getInterfaces()) {
				addSuccessorType(interfaze);
			}
		}
	}

	/**
	 * Removes the first occurrence (descending priority order) of a type where the given class is assignable from this
	 * type.
	 *
	 * @param typeClass the class of the type to be removed
	 * @created 09.12.2013
	 */
	public void removeChildType(Class<? extends Type> typeClass) {
		Type removedType = this.childrenTypes.removeType(typeClass);
		if (removedType instanceof AbstractType) {
			removeParentChildLink((AbstractType) removedType);
		}
		// we could also clean the successorTypes, but for now, because of
		// possible loops and inheritance we don't know for sure which
		// successors belong to which child exactly
	}

	private void removeParentChildLink(AbstractType type) {
		type.parents.remove(this);
	}

	/**
	 * Adds the given type at the end of the (current) children priority chain.
	 *
	 * @param type the type to add
	 * @created 27.08.2013
	 */
	public void addChildTypeLast(Type type) {
		checkInitializationStatus();
		childrenTypes.addLast(type);
	}

	@Override
	@NotNull
	public final Renderer getRenderer() {
		return renderer;
	}

	@Override
	public MessageRenderer getMessageRenderer(Message.Type messageType) {
		switch (messageType) {
			case INFO:
				return DefaultMessageRenderer.NOTE_RENDERER;
			case WARNING:
				return DefaultMessageRenderer.WARNING_RENDERER;
			default:
				return DefaultMessageRenderer.ERROR_RENDERER;
		}
	}

	/**
	 * Allows to set a renderer for this type
	 */
	public void setRenderer(@NotNull Renderer renderer) {
		this.renderer = Objects.requireNonNull(renderer);
	}

	@Override
	public void init(Type[] path) {
		// do nothing here for default
	}

	protected Set<Class<?>> getPotentialSuccessorTypes() {
		return Collections.unmodifiableSet(successorTypes);
	}
}
