/*
 *   Copyright 2012 OSBI Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package org.saiku.web.service;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.apache.commons.lang3.StringUtils;
import org.saiku.repository.ScopedRepo;
import org.saiku.service.ISessionService;
import org.saiku.service.util.security.Usernames;
import org.saiku.service.util.security.authorisation.AuthorisationPredicate;
import org.saiku.web.security.account.AccountStatusFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.context.request.RequestContextHolder;

public class SessionService implements ISessionService, AccountStatusFilter.SessionHooks {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    private AuthenticationManager authenticationManager;
    private AuthorisationPredicate authorisationPredicate;
    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    private final Map<Object, Map<String, Object>> sessionHolder = new ConcurrentHashMap<>();

    /**
     * saiku#2341: the login password, kept ONLY for datasources with {@code security.type=passthrough}
     * (which forward the user's own credentials to the warehouse). It lives outside {@link #sessionHolder}
     * so {@link #getAllSessionObjects()} (read by ~20 callers that only need username/roles) can never
     * hand it out, as {@code char[]} so it can be zeroed, and is wiped on logout, re-login, and when the
     * HTTP session ends ({@link #httpSessionDestroyed(String)}).
     */
    private final Map<Object, char[]> passthroughSecrets = new ConcurrentHashMap<>();

    /**
     * The HTTP sessions each principal is logged in with (saiku#2751). The record and the credential
     * above are shared by all of them, so they go when the last one ends. Guarded by itself.
     */
    private final Map<Object, Set<String>> logins = new HashMap<>();

    /** Operator switch: {@code -Dsaiku.passthrough.retainCredential=false} never keeps the password (no pass-through datasources). */
    static final String RETAIN_CREDENTIAL_PROPERTY = "saiku.passthrough.retainCredential";

    /**
     * Whether to keep the credential for pass-through. Defaults to keeping it: the datasource list is
     * workspace- and role-scoped, so it cannot be consulted reliably at login, and guessing wrong would
     * silently break pass-through connections.
     */
    private volatile BooleanSupplier passthroughRequired =
            () -> !"false".equalsIgnoreCase(System.getProperty(RETAIN_CREDENTIAL_PROPERTY));

    /**
     * saiku#1859 — {@link HttpSession} attribute holding the Saiku session map (username,
     * roles, sessionid, ...) so it travels with the container session.
     *
     * <p>{@link #sessionHolder} is per-JVM state on a singleton bean, so a restart (or an
     * upgrade, or a container stop) empties it. The launcher's Jetty {@code
     * FileSessionDataStore} does persist the HTTP session — Spring Security's {@code
     * SPRING_SECURITY_CONTEXT} included — but Saiku read every "who is this request" answer
     * ({@link #getSession()}, {@link #getAllSessionObjects()}) from this in-memory map only, so
     * after a restart every authenticated request came back "anonymous" to the application even
     * though the container still considered it authenticated: the SPA's {@code GET
     * /rest/saiku/session} returned {@code {}}, which {@code saiku-ui}'s {@code
     * getCurrentSession()} treats as no session, and the user got the "Session ended" modal. The
     * password is deliberately NOT mirrored here — see {@link #persistSessionMap}.
     */
    static final String SESSION_MAP_ATTRIBUTE = "org.saiku.session.OBJECTS";

    private Boolean anonymous = false;
    private ScopedRepo sessionRepo;
    private Boolean orbisAuthEnabled = false;

    public void setAllowAnonymous(Boolean allow) {
        this.anonymous = allow;
    }

    /* (non-Javadoc)
     * @see org.saiku.web.service.ISessionService#setAuthenticationManager(org.springframework.security.authentication.AuthenticationManager)
     */
    public void setAuthenticationManager(AuthenticationManager auth) {
        this.authenticationManager = auth;
    }

    public void setAuthorisationPredicate(AuthorisationPredicate authorisationPredicate) {
        this.authorisationPredicate = authorisationPredicate;
    }

    /* (non-Javadoc)
     * @see org.saiku.web.service.ISessionService#login(jakarta.servlet.http.HttpServletRequest, java.lang.String, java.lang.String)
     */
    public Map<String, Object> login(HttpServletRequest req, String username, String password) {
        // saiku#2524: NO session is created before authentication succeeds. This used to
        // call req.getSession(true) up front, so every refused login attempt (bad
        // password, unauthorised user) minted an empty container session that the
        // launcher then persisted to <saiku-home>/sessions/ for seven days — a
        // caller-controlled disk/heap filler at the rate-limit floor. The session is
        // created in the success branch below, after authenticate() has thrown past the
        // failures and the authorisation predicate has passed.
        if (authenticationManager != null) {
            authenticate(req, username, password);
        }
        if (SecurityContextHolder.getContext() != null
                && SecurityContextHolder.getContext().getAuthentication() != null) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();

            if (authorisationPredicate.isAuthorised(auth)) {
                Object p = auth.getPrincipal();
                // saiku#1165: defeat session fixation. Now that authentication has
                // succeeded, rotate the HTTP session id so any pre-auth id an
                // attacker may have planted in the victim's browser is discarded.
                // changeSessionId() keeps the session's attributes (including the
                // SecurityContext saved during authenticate()) and reissues the
                // JSESSIONID cookie with the new id. This manual login flow bypasses
                // Spring Security's SessionAuthenticationStrategy, so we rotate here.
                // saiku#2524: the container session is created HERE — authentication has
                // succeeded and the authorisation predicate has passed. (For a real login
                // authenticate()'s saveContext has already materialised it; for a
                // manager-less anonymous login this is the first touch.)
                HttpSession session = ((HttpServletRequest) req).getSession(true);
                String previousId = session.getId();
                try {
                    req.changeSessionId();
                } catch (IllegalStateException noSession) {
                    // No active session to rotate (shouldn't happen after getSession
                    // above) — nothing to fix; continue.
                    log.debug("Session id rotation skipped: no active session", noSession);
                }
                createSession(auth, username, password);
                if (previousId != null && !previousId.equals(session.getId())) {
                    // This browser was already logged in, and its earlier login ends here.
                    httpSessionDestroyed(previousId);
                }
                Map<String, Object> created = sessionHolder.get(p);
                return created == null ? null : withoutSecrets(created);
            } else {
                log.info(username + " failed authorisation. Rejecting login");
                throw new RuntimeException("Authorisation failed for: " + username);
            }
        }
        return new HashMap<>();
    }

    private void createSession(Authentication auth, String username, String password) {

        if (auth == null || !auth.isAuthenticated()) {
            return;
        }

        boolean isAnonymousUser = (auth instanceof AnonymousAuthenticationToken);
        Object p = auth.getPrincipal();
        String authUser = getUsername(p);
        boolean isAnonymous = (isAnonymousUser || StringUtils.equals("anonymousUser", authUser));
        boolean isAnonOk = (!isAnonymous || (isAnonymous && anonymous));

        if (isAnonOk && auth.isAuthenticated() && p != null) {
            Map<String, Object> existing = rememberLogin(p, isAnonymous ? null : password);
            if (existing != null) {
                // Every HTTP session carries its own copy, so it can outlive the login that made it.
                persistSessionMap(existing);
                return;
            }
            Map<String, Object> session = new HashMap<>();

            if (isAnonymous) {
                log.debug("Creating Session for Anonymous User");
            }

            // saiku#1907 (CWE-178): the account store matches usernames case-insensitively,
            // so a case-variant login ("Admin" vs "admin") is the same account. We keep TWO
            // identities in the session:
            //  - "username": the CANONICAL ACL/home identity (lower-cased via Usernames), so
            //    ownership and the /homes/<user> path resolve to ONE value regardless of the
            //    case typed. Previously the RAW submitted string was stored, so "Admin" got a
            //    distinct principal + home from "admin", desynchronising ownership.
            //  - "principal": the username AS THE USER TYPED IT (the submitted string, falling back
            //    to the authenticated principal), used verbatim for datasource pass-through
            //    warehouse credentials (F3). This is the correct back-compat choice: pass-through
            //    forwards exactly what the user entered, so a case-sensitive warehouse login
            //    (JSmith) authenticates — lower-casing it (jsmith) would break it. It intentionally
            //    matches the pre-fix behaviour (which stored the typed string in "username").
            // Anonymous keeps its exact well-known name (no home/ownership semantics attach).
            String principalSpelling = StringUtils.isNotBlank(username) ? username : authUser;
            String canonicalUser = StringUtils.isNotBlank(authUser) ? authUser : username;
            if (canonicalUser != null && !isAnonymous) {
                canonicalUser = Usernames.canonicalize(canonicalUser);
            }
            session.put("username", canonicalUser);
            if (principalSpelling != null) {
                session.put("principal", principalSpelling);
            }
            session.put("sessionid", UUID.randomUUID().toString());
            session.put(
                    "authid", RequestContextHolder.currentRequestAttributes().getSessionId());
            List<String> roles = new ArrayList<>();
            for (GrantedAuthority ga :
                    SecurityContextHolder.getContext().getAuthentication().getAuthorities()) {
                roles.add(ga.getAuthority());
            }
            session.put("roles", roles);

            sessionHolder.put(p, session);
            persistSessionMap(session);
        }
    }

    /**
     * saiku#1859 — mirror the freshly created session map onto the {@link HttpSession} so the
     * container's session store carries it across a restart.
     *
     * <p>The {@code password} entry (datasource pass-through warehouse credentials, F3) is
     * stripped: this map is written to disk by Jetty's {@code FileSessionDataStore}, and a
     * warehouse password has no business being persisted at rest. After a restart a pass-through
     * datasource simply has no credential until the user signs in again — the same position they
     * are in today, since the in-memory map dies with the JVM.
     */
    private void persistSessionMap(Map<String, Object> session) {
        HttpSession httpSession = currentHttpSession();
        if (httpSession == null) {
            return;
        }
        try {
            Map<String, Object> persistable = new HashMap<>(session);
            persistable.remove("password"); // belt and braces: no code puts one here any more (saiku#2341)
            httpSession.setAttribute(SESSION_MAP_ATTRIBUTE, persistable);
        } catch (RuntimeException e) {
            // A container that refuses the attribute (e.g. a non-serializable value under a
            // passivation-capable store) must not fail the login — the in-memory map still
            // serves this JVM, we just lose restart-survival for it.
            log.warn("Could not persist the Saiku session map onto the HTTP session", e);
        }
    }

    /**
     * saiku#1859 — resolve the Saiku session map for the current authentication, rehydrating it
     * from the {@link HttpSession} when the in-memory {@link #sessionHolder} doesn't know the
     * principal.
     *
     * <p>This is the "after a restart" path: the container restored the session (and with it
     * Spring Security's authentication), but this JVM has never seen this principal. The stored
     * identity must match the authenticated principal or the map is discarded — a map whose
     * {@code username} disagrees with the {@code Authentication} would otherwise hand one
     * account another account's home/ACL scope.
     *
     * @return the session map, or {@code null} when there is no session for this principal
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> resolveSessionMap(Authentication auth) {
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()) {
            return null;
        }
        Object principal = auth.getPrincipal();
        if (principal == null) {
            return null;
        }
        Map<String, Object> cached = sessionHolder.get(principal);
        if (cached != null) {
            return cached;
        }

        HttpSession httpSession = currentHttpSession();
        if (httpSession == null) {
            return null;
        }
        Object stored;
        try {
            stored = httpSession.getAttribute(SESSION_MAP_ATTRIBUTE);
        } catch (RuntimeException e) {
            log.debug("Could not read the persisted Saiku session map", e);
            return null;
        }
        if (!(stored instanceof Map)) {
            return null;
        }

        Map<String, Object> restored = new HashMap<>((Map<String, Object>) stored);
        Object storedUsername = restored.get("username");
        String authenticatedUser = getUsername(principal);
        String canonicalStored = storedUsername == null ? null : Usernames.canonicalize(storedUsername.toString());
        String canonicalAuthenticated = authenticatedUser == null ? null : Usernames.canonicalize(authenticatedUser);
        if (canonicalStored == null || !canonicalStored.equals(canonicalAuthenticated)) {
            log.warn(
                    "Discarding restored Saiku session: stored identity '{}' does not match the authenticated principal '{}'",
                    storedUsername,
                    authenticatedUser);
            return null;
        }

        synchronized (logins) {
            logins.computeIfAbsent(principal, k -> new HashSet<>()).add(httpSession.getId());
            Map<String, Object> raced = sessionHolder.putIfAbsent(principal, restored);
            return raced != null ? raced : restored;
        }
    }

    /** @return the current request's {@link HttpSession}, or {@code null} outside a request */
    private HttpSession currentHttpSession() {
        if (sessionRepo == null) {
            return null;
        }
        try {
            return sessionRepo.getSession();
        } catch (RuntimeException e) {
            log.debug("No HTTP session bound to the current request", e);
            return null;
        }
    }

    private String getUsername(Object p) {

        if (p instanceof UserDetails) {
            return ((UserDetails) p).getUsername();
        }
        return p.toString();
    }

    /* (non-Javadoc)
     * @see org.saiku.web.service.ISessionService#logout(jakarta.servlet.http.HttpServletRequest)
     */
    public void logout(HttpServletRequest req) {
        if (SecurityContextHolder.getContext() != null
                && SecurityContextHolder.getContext().getAuthentication() != null) {
            Object p = SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            HttpSession ending = req.getSession(false);
            endLogin(p, ending == null ? null : ending.getId());
        }

        SecurityContextHolder.getContext().setAuthentication(null);
        SecurityContextHolder.clearContext();

        HttpSession session = req.getSession(false);

        if (session != null && !orbisAuthEnabled) { // Just invalidate if not under orbis authentication workflow
            session.invalidate();
        }
    }

    /* (non-Javadoc)
     * @see org.saiku.web.service.ISessionService#authenticate(jakarta.servlet.http.HttpServletRequest, java.lang.String, java.lang.String)
     */
    public void authenticate(HttpServletRequest req, String username, String password) {
        try {
            UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(username, password);
            token.setDetails(new WebAuthenticationDetails(req));
            Authentication authentication = this.authenticationManager.authenticate(token);
            log.debug("Logging in with [{}]", authentication.getPrincipal());
            SecurityContext context = SecurityContextHolder.getContext();
            context.setAuthentication(authentication);
            jakarta.servlet.http.HttpServletResponse res =
                    ((org.springframework.web.context.request.ServletRequestAttributes)
                                    RequestContextHolder.currentRequestAttributes())
                            .getResponse();
            securityContextRepository.saveContext(context, req, res);
        } catch (BadCredentialsException bd) {
            throw new RuntimeException("Authentication failed for: " + username, bd);
        }
    }

    /* (non-Javadoc)
     * @see org.saiku.web.service.ISessionService#getSession(jakarta.servlet.http.HttpServletRequest)
     */
    public Map<String, Object> getSession() {
        if (SecurityContextHolder.getContext() != null
                && SecurityContextHolder.getContext().getAuthentication() != null) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            // saiku#1859: rehydrates from the HTTP session when this JVM has never seen the
            // principal (a restart / upgrade), which is what keeps a persisted, still-valid
            // JSESSIONID logged in instead of bouncing the user to the login screen.
            Map<String, Object> current = resolveSessionMap(auth);
            if (current != null) {
                Map<String, Object> r = withoutSecrets(current);

                if (!r.containsKey("sessionid")) {
                    r.put("sessionid", UUID.randomUUID().toString());
                }

                return r;
            }
        }

        return new HashMap<>();
    }

    public Map<String, Object> getAllSessionObjects() {
        if (SecurityContextHolder.getContext() != null
                && SecurityContextHolder.getContext().getAuthentication() != null) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            // createSession(auth, null, null);
            // saiku#1859: same rehydration as getSession() — this is the map every REST
            // resource reads "username" from, so an empty one after a restart meant a
            // signed-in user resolved to no user at all.
            Map<String, Object> current = resolveSessionMap(auth);
            if (current != null) {
                return withoutSecrets(current);
            }
        }
        return new HashMap<>();
    }

    /**
     * A copy of the session map that can never carry a secret, whatever put it there: the
     * pass-through password (saiku#2341) and the servlet session id (saiku#2546). The session
     * cookie is {@code HttpOnly}, so script can never read it — and the same value must not be
     * readable from {@code GET /rest/saiku/session} either. The id stays in the internal maps
     * ({@code sessionHolder}, the persisted copy); {@link #httpSessionDestroyed(String)} still
     * matches on it.
     */
    private static Map<String, Object> withoutSecrets(Map<String, Object> session) {
        Map<String, Object> copy = new HashMap<>(session);
        copy.remove("password");
        copy.remove("authid");
        return copy;
    }

    /**
     * The current user's login password for a pass-through datasource, or {@code null} when none is held.
     * The ONLY way to read it (saiku#2341). The returned array is the live, wipeable copy: callers must
     * not retain or modify it.
     */
    @Override
    public char[] passthroughCredential() {
        if (SecurityContextHolder.getContext() == null) return null;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || auth.getPrincipal() == null) {
            return null;
        }
        return passthroughSecrets.get(auth.getPrincipal());
    }

    void setPassthroughRequired(BooleanSupplier passthroughRequired) {
        if (passthroughRequired != null) {
            this.passthroughRequired = passthroughRequired;
        }
    }

    /** Replace (never keep) the cached credential for this principal, when a pass-through datasource needs it. */
    private void rememberPassthroughSecret(Object principal, String password) {
        char[] replacement = null;
        if (StringUtils.isNotBlank(password) && isPassthroughRequired()) {
            replacement = password.toCharArray();
        }
        char[] previous = replacement == null
                ? passthroughSecrets.remove(principal)
                : passthroughSecrets.put(principal, replacement);
        wipe(previous);
        Map<String, Object> existing = sessionHolder.get(principal);
        if (existing != null) {
            // the entry now belongs to this login's HTTP session, so ending it ends the credential
            existing.put(
                    "authid", RequestContextHolder.currentRequestAttributes().getSessionId());
        }
    }

    private boolean isPassthroughRequired() {
        try {
            return passthroughRequired.getAsBoolean();
        } catch (RuntimeException e) {
            log.debug("Could not tell whether a pass-through datasource exists; keeping the credential", e);
            return true;
        }
    }

    /** The principal's record from another login that is still active, or null. */
    private Map<String, Object> rememberLogin(Object principal, String password) {
        synchronized (logins) {
            logins.computeIfAbsent(principal, k -> new HashSet<>())
                    .add(RequestContextHolder.currentRequestAttributes().getSessionId());
            rememberPassthroughSecret(principal, password);
            return sessionHolder.get(principal);
        }
    }

    /** One login ended. The record and the credential stay while the principal has another. */
    private void endLogin(Object principal, String httpSessionId) {
        synchronized (logins) {
            Set<String> active = logins.get(principal);
            if (active != null) {
                active.remove(httpSessionId);
                if (!active.isEmpty()) {
                    return;
                }
            }
            forgetPrincipal(principal);
        }
    }

    private void forgetPrincipal(Object principal) {
        synchronized (logins) {
            logins.remove(principal);
            sessionHolder.remove(principal);
            wipe(passthroughSecrets.remove(principal));
        }
    }

    private static void wipe(char[] secret) {
        if (secret != null) Arrays.fill(secret, '\0');
    }

    /**
     * An HTTP session ended (logout elsewhere, idle timeout, container shutdown): drop the Saiku session
     * entry that belongs to it and zero its pass-through credential, so nothing outlives the login (saiku#2341).
     */
    public void httpSessionDestroyed(String httpSessionId) {
        if (httpSessionId == null) return;
        List<Object> principals = new ArrayList<>();
        synchronized (logins) {
            logins.forEach((principal, ids) -> {
                if (ids.contains(httpSessionId)) principals.add(principal);
            });
        }
        for (Object principal : principals) {
            endLogin(principal, httpSessionId);
        }
    }

    /**
     * Execute {@code action} as if {@code username} (granted {@code roles}) were
     * the authenticated principal, restoring the prior state in a {@code finally}.
     *
     * <p>For server-initiated <b>delegated</b> execution ONLY — issue #941 share
     * links run an account-free guest's tile query under the share owner's data
     * scope, which spans two mechanisms: the Mondrian connection role (read from
     * {@link SecurityContextHolder}) and the JCR file ACL (read from the session
     * map via {@link #getAllSessionObjects()}). This sets both for the duration
     * and removes them after, so no impersonated identity leaks past the call.
     * Never call this from a path driven by untrusted input that picks the
     * username/roles — the share-link path derives them from a server-held token
     * minted by someone who already had GRANT.
     */
    public <T> T runAs(String username, List<String> roles, java.util.function.Supplier<T> action) {
        // saiku#2520: the caller may hold a session-backed SecurityContext (a logged-in
        // cookie) — getContext() then returns the object stored in the HttpSession, and
        // mutating it would publish the delegated identity to the session, so every other
        // request sharing that cookie would act as `username` (and, once the session also
        // held it, would survive this call entirely). Install the delegated identity in a
        // FRESH context object and restore the prior context OBJECT afterwards; the
        // session-stored context is never touched, so a concurrent cookie-only request keeps
        // its own identity for the whole duration of the delegated call.
        SecurityContext priorContext = SecurityContextHolder.getContext();
        List<GrantedAuthority> auths = new ArrayList<>();
        if (roles != null) {
            for (String r : roles) {
                auths.add(new SimpleGrantedAuthority(r));
            }
        }
        PreAuthenticatedAuthenticationToken owner = new PreAuthenticatedAuthenticationToken(username, null, auths);
        Object principal = owner.getPrincipal();
        boolean addedSession = false;
        try {
            SecurityContext ownerContext = SecurityContextHolder.createEmptyContext();
            ownerContext.setAuthentication(owner);
            SecurityContextHolder.setContext(ownerContext);
            if (principal != null && !sessionHolder.containsKey(principal)) {
                Map<String, Object> sess = new HashMap<>();
                sess.put("username", username);
                // saiku#1907 F3: mirror the login session shape so pass-through (which reads
                // "principal") still resolves under delegated execution.
                sess.put("principal", username);
                sess.put("roles", roles == null ? new ArrayList<>() : new ArrayList<>(roles));
                sessionHolder.put(principal, sess);
                addedSession = true;
            }
            return action.get();
        } finally {
            if (addedSession) {
                sessionHolder.remove(principal);
            }
            SecurityContextHolder.setContext(priorContext);
        }
    }

    public void clearSessions(HttpServletRequest req, String username, String password) throws Exception {
        if (authenticationManager != null) {
            authenticate(req, username, password);
        }
        if (SecurityContextHolder.getContext() != null
                && SecurityContextHolder.getContext().getAuthentication() != null) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            Object p = auth.getPrincipal();
            forgetPrincipal(p);
            // saiku#1859: drop the mirrored copy too, so a cleared session can't be rehydrated
            // back out of the container session by resolveSessionMap().
            HttpSession httpSession = currentHttpSession();
            if (httpSession != null) {
                try {
                    httpSession.removeAttribute(SESSION_MAP_ATTRIBUTE);
                } catch (RuntimeException e) {
                    log.debug("Could not clear the persisted Saiku session map", e);
                }
            }
        }
    }

    /** saiku#2345: the account was disabled in the managed store; end this login now. */
    @Override
    public void onDisabled(HttpServletRequest req) {
        logout(req);
    }

    /** saiku#2345: the account was demoted; the cached session roles must not keep advertising the old ones. */
    @Override
    public void onDemoted(Authentication reduced) {
        Map<String, Object> cached = reduced == null ? null : sessionHolder.get(reduced.getPrincipal());
        if (cached == null) {
            return;
        }
        List<String> roles = new ArrayList<>();
        for (GrantedAuthority ga : reduced.getAuthorities()) {
            roles.add(ga.getAuthority());
        }
        cached.put("roles", roles);
    }

    public void setSessionRepo(org.saiku.repository.ScopedRepo sessionRepo) {
        this.sessionRepo = sessionRepo;
    }

    public Boolean isOrbisAuthEnabled() {
        return orbisAuthEnabled;
    }

    public void setOrbisAuthEnabled(Boolean orbisAuthEnabled) {
        this.orbisAuthEnabled = orbisAuthEnabled;
    }
}
