/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.core;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.olap4j.OlapConnection;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.datasources.datasource.SaikuDatasource;
import org.saiku.service.ISessionService;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** saiku#2799: the same user with two role sets at the same moment, for example a session and a job. */
public class SecurityAwareConnectionManagerRoleRaceTest {

    private static final int ROUNDS = 500;

    private final AtomicInteger open = new AtomicInteger();

    @Test
    public void everyRequestKeepsItsOwnRole() throws Exception {
        SecurityAwareConnectionManager manager = manager();
        CyclicBarrier together = new CyclicBarrier(2);
        List<Integer> wrong = inParallel(
                () -> wrongRoles(manager, "ROLE_A", "A", together), () -> wrongRoles(manager, "ROLE_B", "B", together));
        assertEquals("requests with the role of the other", List.of(0, 0), wrong);
    }

    @Test
    public void twoFirstRequestsLeaveOneOpenConnection() throws Exception {
        SecurityAwareConnectionManager manager = manager();
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<OlapConnection> first = () -> {
            authenticate("ROLE_A");
            together.await(10, TimeUnit.SECONDS);
            return connection(manager);
        };
        List<OlapConnection> got = inParallel(first, first);
        assertEquals("both have the same connection", true, got.get(0) == got.get(1));
        assertEquals("and no other one stays open", 1, open.get());
    }

    private static int wrongRoles(
            SecurityAwareConnectionManager manager, String authority, String role, CyclicBarrier together)
            throws Exception {
        authenticate(authority);
        int wrong = 0;
        for (int i = 0; i < ROUNDS; i++) {
            OlapConnection c = connection(manager);
            together.await(10, TimeUnit.SECONDS); // both have their connection, and now use it
            if (!role.equals(c.getRoleName())) wrong++;
            together.await(10, TimeUnit.SECONDS);
        }
        return wrong;
    }

    private static OlapConnection connection(SecurityAwareConnectionManager manager) {
        Properties props = new Properties();
        props.setProperty(ISaikuConnection.SECURITY_ENABLED_KEY, "true");
        props.setProperty(ISaikuConnection.SECURITY_TYPE_KEY, "lookup");
        props.setProperty(ISaikuConnection.SECURITY_LOOKUP_KEY, "ROLE_A=A;ROLE_B=B");
        SaikuDatasource datasource = new SaikuDatasource("sales", SaikuDatasource.Type.OLAP, props);
        return (OlapConnection)
                manager.getInternalConnection("sales", datasource).getConnection();
    }

    private static void authenticate(String authority) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        "owner", "n/a", List.of(new SimpleGrantedAuthority(authority))));
    }

    private static <T> List<T> inParallel(Callable<T> one, Callable<T> two) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<T> a = threads.submit(one);
            Future<T> b = threads.submit(two);
            return List.of(a.get(60, TimeUnit.SECONDS), b.get(60, TimeUnit.SECONDS));
        } finally {
            threads.shutdownNow();
        }
    }

    private SecurityAwareConnectionManager manager() {
        SecurityAwareConnectionManager manager = new SecurityAwareConnectionManager() {
            @Override
            protected ISaikuConnection connect(String name, SaikuDatasource datasource) {
                try {
                    Thread.sleep(50); // both are connecting at the same time
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return fakeConnection();
            }
        };
        manager.setSessionService(stub(ISessionService.class, (method, arg) -> switch (method) {
            case "getAllSessionObjects" -> Map.of("username", "owner");
            default -> null;
        }));
        return manager;
    }

    private ISaikuConnection fakeConnection() {
        open.incrementAndGet();
        AtomicReference<Object> role = new AtomicReference<>();
        AtomicReference<Boolean> closed = new AtomicReference<>(false);
        OlapConnection olap = stub(OlapConnection.class, (method, arg) -> switch (method) {
            case "setRoleName" -> {
                role.set(arg);
                yield null;
            }
            case "getRoleName" -> role.get();
            case "isClosed" -> closed.get();
            case "close" -> {
                closed.set(true);
                open.decrementAndGet();
                yield null;
            }
            default -> null;
        });
        return stub(ISaikuConnection.class, (method, arg) -> switch (method) {
            case "getConnection" -> olap;
            case "getDatasourceType" -> ISaikuConnection.OLAP_DATASOURCE;
            case "initialized" -> true;
            default -> null;
        });
    }

    private interface Calls {
        Object call(String method, Object firstArgument);
    }

    private static <T> T stub(Class<T> type, Calls calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            Object result = calls.call(method.getName(), args == null ? null : args[0]);
            return result == null && method.getReturnType() == boolean.class ? false : result;
        }));
    }
}
