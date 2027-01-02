/*
 *   Copyright 2026 Spicule Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 */
package org.saiku.service.async;

import jakarta.annotation.PreDestroy;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.olap4j.CellSet;
import org.saiku.olap.query2.ThinQuery;
import org.saiku.service.olap.ThinQueryService;
import org.saiku.service.util.FailureText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Wraps {@link ThinQueryService} with a fire-and-poll asynchronous execution
 * lifecycle so clients can kick off long-running MDX queries, poll for status,
 * then stream the result only when it's ready.
 *
 * <p>Threading model:
 * <ul>
 *   <li>A {@link ThreadPoolExecutor} (default 4/16/200) runs the actual OLAP
 *       work off-request-thread.</li>
 *   <li>A scheduled sweeper evicts completed handles: those whose result was
 *       already fetched and are &gt;5 min idle, or (failsafe) any handle
 *       terminal for &gt;30 min.</li>
 *   <li>Cancellation interrupts the future and best-effort cancels the OLAP
 *       statement via {@link ThinQueryService#cancel(String)} (off the caller
 *       thread to avoid blocking the request).</li>
 * </ul>
 *
 * <p>The synchronous {@code /execute} path is untouched — this class does not
 * sit in the middle of it.
 */
public class AsyncQueryService {

    private static final Logger log = LoggerFactory.getLogger(AsyncQueryService.class);

    private static final long SWEEP_PERIOD_SECONDS = 60L;
    private static final long IDLE_AFTER_FETCH_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long IDLE_FAILSAFE_MS = TimeUnit.MINUTES.toMillis(30);

    private ThinQueryService thinQueryService;

    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService sweeper;
    /**
     * Dedicated single-thread executor for best-effort statement cancels.
     * Keeping this off the main work executor means a saturated queue can't
     * prevent us from tearing down a running MDX statement — the whole point
     * of cancel() is to drain the work, so it must never queue behind it.
     */
    private final ExecutorService cancelExecutor;

    private final ConcurrentHashMap<String, AsyncQueryHandle> handles = new ConcurrentHashMap<>();

    public AsyncQueryService() {
        this(defaultExecutor());
    }

    public AsyncQueryService(ThreadPoolExecutor executor) {
        this.executor = executor;
        this.sweeper = Executors.newSingleThreadScheduledExecutor(namedDaemon("saiku-async-sweeper"));
        this.sweeper.scheduleAtFixedRate(this::sweep, SWEEP_PERIOD_SECONDS, SWEEP_PERIOD_SECONDS, TimeUnit.SECONDS);
        this.cancelExecutor = Executors.newSingleThreadExecutor(namedDaemon("saiku-async-cancel"));
    }

    public void setThinQueryService(ThinQueryService thinQueryService) {
        this.thinQueryService = thinQueryService;
    }

    public ThinQueryService getThinQueryService() {
        return thinQueryService;
    }

    /**
     * Resolve the concrete {@link ThinQueryService} instance behind {@link #thinQueryService},
     * unwrapping a Spring scoped proxy when present. Called on the request thread (where the
     * 'session' scope is active) so the worker can invoke the concrete session bean directly
     * instead of resolving a session-scoped proxy off-thread — see {@link #submit(ThinQuery,
     * RequestAttributes)}.
     *
     * <p>When {@link #thinQueryService} is a plain instance (standalone tests, or non-session
     * wiring) it is returned unchanged. If proxy unwrapping fails for any reason we fall back to the
     * proxy so behaviour is never worse than before this fix (the worker then still attempts
     * resolution via the propagated {@link RequestAttributes}).
     */
    private ThinQueryService resolveThinQueryTarget() {
        ThinQueryService tqs = this.thinQueryService;
        if (tqs instanceof org.springframework.aop.framework.Advised advised) {
            try {
                Object target = advised.getTargetSource().getTarget();
                if (target instanceof ThinQueryService concrete) {
                    return concrete;
                }
            } catch (Exception e) {
                log.debug("Could not pre-resolve ThinQueryService target on request thread: {}", e.toString());
            }
        }
        return tqs;
    }

    private static ThreadPoolExecutor defaultExecutor() {
        ThreadPoolExecutor tpe = new ThreadPoolExecutor(
                4, 16, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(200), namedDaemon("saiku-async-query"));
        tpe.allowCoreThreadTimeOut(false);
        return tpe;
    }

    private static ThreadFactory namedDaemon(final String base) {
        final AtomicInteger seq = new AtomicInteger(0);
        return r -> {
            Thread t = new Thread(r, base + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /**
     * Submit a query for async execution. Returns immediately with a handle
     * whose status is {@code PENDING} until the worker picks it up.
     *
     * <p>saiku#1968 (CWE-863) fail-closed: this overload captures the caller's Spring
     * {@link RequestAttributes} itself and delegates to {@link #submit(ThinQuery, RequestAttributes)},
     * so the worker ALWAYS binds request attributes when the caller has any. That keeps
     * {@code SecurityAwareConnectionManager}'s "genuinely context-free caller" start-up carve-out
     * (which exempts {@code principal == null && RequestContextHolder.getRequestAttributes() == null}
     * from the deny) from ever engaging on an async path invoked from a live request: a non-admin
     * with no cube role is then DENIED, not silently granted Mondrian root. (When invoked with no
     * bound request at all — a genuinely context-free caller, of which there are no async ones today —
     * both attrs and principal are null and the start-up exemption applies exactly as #1968 intends.)
     */
    public AsyncQueryHandle submit(final ThinQuery query) {
        return submit(query, RequestContextHolder.getRequestAttributes());
    }

    /**
     * Submit a query for async execution, propagating the caller's Spring
     * {@link RequestAttributes} to the worker thread and executing against the
     * concrete session-scoped {@link ThinQueryService} target resolved on the
     * submitting request thread (see {@link #resolveThinQueryTarget()}).
     *
     * <p>{@link #thinQueryService} is a session-scoped bean in the default webapp wiring, and the
     * executor runs on a pool thread with no active Spring 'session' scope. Resolving the scoped
     * proxy off-thread — even with the caller's {@link RequestAttributes} propagated — is unreliable
     * once the submitting HTTP request has completed (we return 202 immediately and the container
     * recycles the request), throwing "Scope 'session' is not active for the current thread". So we
     * bind the already-resolved concrete instance for the worker to use; the propagated
     * {@link RequestAttributes} remain as a harmless fallback for any request/session lookup the
     * query path might still make. The {@link SecurityContext} propagation below is what keeps role
     * resolution correct on the worker (saiku#1968).
     *
     * <p>The session is also obtained here, on the calling thread, so the propagated attributes
     * cache it: any session lookup the query path makes through them after the request has
     * completed then resolves through the cached session instead of failing.
     */
    public AsyncQueryHandle submit(final ThinQuery query, final RequestAttributes requestAttributes) {
        if (thinQueryService == null) {
            throw new IllegalStateException("AsyncQueryService.thinQueryService not wired — cannot submit");
        }
        if (requestAttributes != null) {
            requestAttributes.getSessionId();
        }
        final String id = UUID.randomUUID().toString();
        final AsyncQueryHandle handle = new AsyncQueryHandle(id, query, currentPrincipal());
        handles.put(id, handle);

        // saiku#1968 (CWE-863): capture the caller's Spring SecurityContext on THIS (request)
        // thread and re-establish it on the worker. The executor thread has no security context of
        // its own, so without this getSpringRoles() would be empty on the worker and
        // SecurityAwareConnectionManager.applySecurity() would resolve to no role → Mondrian root
        // (full access) for any async caller. Propagating it also fixes ThinQueryService's
        // role-aware cellset cache key, which otherwise caches a root result under an empty-role
        // key. The pool reuses threads, so we clear the context in a finally to prevent it leaking
        // into the next task. (SecurityContextHolder default mode is thread-local, not inheritable,
        // and pooled threads defeat inheritable-thread-local anyway, so a manual capture/set/clear
        // is required — there is no DelegatingSecurityContextExecutor in the wiring.)
        final SecurityContext capturedSecurityContext = SecurityContextHolder.getContext();

        // Resolve the concrete session-scoped ThinQueryService target on THIS (request) thread,
        // where the Spring 'session' scope is genuinely active, and hand that concrete instance to
        // the worker. In the default webapp wiring thinQueryService is a session-scoped CGLIB
        // scoped-proxy; the worker runs on a pooled executor thread with NO active session scope.
        // Propagating the caller's RequestAttributes (below) is not enough to resolve the proxy
        // off-thread: the ServletRequestAttributes is bound to the *submitting HTTP request*, and
        // once that request completes (we return 202 immediately) the servlet container recycles it,
        // so a later session lookup through it throws "Scope 'session' is not active for the current
        // thread" and the async query ends FAILED instead of DONE. Binding the already-resolved
        // instance here means the worker never touches the session scope. ThinQueryService's own
        // collaborators (olapDiscoverService, queryCache, userService, queryCoalescer,
        // ossieQueryService) are all singletons, so execute() resolves nothing session-scoped on the
        // worker. Role resolution is unaffected: it reads the propagated SecurityContext at
        // execute() time via userService (SecurityContextHolder), so #1968's guarantee is intact.
        final ThinQueryService resolvedThinQueryService = resolveThinQueryTarget();
        // Stash the resolved concrete instance so the off-thread cancel path can close the OLAP
        // statement against the same session bean rather than re-resolving a session-scoped proxy on
        // a pool thread with no active session scope (which would throw and silently no-op).
        handle.setResolvedThinQueryService(resolvedThinQueryService);

        final CompletableFuture<CellSet> fut;
        try {
            fut = CompletableFuture.supplyAsync(
                    () -> {
                        RequestAttributes previous = RequestContextHolder.getRequestAttributes();
                        if (requestAttributes != null) {
                            RequestContextHolder.setRequestAttributes(requestAttributes, true);
                        }
                        SecurityContextHolder.setContext(capturedSecurityContext);
                        try {
                            handle.compareAndSetStatus(
                                    AsyncQueryHandle.Status.PENDING, AsyncQueryHandle.Status.RUNNING);
                            resolvedThinQueryService.execute(query);
                            // ThinQueryService.execute stashes the CellSet into its
                            // per-query context keyed by the query name; fetch it.
                            return resolvedThinQueryService
                                    .getContext(query.getName())
                                    .getOlapResult();
                        } finally {
                            SecurityContextHolder.clearContext();
                            if (requestAttributes != null) {
                                if (previous != null) {
                                    RequestContextHolder.setRequestAttributes(previous);
                                } else {
                                    RequestContextHolder.resetRequestAttributes();
                                }
                            }
                        }
                    },
                    executor);
        } catch (RejectedExecutionException rex) {
            // Executor queue was full / already shut down — we put the handle in
            // the map before submit, so drop it to avoid a leaked PENDING entry
            // that would only be GC'd by the failsafe sweeper 30 min later.
            handles.remove(id);
            throw rex;
        }

        fut.whenComplete((cellSet, err) -> {
            handle.touch();
            if (err != null) {
                // CompletableFuture wraps in CompletionException — unwrap.
                Throwable root = err.getCause() != null ? err.getCause() : err;
                if (handle.getStatus() != AsyncQueryHandle.Status.CANCELLED) {
                    // The message first: whoever sees FAILED reads it at once.
                    handle.setErrorMessage(FailureText.of(log, "The query", root));
                    handle.setStatus(AsyncQueryHandle.Status.FAILED);
                }
                log.debug("Async query {} failed: {}", id, root.toString());
            } else {
                // Race window: cancel() may have flipped the handle to CANCELLED
                // milliseconds before the query actually finished. In that case
                // the successful CellSet is stranded — close it now rather than
                // leaving it pinned until the sweeper evicts the handle.
                if (handle.getStatus() == AsyncQueryHandle.Status.CANCELLED) {
                    if (cellSet != null) {
                        try {
                            cellSet.close();
                        } catch (Exception closeEx) {
                            log.debug("Orphaned CellSet close for {} failed: {}", id, closeEx.toString());
                        }
                    }
                } else {
                    handle.compareAndSetStatus(AsyncQueryHandle.Status.RUNNING, AsyncQueryHandle.Status.DONE);
                }
            }
        });

        handle.setFuture(fut);
        return handle;
    }

    public AsyncQueryHandle get(String id) {
        AsyncQueryHandle h = handles.get(id);
        if (h != null) {
            h.touch();
        }
        return h;
    }

    /**
     * Owner-scoped lookup. Returns the handle for {@code id} only when it is
     * owned by {@code principal} (or {@code admin} is true); otherwise returns
     * {@code null} — indistinguishably from an unknown id, so callers can 404
     * on both and avoid leaking handle existence to a non-owner (IDOR fix,
     * #1165 audit-3).
     *
     * @param id the async handle id
     * @param principal the current caller's principal name ({@code null} if
     *     unauthenticated / no security context)
     * @param admin whether the caller holds an admin role and may bypass the
     *     ownership check
     */
    public AsyncQueryHandle getOwned(String id, String principal, boolean admin) {
        AsyncQueryHandle h = handles.get(id);
        if (h == null) {
            return null;
        }
        if (!admin && !h.isOwnedBy(principal)) {
            return null;
        }
        h.touch();
        return h;
    }

    /**
     * Owner-scoped cancel. Cancels only when the handle is owned by
     * {@code principal} (or {@code admin}); returns {@code false} on a missing
     * handle <em>or</em> an ownership mismatch so the resource can 404 on both.
     */
    public boolean cancelOwned(String id, String principal, boolean admin) {
        AsyncQueryHandle h = handles.get(id);
        if (h == null) {
            return false;
        }
        if (!admin && !h.isOwnedBy(principal)) {
            return false;
        }
        return cancel(id);
    }

    /**
     * Resolve the current caller's principal name from the Spring Security
     * context, or {@code null} when there is none (no authentication, or an
     * anonymous principal). Used to bind an owner to a handle at submit time.
     */
    public static String currentPrincipal() {
        try {
            org.springframework.security.core.Authentication auth =
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .getAuthentication();
            if (auth == null || !auth.isAuthenticated()) {
                return null;
            }
            if (auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken) {
                return null;
            }
            String name = auth.getName();
            return (name == null || name.isEmpty()) ? null : name;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Register a pre-built handle. Used by tests that need to exercise
     *  resource-layer logic against a known {@link AsyncQueryHandle.Status}
     *  without driving a real executor — production submission flows through
     *  {@link #submit(ThinQuery)}, never this. */
    public void register(AsyncQueryHandle h) {
        if (h == null) return;
        handles.put(h.getId(), h);
    }

    /**
     * Fetch the completed CellSet for {@code id}. Marks the handle as
     * result-fetched so the sweeper can evict it after the idle window.
     * Returns null if the handle is missing or not yet DONE.
     */
    public CellSet result(String id) {
        AsyncQueryHandle h = handles.get(id);
        if (h == null) {
            return null;
        }
        if (h.getStatus() != AsyncQueryHandle.Status.DONE) {
            return null;
        }
        CompletableFuture<CellSet> f = h.getFuture();
        if (f == null) {
            return null;
        }
        try {
            CellSet cs = f.getNow(null);
            if (cs != null) {
                h.markResultFetched();
            }
            return cs;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Cancel a running/pending query. Cancels the future and schedules a
     * best-effort statement cancel on the executor so we don't block the
     * calling thread on the JDBC/OLAP driver.
     */
    public boolean cancel(final String id) {
        final AsyncQueryHandle h = handles.get(id);
        if (h == null) {
            return false;
        }
        h.setStatus(AsyncQueryHandle.Status.CANCELLED);
        CompletableFuture<CellSet> fut = h.getFuture();
        if (fut != null) {
            fut.cancel(true);
        }
        // Best-effort: close the underlying OLAP statement off-thread. Prefer the concrete instance
        // resolved for this handle at submit time (on the request thread, session scope active) so
        // the cancel runs against the same session bean; fall back to our own reference for handles
        // created outside submit() (e.g. register()). Using the proxy here would re-resolve a
        // session-scoped bean on the cancelExecutor thread — no active session scope — and throw.
        final ThinQueryService tqs =
                h.getResolvedThinQueryService() != null ? h.getResolvedThinQueryService() : this.thinQueryService;
        if (tqs != null && h.getQuery() != null && h.getQuery().getName() != null) {
            cancelExecutor.execute(() -> {
                try {
                    tqs.cancel(h.getQuery().getName());
                } catch (SQLException e) {
                    log.debug("Cancel for {} couldn't close statement: {}", id, e.toString());
                } catch (Exception e) {
                    log.debug("Cancel for {} failed: {}", id, e.toString());
                }
            });
        }
        return true;
    }

    /** Visible for tests / metrics. */
    public int size() {
        return handles.size();
    }

    void sweep() {
        try {
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<String, AsyncQueryHandle>> it =
                    handles.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, AsyncQueryHandle> e = it.next();
                AsyncQueryHandle h = e.getValue();
                AsyncQueryHandle.Status s = h.getStatus();
                boolean terminal = s == AsyncQueryHandle.Status.DONE
                        || s == AsyncQueryHandle.Status.FAILED
                        || s == AsyncQueryHandle.Status.CANCELLED;
                if (!terminal) {
                    continue;
                }
                long idle = now - h.getLastAccessedAt();
                if (h.isResultFetched() && idle > IDLE_AFTER_FETCH_MS) {
                    it.remove();
                } else if (idle > IDLE_FAILSAFE_MS) {
                    it.remove();
                }
            }
        } catch (Exception ex) {
            log.warn("async-query sweeper hiccup: {}", ex.toString());
        }
    }

    /**
     * Shut the executor down. Invoked both by the Spring bean's
     * {@code destroy-method="shutdown"} wiring and the {@link PreDestroy}
     * annotation, so it also fires outside Spring-XML lifecycles
     * (e.g. standalone tests, embedded Jetty runs).
     */
    @PreDestroy
    public void shutdown() {
        log.info("AsyncQueryService shutting down — {} outstanding handles", handles.size());
        sweeper.shutdownNow();
        executor.shutdownNow();
        cancelExecutor.shutdownNow();
    }
}
