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
 *
 */

package de.knowwe.core.action;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.json.JSONException;
import org.json.JSONObject;

import de.knowwe.core.compile.Compilers;
import de.knowwe.core.compile.GroupingCompiler;

/**
 * Action which returns the content for the compiler switch dropdown menu
 *
 * @author Veronika Sehne (denkbares GmbH)
 * @created 09.11.20
 */
public class GetCompilerSwitchContentAction extends AbstractAction {

	/**
	 * Lists only the variants whose compiling markup the caller may view, and reads the caller's own default compiler
	 * from the session, which anonymous visitors have as well. So no sign-in is needed: the wiki's read permissions
	 * decide which variants a visitor gets to see.
	 */
	@Override
	public Action.Access requiredAccess() {
		return Action.Access.READ;
	}

	@Override
	public void execute(UserActionContext context) throws IOException {
		context.setContentType(Action.JSON);

		List<GroupingCompiler> compilers = Compilers.getVisibleCompilers(context, GroupingCompiler.class);
		JSONObject response = new JSONObject();

		if (compilers.size() <= 1) {
			response.write(context.getWriter());
			return;
		}

		List<String> compilerNames = new ArrayList<>();

		String defaultName = null;
		for (GroupingCompiler compiler : compilers) {
			String name = Compilers.getCompilerName(compiler);
			if (Compilers.isDefaultCompiler(context, compiler)) {
				// sets the current selected compiler name
				defaultName = name;
			}
			compilerNames.add(name);
		}
		Collections.sort(compilerNames);
		if (defaultName == null) defaultName = compilerNames.get(0);

		// send the compilers back to the client
		response.put("defaultCompiler", defaultName);
		response.put("compilers", compilerNames);
		try {
			response.write(context.getWriter());
		}
		catch (JSONException e) {
			throw new IOException(e);
		}
	}
}
