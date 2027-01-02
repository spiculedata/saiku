/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.security.csrf;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Unit tests for {@link SaikuCsrfRequestMatcher}. {@code matches() == true} means
 * "CSRF protection applies to this request"; {@code false} means "exempt".
 *
 * <p>Covers the token-only guest-read exemptions (saiku#1441 follow-up): the
 * {@code <saiku-embed>} bundle and share links POST with {@code credentials:"omit"}
 * and only their token header, so they carry no ambient cookie for a forged request
 * to ride — CSRF is inapplicable. The exemption is deliberately narrow (gated on the
 * token header AND scoped to the read prefixes) so the session-authenticated mint /
 * public / revoke surfaces keep CSRF.
 */
public class SaikuCsrfRequestMatcherTest {

    private static final String EMBED_HEADER = "X-Saiku-Embed-Token";
    private static final String SHARE_HEADER = "X-Saiku-Share-Token";

    private final SaikuCsrfRequestMatcher matcher = new SaikuCsrfRequestMatcher();

    private static MockHttpServletRequest req(String method, String uri) {
        return new MockHttpServletRequest(method, uri);
    }

    /* --------------------------- baseline behaviour --------------------------- */

    @Test
    public void safeMethodsAreNeverChecked() {
        assertFalse(matcher.matches(req("GET", "/rest/saiku/api/repository")));
        assertFalse(matcher.matches(req("HEAD", "/rest/saiku/api/repository")));
        assertFalse(matcher.matches(req("OPTIONS", "/rest/saiku/api/repository")));
    }

    @Test
    public void statefulRestPostRequiresCsrf() {
        assertTrue(matcher.matches(req("POST", "/rest/saiku/api/repository/resource")));
    }

    @Test
    public void authorizationHeaderIsExempt() {
        MockHttpServletRequest r = req("POST", "/rest/saiku/api/repository/resource");
        r.addHeader("Authorization", "Basic YWRtaW46YWRtaW4=");
        assertFalse(matcher.matches(r));
    }

    @Test
    public void loginEndpointIsExempt() {
        assertFalse(matcher.matches(req("POST", "/rest/saiku/session")));
    }

    @Test
    public void trailingSlashLoginIsExempt() {
        // saiku#2439: embed-demo, aqvira-demo and both showcase pages sign in at this exact URL.
        assertFalse(matcher.matches(req("POST", "/rest/saiku/session/")));
    }

    @Test
    public void sessionSubPathsAreNotCsrfExempt() {
        assertTrue(matcher.matches(req("POST", "/rest/saiku/session/clear")));
        assertTrue(matcher.matches(req("POST", "/rest/saiku/session/clear/")));
        assertTrue(matcher.matches(req("POST", "/rest/saiku/session/anything")));
        assertTrue(matcher.matches(req("POST", "/rest/saiku/sessionx")));
        assertTrue(matcher.matches(req("POST", "/rest/saiku/session/;x/clear")));
    }

    @Test
    public void nonRestPostIsNotChecked() {
        assertFalse(matcher.matches(req("POST", "/ui/whatever")));
    }

    /* --------------------- embed guest-read exemption (NEW) -------------------- */

    @Test
    public void embedTileQueryPostWithTokenIsExempt() {
        MockHttpServletRequest r =
                req("POST", "/rest/saiku/api/embed/app/homes/home:admin/sales.saikuapp/page/p1/tile/t1/query");
        r.addHeader(EMBED_HEADER, "tok-abc");
        assertFalse("token-only embed tile POST must be CSRF-exempt", matcher.matches(r));
    }

    @Test
    public void embedDashboardTilePostWithTokenIsExempt() {
        MockHttpServletRequest r =
                req("POST", "/rest/saiku/api/embed/dashboard/homes/admin/exec.saikudash/tile/t9/query");
        r.addHeader(EMBED_HEADER, "tok-abc");
        assertFalse(matcher.matches(r));
    }

    @Test
    public void embedFilteredQueryPostWithTokenIsExempt() {
        MockHttpServletRequest r = req("POST", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        r.addHeader(EMBED_HEADER, "tok-abc");
        assertFalse(matcher.matches(r));
    }

    @Test
    public void embedAiAskPostWithTokenIsExempt() {
        // saiku#2419: the kind="ai" ask POST is a guest prefix like the tile queries —
        // bearer token header only, credentials:"omit", no ambient cookie to forge.
        MockHttpServletRequest r = req("POST", "/rest/saiku/api/embed/ai/foodmart/FoodMart/FoodMart/Sales/ask");
        r.addHeader(EMBED_HEADER, "tok-abc");
        assertFalse("token-only embed ai ask POST must be CSRF-exempt", matcher.matches(r));
    }

    @Test
    public void embedAiAskPostWithoutTokenStillRequiresCsrf() {
        assertTrue(matcher.matches(req("POST", "/rest/saiku/api/embed/ai/foodmart/FoodMart/FoodMart/Sales/ask")));
    }

    @Test
    public void embedReadPostWithoutTokenStillRequiresCsrf() {
        // A logged-in user hitting the read prefix without the token header falls through
        // to the isFullyAuthenticated() branch — CSRF must still apply (no exemption).
        assertTrue(matcher.matches(
                req("POST", "/rest/saiku/api/embed/app/homes/home:admin/sales.saikuapp/page/p1/tile/t1/query")));
    }

    @Test
    public void embedMintPostWithTokenHeaderStillRequiresCsrf() {
        // The mint surface is session-authenticated. Even if a caller sets the token header,
        // /embed/tokens is NOT a read prefix, so CSRF stays enforced.
        MockHttpServletRequest r = req("POST", "/rest/saiku/api/embed/tokens");
        r.addHeader(EMBED_HEADER, "tok-abc");
        assertTrue("mint surface must keep CSRF even with a token header present", matcher.matches(r));
    }

    @Test
    public void embedPublicPostWithTokenHeaderStillRequiresCsrf() {
        MockHttpServletRequest r = req("POST", "/rest/saiku/api/embed/public");
        r.addHeader(EMBED_HEADER, "tok-abc");
        assertTrue(matcher.matches(r));
    }

    @Test
    public void embedTokenHeaderOnUnrelatedRestPathStillRequiresCsrf() {
        // Forged header on a sensitive mutation endpoint must not skip CSRF.
        MockHttpServletRequest r = req("POST", "/rest/saiku/api/repository/resource");
        r.addHeader(EMBED_HEADER, "tok-abc");
        assertTrue("token header must not exempt a non-embed path", matcher.matches(r));
    }

    @Test
    public void emptyEmbedTokenHeaderStillRequiresCsrf() {
        MockHttpServletRequest r =
                req("POST", "/rest/saiku/api/embed/app/homes/home:admin/sales.saikuapp/page/p1/tile/t1/query");
        r.addHeader(EMBED_HEADER, "");
        assertTrue(matcher.matches(r));
    }

    /* --------------------- share guest-read exemption (NEW) -------------------- */

    @Test
    public void shareViewTilePostWithTokenIsExempt() {
        MockHttpServletRequest r = req("POST", "/rest/saiku/share/view/tile/t3/query");
        r.addHeader(SHARE_HEADER, "shr-abc");
        assertFalse(matcher.matches(r));
    }

    @Test
    public void shareMintPostWithTokenHeaderStillRequiresCsrf() {
        // /share/** (not /share/view/**) is the owner-only mint/revoke surface — keep CSRF.
        MockHttpServletRequest r = req("POST", "/rest/saiku/share");
        r.addHeader(SHARE_HEADER, "shr-abc");
        assertTrue(matcher.matches(r));
    }

    @Test
    public void shareTokenHeaderOnEmbedPathDoesNotExempt() {
        // Cross-wired header/path: the share header does not exempt an embed path (and vice versa).
        MockHttpServletRequest r =
                req("POST", "/rest/saiku/api/embed/app/homes/home:admin/sales.saikuapp/page/p1/tile/t1/query");
        r.addHeader(SHARE_HEADER, "shr-abc");
        assertTrue(matcher.matches(r));
    }

    /* ------------------- normalised path (#2342) ------------------- */

    @Test
    public void percentEncodedRestPrefix_stillRequiresCsrf() {
        assertTrue(matcher.matches(req("POST", "/%72est/saiku/foo")));
    }

    @Test
    public void percentEncodedLoginPath_matchesCanonicalExemption() {
        // The decoded form IS the login path the container routes to, so it gets the same treatment.
        assertFalse(matcher.matches(req("POST", "/rest/saiku/%73ession")));
    }

    @Test
    public void dotSegmentAndPathParameterVariants_stillRequireCsrf() {
        assertTrue(matcher.matches(req("POST", "/rest/./saiku/api/repository/resource")));
        assertTrue(matcher.matches(req("POST", "/rest/saiku/api/repository/resource;jsessionid=abc")));
        assertTrue(matcher.matches(req("POST", "//rest/saiku/api/repository/resource")));
    }

    @Test
    public void percentEncodedEmbedReadPrefix_keepsTokenExemption() {
        MockHttpServletRequest r = req("POST", "/%72est/saiku/api/embed/query/x");
        r.addHeader(EMBED_HEADER, "tok");
        assertFalse(matcher.matches(r));
    }

    @Test
    public void nonNormalisablePath_failsClosedAndRequiresCsrf() {
        assertTrue(matcher.matches(req("POST", "/rest/saiku/../saiku/session")));
        MockHttpServletRequest r = req("POST", "/rest/saiku/api/embed/query/%2e%2e/tokens");
        r.addHeader(EMBED_HEADER, "tok");
        assertTrue(matcher.matches(r));
    }

    /** saiku#2794: a form on another site could log the visitor into the attacker's account. */
    @Test
    public void aLoginFromAnotherSiteIsNotExempt() {
        for (String[] c : new String[][] {
            {"Origin", "https://other.example", "no"},
            {"Origin", "null", "no"},
            {"Sec-Fetch-Site", "cross-site", "no"},
            {"Origin", "https://saiku.example:8443", "yes"},
            {"Sec-Fetch-Site", "same-origin", "yes"},
            {"Sec-Fetch-Site", "none", "yes"}
        }) {
            MockHttpServletRequest r = req("POST", "/rest/saiku/session");
            r.setServerName("saiku.example");
            r.addHeader(c[0], c[1]);
            org.junit.Assert.assertEquals(c[1], c[2].equals("no"), matcher.matches(r));
        }
    }
}
