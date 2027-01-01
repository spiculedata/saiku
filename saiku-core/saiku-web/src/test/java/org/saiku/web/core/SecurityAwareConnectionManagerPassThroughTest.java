/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.junit.Test;
import org.saiku.datasources.datasource.SaikuDatasource;
import org.saiku.service.ISessionService;

/**
 * saiku#1907 F3 (CWE-178) WIRING test: {@link SecurityAwareConnectionManager#handlePassThrough} is
 * the actual call site that decides which session identity is forwarded to a pass-through
 * datasource as warehouse credentials. Per the "security fixes need a call-site test" gate, this
 * exercises that site directly rather than only the shared {@code SessionService} helper that
 * populates the session map ({@code SessionServiceCanonicalUsernameTest} already covers that half)
 * — the bug this closes lives at the READ site, not just the write site.
 *
 * <p>It must read {@code "principal"} (the ORIGINAL, as-typed spelling) — NOT {@code "username"}
 * (the canonicalised/lower-cased ACL identity) — because a case-sensitive warehouse login (e.g.
 * {@code JSmith}) must see exactly what the user typed. It falls back to {@code "username"} only
 * for a session minted before the F3 split (or a delegated {@code runAs} session, which mirrors
 * both keys to the same value).
 *
 * <p>{@code handlePassThrough} is private, and IS the call site under test (not a shared helper),
 * so invoking it via reflection is the correct wiring test here — saiku-web has no Mockito; hand
 * fakes/reflection only, matching the convention already used elsewhere in this fix (e.g.
 * {@code FilesystemRepositoryManagerCaseOwnerTest} reflects into a package-private constructor).
 */
public class SecurityAwareConnectionManagerPassThroughTest {

    @Test
    public void passThrough_uses_principal_not_canonical_username() throws Exception {
        Map<String, Object> session = new HashMap<>();
        session.put("username", "jsmith"); // canonicalised ACL/home identity
        session.put("principal", "JSmith"); // original, case-sensitive warehouse login

        SaikuDatasource result = invokeHandlePassThrough(session, "s3cret".toCharArray());

        assertEquals(
                "pass-through must forward the typed principal spelling, not the canonical username",
                "JSmith",
                result.getProperties().getProperty("username"));
        assertEquals("s3cret", result.getProperties().getProperty("password"));
    }

    /**
     * A session minted before the F3 split (or a delegated {@code runAs} session) carries only
     * {@code "username"} — pass-through must still resolve a credential from it rather than
     * silently forwarding {@code null} (which would return a null datasource and break the
     * connection instead of degrading to a working — if less precise — credential).
     */
    /** saiku#2341: a stray "password" in the generic session map is never forwarded to the warehouse. */
    @Test
    public void passThrough_ignores_password_in_session_map() throws Exception {
        Map<String, Object> session = new HashMap<>();
        session.put("username", "jsmith");
        session.put("password", "from-the-map");

        SaikuDatasource result = invokeHandlePassThrough(session);

        assertNull(result.getProperties().getProperty("password"));
    }

    @Test
    public void passThrough_falls_back_to_username_when_principal_absent() throws Exception {
        Map<String, Object> session = new HashMap<>();
        session.put("username", "legacyuser");

        SaikuDatasource result = invokeHandlePassThrough(session);

        assertEquals("legacyuser", result.getProperties().getProperty("username"));
    }

    @Test
    public void passThrough_returns_null_when_neither_identity_present() throws Exception {
        SaikuDatasource result = invokeHandlePassThrough(new HashMap<>());
        assertNull("no identity in session -> no datasource to connect with", result);
    }

    @Test
    public void passThrough_does_not_change_the_shared_datasource() throws Exception {
        Properties props = new Properties();
        props.setProperty("username", "stored");
        props.setProperty("password", "stored-password");
        props.setProperty("location", "jdbc:x");
        SaikuDatasource shared = new SaikuDatasource("ds", SaikuDatasource.Type.OLAP, props);
        Properties before = (Properties) props.clone();

        SaikuDatasource first = invokeHandlePassThrough(Map.of("username", "first"), "one".toCharArray(), shared);
        assertEquals("the shared instance stays as it is", before, shared.getProperties());
        SaikuDatasource second = invokeHandlePassThrough(Map.of("username", "second"), null, shared);

        assertEquals("one", first.getProperties().getProperty("password"));
        assertEquals("first", first.getProperties().getProperty("username"));
        assertEquals("jdbc:x", second.getProperties().getProperty("location"));
        assertNull(
                "a user without a credential gets no other password",
                second.getProperties().getProperty("password"));
    }

    private static SaikuDatasource invokeHandlePassThrough(Map<String, Object> session) throws Exception {
        return invokeHandlePassThrough(session, null);
    }

    private static SaikuDatasource invokeHandlePassThrough(Map<String, Object> session, char[] credential)
            throws Exception {
        return invokeHandlePassThrough(
                session, credential, new SaikuDatasource("ds", SaikuDatasource.Type.OLAP, new Properties()));
    }

    private static SaikuDatasource invokeHandlePassThrough(
            Map<String, Object> session, char[] credential, SaikuDatasource datasource) throws Exception {
        SecurityAwareConnectionManager mgr = new SecurityAwareConnectionManager();
        mgr.setSessionService(new FakeSessionService(session, credential));

        Method m = SecurityAwareConnectionManager.class.getDeclaredMethod("handlePassThrough", SaikuDatasource.class);
        m.setAccessible(true);
        return (SaikuDatasource) m.invoke(mgr, datasource);
    }

    /** Minimal ISessionService fake — handlePassThrough only reads getAllSessionObjects(). */
    private static final class FakeSessionService implements ISessionService {
        private final Map<String, Object> session;

        private final char[] credential;

        FakeSessionService(Map<String, Object> session, char[] credential) {
            this.session = session;
            this.credential = credential;
        }

        @Override
        public char[] passthroughCredential() {
            return credential;
        }

        @Override
        public Map<String, Object> getAllSessionObjects() {
            return session;
        }

        @Override
        public Map<String, Object> login(HttpServletRequest req, String username, String password) {
            return null;
        }

        @Override
        public void logout(HttpServletRequest req) {}

        @Override
        public void authenticate(HttpServletRequest req, String username, String password) {}

        @Override
        public Map<String, Object> getSession() {
            return session;
        }

        @Override
        public void clearSessions(HttpServletRequest req, String username, String password) {}
    }
}
