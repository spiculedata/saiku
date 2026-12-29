/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.security.embed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.saiku.web.embed.EmbedPublicRegistry;
import org.saiku.web.embed.EmbedToken;
import org.saiku.web.embed.EmbedTokenStore;
import org.saiku.web.security.embed.EmbedAuthFilter.EmbedGuestDetails;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Unit coverage for {@link EmbedAuthFilter} — the gatekeeper for the
 * {@code <saiku-embed>} read surface. Verifies:
 * <ul>
 *   <li>Non-embed paths pass through untouched.</li>
 *   <li>The mint endpoint passes through (normal Spring auth handles it).</li>
 *   <li>A valid token pins the SecurityContext with {@link EmbedGuestDetails}.</li>
 *   <li>A wrong-kind / wrong-path token replay yields 401 + opaque body —
 *       the token never grants access to anything but the exact pinned
 *       resource.</li>
 *   <li>An expired or revoked token yields the same opaque 401.</li>
 *   <li>A public-grant lookup admits an anonymous request (no token).</li>
 *   <li>A path with neither token nor public grant falls through (Spring's
 *       intercept-url rule will 401).</li>
 *   <li>The SecurityContext is cleared on the way out — no guest identity
 *       leaks into a downstream filter / the session.</li>
 *   <li>The path arrives already percent-decoded once by {@link
 *       org.saiku.web.security.RequestPaths}; the filter must not decode again
 *       (saiku#2435), so the comparison against the stored canonical path is
 *       byte-faithful — including names containing {@code +}.</li>
 * </ul>
 */
public class EmbedAuthFilterTest {

    private EmbedTokenStore tokenStore;
    private EmbedPublicRegistry publicRegistry;
    private EmbedAuthFilter filter;
    /** saiku#1920 — the owner identity the filter re-resolves on every read. Swapped
     *  per test to simulate a disabled / demoted / deleted owner. */
    private MutableOwnerResolver ownerResolver;

    @Before
    public void setUp() {
        tokenStore = new EmbedTokenStore((String) null);
        publicRegistry = new EmbedPublicRegistry((String) null);
        ownerResolver = new MutableOwnerResolver();
        ownerResolver.present = true;
        ownerResolver.roles = List.of("ROLE_ADMIN");
        filter = new EmbedAuthFilter(tokenStore, publicRegistry, ownerResolver);
    }

    /** Mutable stand-in for {@code UserServiceOwnerIdentityResolver}: the filter only
     *  needs "does this owner still resolve, and to what roles". */
    private static final class MutableOwnerResolver implements org.saiku.web.schedule.OwnerIdentityResolver {
        boolean present = true;
        List<String> roles = List.of();
        String lastResolved;

        @Override
        public org.saiku.web.schedule.OwnerIdentity resolve(String username) {
            lastResolved = username;
            return present
                    ? org.saiku.web.schedule.OwnerIdentity.present(roles)
                    : org.saiku.web.schedule.OwnerIdentity.absent();
        }
    }

    @After
    public void tearDown() {
        SecurityContextHolder.clearContext();
        System.clearProperty(EmbedPublicRegistry.ALLOW_PUBLIC_PROP);
        System.clearProperty(EmbedAuthFilter.PROP_JWT_SECRET);
        System.clearProperty(EmbedAuthFilter.PROP_JWT_AUDIENCE);
        System.clearProperty(EmbedAuthFilter.PROP_JWT_ISSUER);
    }

    @Test
    public void non_embed_path_passes_through() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/info");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertTrue("non-embed path must reach the next filter", chain.called);
        assertNull(
                "no auth was set for an untouched request",
                SecurityContextHolder.getContext().getAuthentication());
    }

    /** saiku#2520 — the request carries bob's logged-in session cookie: the thread's
     *  SecurityContext is the very object stored in the HttpSession. The embed guest swap
     *  (shared by the view, authoring and public-grant paths) must leave that object, its
     *  principal and its authorities untouched, while the resource still sees the guest. */
    @Test
    public void valid_token_sessionBackedContext_isLeftUntouched() throws Exception {
        Authentication bobsLogin =
                new UsernamePasswordAuthenticationToken("bob", "N/A", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        SecurityContext sessionContext = SecurityContextHolder.createEmptyContext();
        sessionContext.setAuthentication(bobsLogin);
        SecurityContextHolder.setContext(sessionContext);
        Authentication before = sessionContext.getAuthentication();

        EmbedToken t = tokenStore.create(
                "dashboard", "/homes/admin/exec.saikudash", "admin", List.of("ROLE_ADMIN"), 60_000L, null);
        MockHttpServletRequest req = new MockHttpServletRequest(
                "POST", "/rest/saiku/api/embed/dashboard/homes/admin/exec.saikudash/tile/tile-42/query");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        try {
            filter.doFilter(req, resp, chain);

            assertTrue(chain.called);
            assertEquals("embed-guest", chain.capturedAuth.getPrincipal());
            assertSame(sessionContext, SecurityContextHolder.getContext());
            assertSame(before, sessionContext.getAuthentication());
            assertEquals("bob", sessionContext.getAuthentication().getPrincipal());
            assertFalse(
                    "the guest authority must not leak into the stored authentication",
                    sessionContext.getAuthentication().getAuthorities().stream()
                            .anyMatch(a -> a.getAuthority().equals(EmbedAuthFilter.GUEST_ROLE)));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    public void mint_endpoint_passes_through() throws Exception {
        // POST /rest/saiku/api/embed/tokens is the mint surface — must NOT be
        // touched by the guest filter, otherwise an authenticated mint would
        // get its real session blown away.
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/rest/saiku/api/embed/tokens");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void valid_token_pins_guest_identity() throws Exception {
        EmbedToken t = tokenStore.create(
                "query", "/homes/admin/sales.saiku", "admin", List.of("ROLE_ADMIN"), 60_000L, "label");
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue("valid token must reach the next filter", chain.called);
        assertEquals(200, resp.getStatus()); // chain didn't write a status
        assertNotNull("auth must be set during chain", chain.capturedAuth);
        EmbedGuestDetails details = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertEquals("query", details.resourceKind);
        assertEquals("/homes/admin/sales.saiku", details.resourcePath);
        assertEquals("admin", details.ownerUser);
        assertEquals(List.of("ROLE_ADMIN"), details.ownerRoles);
        assertFalse("token path is not anonymous", details.isAnonymous());
        assertNull(
                "context must be cleared on exit",
                SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void wrong_resource_path_for_token_is_invalid() throws Exception {
        // Replay attack: a token minted for sales.saiku used against
        // payroll.saiku must NOT authorize the read.
        EmbedToken t = tokenStore.create("query", "/homes/admin/sales.saiku", "admin", List.of(), 60_000L, null);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/payroll.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertTrue(
                "opaque body — never reveals which exact check failed",
                resp.getContentAsString().contains("EMBED_INVALID"));
        assertFalse("chain must NOT run for an invalid token", chain.called);
    }

    @Test
    public void wrong_kind_for_token_is_invalid() throws Exception {
        // A dashboard-token presented against /query/... is a replay.
        EmbedToken t = tokenStore.create("dashboard", "/homes/admin/exec.saikudash", "admin", List.of(), 60_000L, null);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/exec.saikudash");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }

    @Test
    public void revoked_token_is_invalid() throws Exception {
        EmbedToken t = tokenStore.create("query", "/q.saiku", "admin", List.of(), 60_000L, null);
        tokenStore.revoke(t.token);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }

    @Test
    public void public_grant_admits_anonymous_request() throws Exception {
        publicRegistry.grant("dashboard", "/homes/admin/exec.saikudash", "admin", List.of("ROLE_ADMIN"), "public exec");
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/dashboard/homes/admin/exec.saikudash");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue("public read must reach chain", chain.called);
        EmbedGuestDetails details = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertEquals("dashboard", details.resourceKind);
        assertEquals("/homes/admin/exec.saikudash", details.resourcePath);
        assertEquals("admin", details.ownerUser);
        assertTrue("public path is anonymous", details.isAnonymous());
        assertNull(details.token);
    }

    @Test
    public void no_token_no_public_grant_falls_through() throws Exception {
        // Filter doesn't 401 itself; it lets Spring's intercept-url decide.
        // This matches the share-token filter's "transparent pass-through"
        // posture: a missing token on a guarded path is NOT a filter-level
        // error — the security chain wraps everything below it.
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/private.saiku");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertTrue("must fall through so Spring 401s with its own posture", chain.called);
        assertEquals(200, resp.getStatus());
    }

    @Test
    public void tile_subpath_authorizes_via_dashboard_token() throws Exception {
        // GET /embed/dashboard/<path>/tile/<id>/query maps to the parent
        // dashboard token — the tile subpath is part of the dashboard's
        // own read API, not a separate resource.
        EmbedToken t = tokenStore.create("dashboard", "/homes/admin/exec.saikudash", "admin", List.of(), 60_000L, null);
        MockHttpServletRequest req = new MockHttpServletRequest(
                "POST", "/rest/saiku/api/embed/dashboard/homes/admin/exec.saikudash/tile/tile-42/query");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue(chain.called);
        EmbedGuestDetails details = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertEquals("/homes/admin/exec.saikudash", details.resourcePath);
    }

    @Test
    public void app_plugin_html_subpath_authorizes_via_app_token() throws Exception {
        // saiku#1441: GET /embed/app/<path>/plugin/<id>/html maps to the parent app
        // token — the /plugin/ strip must run so the read resolves to the .saikuapp
        // resource, exactly like the /page//tile/ strip does for app tile queries.
        // (Negative control: drop the /plugin/ strip and this 401s — the target path
        // becomes "<app>/plugin/records-bars/html", which no token pins.)
        EmbedToken t =
                tokenStore.create("app", "/homes/admin/portal.saikuapp", "admin", List.of("ROLE_ADMIN"), 60_000L, null);
        MockHttpServletRequest req = new MockHttpServletRequest(
                "GET", "/rest/saiku/api/embed/app/homes/admin/portal.saikuapp/plugin/records-bars/html");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue("valid app token must reach the chain for the plugin-html subpath", chain.called);
        EmbedGuestDetails details = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertEquals("app", details.resourceKind);
        assertEquals("/homes/admin/portal.saikuapp", details.resourcePath);
    }

    @Test
    public void app_plugin_html_parse_target_strips_plugin_segment() {
        // Unit-level assertion on the strip itself: the /plugin/<id>/html tail is
        // removed so the resolved resource path is the bare .saikuapp.
        EmbedAuthFilter.ResourceTarget target =
                EmbedAuthFilter.parseTarget("app/homes/admin/portal.saikuapp/plugin/records-bars/html");
        assertNotNull(target);
        assertEquals("app", target.kind);
        assertEquals("/homes/admin/portal.saikuapp", target.path);
    }

    @Test
    public void url_encoded_path_decodes_for_token_match() throws Exception {
        // The stored path is the canonical "homes/admin/My Sales.saiku".
        // RequestPaths decodes the percent-escapes once before this filter
        // sees the path, so the comparison is against the literal name;
        // a second decode here would corrupt names (saiku#2435).
        EmbedToken t = tokenStore.create("query", "/homes/admin/My Sales.saiku", "admin", List.of(), 60_000L, null);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/My%20Sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(200, resp.getStatus());
        assertTrue(chain.called);
    }

    @Test
    public void plus_in_name_survives_single_decode() throws Exception {
        // saiku#2435: the embed client sends "Sales + Margin.saiku" as
        // "Sales%20%2B%20Margin.saiku" (encodeURIComponent). RequestPaths
        // decodes that once to the literal name; a second URLDecoder.decode
        // used to turn the "+" into a space and false-denied with
        // EMBED_INVALID. The pinned name must match byte-for-byte.
        EmbedToken t =
                tokenStore.create("query", "/homes/admin/Sales + Margin.saiku", "admin", List.of(), 60_000L, null);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/Sales%20%2B%20Margin.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(200, resp.getStatus());
        assertTrue(chain.called);
    }

    @Test
    public void plus_in_authoring_cube_ref_survives_single_decode() throws Exception {
        // saiku#2435: same double-decode bug on the authoring cube ref.
        EmbedToken t = tokenStore.create(
                "authoring",
                "/foodmart/foodmart/foodmart/Sales + Margin",
                "admin",
                List.of("ROLE_ADMIN"),
                3600_000L,
                "creator",
                null,
                "acme");
        MockHttpServletRequest req = new MockHttpServletRequest(
                "GET", "/rest/saiku/api/embed/authoring/foodmart/foodmart/foodmart/Sales%20%2B%20Margin/query");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(200, resp.getStatus());
        assertTrue(chain.called);
    }

    @Test
    public void context_is_cleared_after_token_request() throws Exception {
        EmbedToken t = tokenStore.create("query", "/q.saiku", "admin", List.of(), 60_000L, null);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        filter.doFilter(req, resp, new MockFilterChain());

        // Critical: never persist a guest auth to the session. The next
        // request that comes through this thread (worker reuse) must NOT
        // inherit the prior guest identity.
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void public_grant_ignored_when_allowPublic_disabled() throws Exception {
        // saiku#1305 — with the deployment switch off, an EXISTING public grant
        // must NOT serve anonymously: the filter skips the registry lookup and
        // falls through to Spring's 401, exactly as if no grant existed.
        // (Negative control: drop the publicEmbedsEnabled() guard and this
        // reverts to the admit path — capturedAuth becomes non-null → RED.)
        System.setProperty(EmbedPublicRegistry.ALLOW_PUBLIC_PROP, "false");
        publicRegistry.grant("dashboard", "/homes/admin/exec.saikudash", "admin", List.of("ROLE_ADMIN"), "public exec");
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/dashboard/homes/admin/exec.saikudash");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue("must fall through to the Spring chain (which will 401)", chain.called);
        assertNull("public grant must NOT authenticate anonymously while the switch is off", chain.capturedAuth);
        assertNull(
                "no guest identity set when public embeds are disabled",
                SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void public_grant_admits_when_allowPublic_explicitly_true() throws Exception {
        // The default path still works when the switch is explicitly on.
        System.setProperty(EmbedPublicRegistry.ALLOW_PUBLIC_PROP, "true");
        publicRegistry.grant("dashboard", "/homes/admin/exec.saikudash", "admin", List.of("ROLE_ADMIN"), "public exec");
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/dashboard/homes/admin/exec.saikudash");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertNotNull("explicit allowPublic=true still admits the public grant", chain.capturedAuth);
        EmbedGuestDetails details = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertTrue("public path is anonymous", details.isAnonymous());
    }

    /* ----------------------- saiku#1104: embed JWT ----------------------- */

    private static final String JWT_SECRET = "embed-rls-test-secret-at-least-32-bytes!!";

    @Test
    public void valid_jwt_pins_guest_with_sub_and_forced_filters() throws Exception {
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        String jwt = mintJwt(
                "{\"sub\":\"u_99\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\","
                        + "\"saiku.resourceKind\":\"query\","
                        + "\"saiku.resourcePath\":\"/homes/admin/sales.saiku\","
                        + "\"saiku.owner\":\"admin\",\"saiku.ownerRoles\":[\"ROLE_ADMIN\"],"
                        + "\"saiku.filters\":[{\"dimension\":\"Customer\",\"op\":\"in\","
                        + "\"members\":[\"[Customer].[acme]\"]}],"
                        + "\"exp\":" + future() + "}",
                JWT_SECRET);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue("valid JWT must reach the chain", chain.called);
        EmbedGuestDetails d = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertEquals("u_99", d.jwtSub);
        assertEquals("admin", d.ownerUser);
        // saiku#1920: saiku.ownerRoles is an ASSERTION and is not honoured — the filter
        // resolves the owner's live roles. The seeded resolver here reports ROLE_ADMIN,
        // so the value coincides; see owner_roles_come_from_the_user_store_not_the_jwt.
        assertEquals(List.of("ROLE_ADMIN"), d.ownerRoles);
        assertNotNull("forced filters carried forward", d.forcedFiltersJson);
        assertTrue(d.forcedFiltersJson.contains("Customer"));
        assertEquals("query", d.resourceKind);
        assertEquals("/homes/admin/sales.saiku", d.resourcePath);
    }

    // ---- saiku#1920: live owner re-resolution ---------------------------

    @Test
    public void owner_roles_come_from_the_user_store_not_the_jwt() throws Exception {
        // The JWT claims ROLE_ADMIN; the live identity has been demoted to ROLE_USER.
        // The demoted scope must win — the token is not a licence to self-elevate.
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        ownerResolver.roles = List.of("ROLE_USER");
        String jwt = mintJwt(
                "{\"sub\":\"u_99\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\","
                        + "\"saiku.resourceKind\":\"query\","
                        + "\"saiku.resourcePath\":\"/homes/admin/sales.saiku\","
                        + "\"saiku.owner\":\"admin\",\"saiku.ownerRoles\":[\"ROLE_ADMIN\"],\"exp\":" + future() + "}",
                JWT_SECRET);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue(chain.called);
        EmbedGuestDetails d = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertEquals(List.of("ROLE_USER"), d.ownerRoles);
    }

    @Test
    public void jwt_for_a_disabled_owner_is_invalid() throws Exception {
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        ownerResolver.present = false;
        String jwt = mintJwt(
                "{\"sub\":\"u_99\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\","
                        + "\"saiku.resourceKind\":\"query\","
                        + "\"saiku.resourcePath\":\"/homes/admin/sales.saiku\","
                        + "\"saiku.owner\":\"admin\",\"saiku.ownerRoles\":[\"ROLE_ADMIN\"],\"exp\":" + future() + "}",
                JWT_SECRET);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertTrue(resp.getContentAsString().contains("EMBED_INVALID"));
        assertFalse(chain.called);
    }

    @Test
    public void jwt_without_aud_claim_is_invalid() throws Exception {
        // saiku#1920: an unscoped token is one any relying party sharing the secret can mint.
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        String jwt = mintJwt(
                "{\"sub\":\"u\",\"saiku.resourceKind\":\"query\"," + "\"saiku.resourcePath\":\"/q.saiku\","
                        + "\"saiku.owner\":\"admin\",\"exp\":" + future() + "}",
                JWT_SECRET);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }

    @Test
    public void jwt_from_an_unpinned_issuer_is_rejected_when_issuer_is_configured() throws Exception {
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        System.setProperty(EmbedAuthFilter.PROP_JWT_ISSUER, "https://tenant-a.example");
        try {
            String jwt = mintJwt(
                    "{\"sub\":\"u\",\"aud\":\"saiku-embed\",\"iss\":\"https://tenant-b.example\","
                            + "\"saiku.resourceKind\":\"query\"," + "\"saiku.resourcePath\":\"/q.saiku\","
                            + "\"saiku.owner\":\"admin\",\"exp\":" + future() + "}",
                    JWT_SECRET);
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/q.saiku");
            req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            TrackingChain chain = new TrackingChain();

            filter.doFilter(req, resp, chain);

            assertEquals(401, resp.getStatus());
            assertFalse(chain.called);
        } finally {
            System.clearProperty(EmbedAuthFilter.PROP_JWT_ISSUER);
        }
    }

    @Test
    public void opaque_token_for_a_disabled_owner_is_invalid() throws Exception {
        // The token record's ownerRolesSnapshot still says ROLE_ADMIN; the owner is gone.
        // A disabled/deleted owner must lose guest access on the very next request.
        EmbedToken t =
                tokenStore.create("query", "/homes/admin/sales.saiku", "admin", List.of("ROLE_ADMIN"), 60_000L, null);
        ownerResolver.present = false;
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertTrue(resp.getContentAsString().contains("EMBED_INVALID"));
        assertFalse(chain.called);
    }

    @Test
    public void opaque_token_uses_the_live_owner_roles_not_the_snapshot() throws Exception {
        EmbedToken t =
                tokenStore.create("query", "/homes/admin/sales.saiku", "admin", List.of("ROLE_ADMIN"), 60_000L, null);
        ownerResolver.roles = List.of("ROLE_USER");
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue(chain.called);
        EmbedGuestDetails d = (EmbedGuestDetails) chain.capturedAuth.getDetails();
        assertEquals(List.of("ROLE_USER"), d.ownerRoles);
    }

    @Test
    public void public_grant_from_a_disabled_owner_does_not_authenticate() throws Exception {
        publicRegistry.grant("dashboard", "/homes/admin/exec.saikudash", "admin", List.of("ROLE_ADMIN"), "public exec");
        ownerResolver.present = false;
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/dashboard/homes/admin/exec.saikudash");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        // Falls through to the Spring rules rather than authenticating a guest identity.
        assertTrue("chain must still run so Spring applies its own 401", chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void missing_owner_resolver_fails_closed() throws Exception {
        // A deployment that forgets to wire the resolver must lose guest reads, not
        // silently fall back to the mint-time snapshot.
        EmbedToken t =
                tokenStore.create("query", "/homes/admin/sales.saiku", "admin", List.of("ROLE_ADMIN"), 60_000L, null);
        EmbedAuthFilter unwired = new EmbedAuthFilter(tokenStore, publicRegistry, null);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/sales.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        unwired.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }

    @Test
    public void forged_jwt_is_invalid() throws Exception {
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        // signed with a different secret than the deployment's
        String jwt = mintJwt(
                "{\"sub\":\"u\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\","
                        + "\"saiku.resourceKind\":\"query\","
                        + "\"saiku.resourcePath\":\"/q.saiku\",\"exp\":"
                        + future() + "}",
                "a-totally-different-secret-key-32bytes-xx");
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertTrue(resp.getContentAsString().contains("EMBED_INVALID"));
        assertFalse("forged JWT must NOT reach the chain", chain.called);
    }

    @Test
    public void expired_jwt_is_invalid() throws Exception {
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        String jwt = mintJwt(
                "{\"sub\":\"u\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\","
                        + "\"saiku.resourceKind\":\"query\","
                        + "\"saiku.resourcePath\":\"/q.saiku\",\"exp\":"
                        + past() + "}",
                JWT_SECRET);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }

    @Test
    public void jwt_for_wrong_resource_is_invalid() throws Exception {
        // Replay: a JWT minted for sales.saiku presented against payroll.saiku.
        System.setProperty(EmbedAuthFilter.PROP_JWT_SECRET, JWT_SECRET);
        String jwt = mintJwt(
                "{\"sub\":\"u\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\","
                        + "\"saiku.resourceKind\":\"query\","
                        + "\"saiku.resourcePath\":\"/homes/admin/sales.saiku\",\"exp\":" + future() + "}",
                JWT_SECRET);
        MockHttpServletRequest req =
                new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/homes/admin/payroll.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }

    @Test
    public void jwt_rejected_when_no_secret_configured() throws Exception {
        // No PROP_JWT_SECRET set -> a presented JWT can't be verified -> reject
        // (fail-closed), never accept unverified input.
        String jwt = mintJwt(
                "{\"sub\":\"u\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\","
                        + "\"saiku.resourceKind\":\"query\","
                        + "\"saiku.resourcePath\":\"/q.saiku\",\"exp\":"
                        + future() + "}",
                JWT_SECRET);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, jwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }

    private static long future() {
        return System.currentTimeMillis() / 1000L + 3600;
    }

    private static long past() {
        return System.currentTimeMillis() / 1000L - 3600;
    }

    private static String mintJwt(String payloadJson, String secret) {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String h = b64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String p = b64.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String sig = b64.encodeToString(mac.doFinal((h + "." + p).getBytes(StandardCharsets.UTF_8)));
            return h + "." + p + "." + sig;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /* --------------------------- helpers ---------------------------- */

    /** Records whether the chain was called; does NOT capture auth state. */
    private static class TrackingChain extends MockFilterChain {
        boolean called = false;

        @Override
        public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse resp) {
            called = true;
        }
    }

    /** Captures the SecurityContext at the moment the chain proceeds — so
     *  the test sees the auth as the downstream resource would. */
    private static class ContextCapturingChain extends MockFilterChain {
        boolean called = false;
        Authentication capturedAuth;

        @Override
        public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse resp) {
            called = true;
            capturedAuth = SecurityContextHolder.getContext().getAuthentication();
        }
    }

    @Test
    public void nonNormalisablePath_continuesTheChainWithoutAGuest() throws Exception {
        EmbedToken t = tokenStore.create("query", "/q.saiku", "admin", List.of(), 60_000L, null);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/embed/query/%00q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, t.token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void encodedEmbedPrefix_isStillRecognised() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/%72est/saiku/api/embed/query/q.saiku");
        req.addHeader(EmbedAuthFilter.TOKEN_HEADER, "not-a-token");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.called);
    }
}
