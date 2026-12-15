/*
 * Copyright (C) 2026 denkbares GmbH. All rights reserved.
 */

package de.knowwe.jspwiki.auth;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Predicate;

import jakarta.servlet.http.HttpServletRequest;

import org.jetbrains.annotations.NotNull;

/**
 * The requests a filter that signs the wiki's users in lets pass without a signed-in user. An endpoint registers the
 * requests it answers for itself here, because it checks credentials of its own on them or serves a public document,
 * and such a filter asks before it challenges or redirects a request.
 * <p>
 * Whoever registers a request takes over its protection entirely, so a checker has to match exactly the requests its
 * endpoint guards and nothing beside them.
 */
public final class AuthenticationAllowList {

	private static final Set<Predicate<HttpServletRequest>> CHECKERS = new CopyOnWriteArraySet<>();

	private AuthenticationAllowList() {
	}

	/**
	 * Registers a checker that states which requests its endpoint answers for itself.
	 */
	public static void register(@NotNull Predicate<HttpServletRequest> checker) {
		CHECKERS.add(checker);
	}

	/**
	 * Whether a registered checker answers for the request, so it passes without a signed-in user.
	 */
	public static boolean isAllowListed(@NotNull HttpServletRequest request) {
		for (Predicate<HttpServletRequest> checker : CHECKERS) {
			if (checker.test(request)) {
				return true;
			}
		}
		return false;
	}
}
