/*
 *   Copyright 2026 Spicule Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 */
package org.saiku.web.security.csrf;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.regex.Pattern;
import org.saiku.web.security.RequestPaths;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Decides whether CSRF protection should apply to a request.
 *
 * <p>We enforce CSRF on state-changing methods (POST/PUT/PATCH/DELETE) under
 * /rest/**, but exempt the cases that carry no ambient cookie credential for a
 * forged request to ride — so CSRF is structurally inapplicable:
 *
 * <ul>
 *   <li>The session/login endpoint itself ({@code /rest/saiku/session} POST) — there
 *       is no session yet at login time, so no cookie to echo.</li>
 *   <li>Requests carrying an {@code Authorization} header (HTTP Basic / bearer) —
 *       those are stateless, not driven from a browser form, and can't be tricked
 *       into cross-site submission by an attacker.</li>
 *   <li>Token-authenticated guest reads on the {@code <saiku-embed>} + share-link
 *       surfaces. The bundle fetches with {@code credentials:"omit"} and carries ONLY
 *       its bearer-style token header ({@code X-Saiku-Embed-Token} /
 *       {@code X-Saiku-Share-Token}) — the host page's Saiku session cookie never rides
 *       along (saiku-ui/src/embed/README.md, "Cross-origin cookie isolation"). With no
 *       ambient cookie there is nothing for CSRF to protect, exactly like the
 *       Authorization case; the token IS the sole auth carrier and a custom header can't
 *       be added to a cross-site request without a CORS preflight Saiku never grants.
 *       These guest POSTs (tile queries and the kind="ai" ask, saiku#2419) would
 *       otherwise 403 in the CsrfFilter (which runs
 *       BEFORE embedAuthFilter, so the token is never even inspected). Gated on the
 *       token header AND scoped to the guest prefixes so the session-authenticated mint /
 *       public / revoke surfaces ({@code /embed/tokens}, {@code /embed/public},
 *       {@code /share/**}) still enforce CSRF.</li>
 * </ul>
 *
 * <p>Read-only methods (GET, HEAD, OPTIONS, TRACE) are never checked.
 */
public class SaikuCsrfRequestMatcher implements RequestMatcher {

    private static final Pattern SAFE_METHODS = Pattern.compile("^(GET|HEAD|OPTIONS|TRACE)$");

    /**
     * Login endpoint — needs no CSRF token, because no session cookie exists yet when
     * it's called, but refuses other sites. Matches exactly {@code /rest/saiku/session} and its trailing-slash
     * spelling {@code /rest/saiku/session/}, which the public demo pages post to
     * (saiku#2439); sub-paths beneath it are not exempt (saiku#2338).
     */
    private static final Pattern LOGIN_PATH = Pattern.compile("^/rest/saiku/session/?$");

    /** {@code EmbedAuthFilter.TOKEN_HEADER} — the sole credential on the embed guest surface. */
    private static final String EMBED_TOKEN_HEADER = "X-Saiku-Embed-Token";

    /** Embed guest prefixes (query/dashboard/app reads + the ai ask POST, saiku#2419) — NOT
     *  the mint/public surfaces. Every prefix here is bearer-token only (credentials:"omit",
     *  no ambient cookie), which is what makes the CSRF exemption safe. */
    private static final Pattern EMBED_READ_PREFIX =
            Pattern.compile("^/rest/saiku/api/embed/(query|dashboard|app|ai)/.*");

    /** {@code ShareTokenAuthFilter.TOKEN_HEADER} — the sole credential on the share-view surface. */
    private static final String SHARE_TOKEN_HEADER = "X-Saiku-Share-Token";

    /** Share guest READ prefix only ({@code /share/view/**}) — NOT the mint/revoke surface. */
    private static final Pattern SHARE_VIEW_PREFIX = Pattern.compile("^/rest/saiku/share/view/.*");

    @Override
    public boolean matches(HttpServletRequest request) {
        if (SAFE_METHODS.matcher(request.getMethod()).matches()) {
            return false;
        }
        // Stateless auth (HTTP Basic / bearer) — not vulnerable to CSRF.
        String auth = request.getHeader("Authorization");
        if (auth != null && !auth.isEmpty()) {
            return false;
        }
        String uri = RequestPaths.pathWithinApplication(request);
        if (uri == null) {
            // Cannot be normalised: fail closed, demand the CSRF token.
            return true;
        }
        if (LOGIN_PATH.matcher(uri).matches()) {
            return isFromAnotherSite(request);
        }
        // Token-only guest reads carry no ambient cookie credential — CSRF is inapplicable.
        if (hasHeader(request, EMBED_TOKEN_HEADER)
                && EMBED_READ_PREFIX.matcher(uri).matches()) {
            return false;
        }
        if (hasHeader(request, SHARE_TOKEN_HEADER)
                && SHARE_VIEW_PREFIX.matcher(uri).matches()) {
            return false;
        }
        return uri.startsWith("/rest/");
    }

    /**
     * saiku#2794: another site must not log a visitor into an account of its own choice. Browsers say
     * where a request comes from; other clients send neither header and are no target of this.
     */
    private static boolean isFromAnotherSite(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        if (site != null) {
            return site.equalsIgnoreCase("cross-site");
        }
        String origin = request.getHeader("Origin");
        if (origin == null) {
            return false;
        }
        try {
            String host = URI.create(origin).getHost();
            return host == null || !host.equalsIgnoreCase(request.getServerName());
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private static boolean hasHeader(HttpServletRequest request, String name) {
        String value = request.getHeader(name);
        return value != null && !value.isEmpty();
    }
}
