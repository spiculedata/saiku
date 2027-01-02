/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.security.oauth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;

/**
 * Unit coverage for {@link OAuthBearerAuthenticationFilter}. Uses a real RSA-signed JWT + a real
 * {@link NimbusJwtDecoder} (no mocking framework in this module — matches {@code
 * EmbedAuthFilterTest}'s style) so signature and expiry validation are exercised for real; only OIDC
 * issuer discovery (network-dependent, covered by {@link LazyIssuerJwtDecoder}) is out of scope here.
 */
public class OAuthBearerAuthenticationFilterTest {

    private static final String MCP_PATH = "/rest/saiku/api/mcp";

    private RSAPrivateKey privateKey;
    private RSAPublicKey publicKey;

    @Before
    public void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        privateKey = (RSAPrivateKey) pair.getPrivate();
        publicKey = (RSAPublicKey) pair.getPublic();
    }

    @After
    public void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private String signedToken(String subject, List<String> roles, Instant expiry) throws Exception {
        return signedToken(subject, roles, expiry, "scope", "openid mcp:query");
    }

    private String signedToken(String subject, List<String> roles, Instant expiry, String claim, Object scopes)
            throws Exception {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .claim(claim, scopes)
                .subject(subject)
                .issueTime(Date.from(Instant.now().minusSeconds(5)))
                .expirationTime(Date.from(expiry));
        if (roles != null) {
            claims.claim("roles", roles);
        }
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims.build());
        jwt.sign(new RSASSASigner(privateKey));
        return jwt.serialize();
    }

    private OAuthBearerAuthenticationFilter enabledFilter() {
        Properties raw = new Properties();
        raw.setProperty(OAuthResourceServerProperties.PROP_ISSUER_URI, "https://idp.example.com");
        raw.setProperty(OAuthResourceServerProperties.PROP_AUDIENCE, "saiku-mcp");
        OAuthResourceServerProperties properties = OAuthResourceServerProperties.from(raw);
        JwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey).build();
        return new OAuthBearerAuthenticationFilter(properties, decoder, new OAuthRoleMapper(properties));
    }

    private OAuthBearerAuthenticationFilter disabledFilter() {
        OAuthResourceServerProperties properties = OAuthResourceServerProperties.from(new Properties());
        return new OAuthBearerAuthenticationFilter(properties, null, new OAuthRoleMapper(properties));
    }

    @Test
    public void non_mcp_path_passes_through_even_with_bearer_header() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/rest/saiku/api/ai/cubes");
        req.addHeader("Authorization", "Bearer whatever");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void mcp_path_without_authorization_header_falls_through_to_basic() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertTrue("no bearer token presented — must fall through unchanged", chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void mcp_path_with_basic_header_falls_through_untouched() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader("Authorization", "Basic YWRtaW46YWRtaW4=");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void bearer_token_rejected_when_oauth_not_configured() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "alice", List.of("ROLE_USER"), Instant.now().plusSeconds(600)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        disabledFilter().doFilter(req, resp, chain);

        assertFalse("must not fall through to Basic with a Bearer header this deployment can't validate", chain.called);
        assertEquals(401, resp.getStatus());
        assertEquals("Bearer error=\"invalid_token\"", resp.getHeader("WWW-Authenticate"));
    }

    @Test
    public void malformed_bearer_token_rejected_with_challenge() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader("Authorization", "Bearer not-a-jwt");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertFalse(chain.called);
        assertEquals(401, resp.getStatus());
        assertEquals("Bearer error=\"invalid_token\"", resp.getHeader("WWW-Authenticate"));
    }

    @Test
    public void expired_bearer_token_rejected_with_challenge() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "alice", List.of("ROLE_USER"), Instant.now().minusSeconds(60)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertFalse(chain.called);
        assertEquals(401, resp.getStatus());
    }

    @Test
    public void valid_bearer_token_authenticates_the_request() throws Exception {
        // saiku#2543: roles are granted only through the explicit mapping table.
        Properties raw = new Properties();
        raw.setProperty(OAuthResourceServerProperties.PROP_ISSUER_URI, "https://idp.example.com");
        raw.setProperty(OAuthResourceServerProperties.PROP_AUDIENCE, "saiku-mcp");
        raw.setProperty(OAuthResourceServerProperties.PROP_ROLE_MAPPING_PREFIX + "saiku-admin", "ROLE_saiku-admin");
        OAuthResourceServerProperties properties = OAuthResourceServerProperties.from(raw);
        OAuthBearerAuthenticationFilter filter = new OAuthBearerAuthenticationFilter(
                properties, NimbusJwtDecoder.withPublicKey(publicKey).build(), new OAuthRoleMapper(properties));

        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "analyst-usa",
                                List.of("saiku-admin"),
                                Instant.now().plusSeconds(600)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        filter.doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertTrue(chain.capturedAuth instanceof JwtAuthenticationToken);
        assertEquals("analyst-usa", chain.capturedAuth.getName());
        assertTrue(chain.capturedAuth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_saiku-admin")));
        assertNull(
                "context must not leak past the request",
                SecurityContextHolder.getContext().getAuthentication());
    }

    /** saiku#2543: an issuer WITHOUT an audience is fail-closed — the resource server stays
     *  disabled and every bearer token is rejected, never accepted. */
    @Test
    public void issuer_without_audience_rejects_every_token() throws Exception {
        Properties raw = new Properties();
        raw.setProperty(OAuthResourceServerProperties.PROP_ISSUER_URI, "https://idp.example.com");
        OAuthResourceServerProperties properties = OAuthResourceServerProperties.from(raw);
        JwtDecoder decoder = new LazyIssuerJwtDecoder(properties.getIssuerUri(), "saiku-mcp");
        OAuthBearerAuthenticationFilter filter =
                new OAuthBearerAuthenticationFilter(properties, decoder, new OAuthRoleMapper(properties));

        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "alice", List.of("ROLE_ADMIN"), Instant.now().plusSeconds(600)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        filter.doFilter(req, resp, chain);

        assertFalse("half-configured OAuth mode must accept no token", chain.called);
        assertEquals(401, resp.getStatus());
        assertEquals("Bearer error=\"invalid_token\"", resp.getHeader("WWW-Authenticate"));
    }

    /** saiku#2543: a bearer request that carries a session cookie must leave the session's
     *  principal unchanged — the JWT identity lives in a fresh context and the pre-request context
     *  (what the outer SecurityContextPersistenceFilter loaded from the session) is restored, so
     *  the persistence filter saves the session's own principal back untouched. */
    @Test
    public void bearer_request_leaves_the_session_principal_unchanged() throws Exception {
        PreAuthenticatedAuthenticationToken sessionAuth = new PreAuthenticatedAuthenticationToken(
                "analyst-cookie", "password", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        SecurityContextHolder.getContext().setAuthentication(sessionAuth);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.setSession(new MockHttpSession());
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "jwt-principal",
                                List.of("saiku-admin"),
                                Instant.now().plusSeconds(600)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertTrue(chain.called);
        // inside the request the JWT identity is authoritative...
        assertEquals("jwt-principal", chain.capturedAuth.getName());
        // ...and after the filter returns the holder holds the session's own principal again.
        assertSame(
                "session principal must be restored, not cleared or replaced by the JWT",
                sessionAuth,
                SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void bearer_request_without_a_session_leaves_an_empty_context_behind() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "alice", List.of("ROLE_USER"), Instant.now().plusSeconds(600)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    /** saiku#2520 — the bearer header rides on a request that also carries a logged-in
     *  session cookie, so the thread's SecurityContext is the object stored in the HttpSession.
     *  The bearer swap must leave that object untouched while the chain sees the JWT identity. */
    @Test
    public void valid_bearer_sessionBackedContext_isLeftUntouched() throws Exception {
        Authentication bobsLogin =
                new UsernamePasswordAuthenticationToken("bob", "N/A", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        SecurityContext sessionContext = SecurityContextHolder.createEmptyContext();
        sessionContext.setAuthentication(bobsLogin);
        SecurityContextHolder.setContext(sessionContext);
        Authentication before = sessionContext.getAuthentication();

        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "analyst-usa",
                                List.of("saiku-admin"),
                                Instant.now().plusSeconds(600)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ContextCapturingChain chain = new ContextCapturingChain();

        try {
            enabledFilter().doFilter(req, resp, chain);

            assertTrue(chain.called);
            assertEquals("analyst-usa", chain.capturedAuth.getName());
            assertSame(sessionContext, SecurityContextHolder.getContext());
            assertSame(before, sessionContext.getAuthentication());
            assertEquals("bob", sessionContext.getAuthentication().getPrincipal());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static class TrackingChain extends MockFilterChain {
        boolean called = false;

        @Override
        public void doFilter(ServletRequest req, ServletResponse resp) {
            called = true;
        }
    }

    private static class ContextCapturingChain extends MockFilterChain {
        boolean called = false;
        Authentication capturedAuth;

        @Override
        public void doFilter(ServletRequest req, ServletResponse resp) {
            called = true;
            capturedAuth = SecurityContextHolder.getContext().getAuthentication();
        }
    }

    @Test
    public void nonNormalisablePath_passesThroughWithoutAnIdentity() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH + "/%00x");
        req.addHeader(
                "Authorization",
                "Bearer "
                        + signedToken(
                                "alice", List.of("ROLE_USER"), Instant.now().plusSeconds(600)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertTrue(chain.called);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    public void encodedMcpPrefix_isStillRecognised() throws Exception {
        String encoded = "/%72est" + MCP_PATH.substring("/rest".length());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", encoded);
        req.addHeader("Authorization", "Bearer not-a-jwt");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        TrackingChain chain = new TrackingChain();

        enabledFilter().doFilter(req, resp, chain);

        assertFalse(chain.called);
        assertEquals(401, resp.getStatus());
    }

    /** saiku#2795: the scope was advertised but never asked for. */
    @Test
    public void aTokenNeedsTheAdvertisedScope() throws Exception {
        Object[][] cases = {
            {"scope", "openid profile", 403},
            {"scope", "mcp:query-not", 403},
            {"scp", List.of("openid", "mcp:query"), 200},
            {"scp", "mcp:query", 200}
        };
        for (Object[] c : cases) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", MCP_PATH);
            req.addHeader(
                    "Authorization",
                    "Bearer " + signedToken("alice", List.of(), Instant.now().plusSeconds(600), (String) c[0], c[1]));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            TrackingChain chain = new TrackingChain();

            enabledFilter().doFilter(req, resp, chain);

            assertEquals(c[2], resp.getStatus());
            assertEquals(c[2].equals(200), chain.called);
        }
    }
}
