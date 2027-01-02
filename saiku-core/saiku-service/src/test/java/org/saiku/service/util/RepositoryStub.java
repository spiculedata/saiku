/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.util;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import org.saiku.datasources.connection.IConnectionManager;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.datasource.IDatasourceManager;

/** A repository that answers only the methods a test names; all others return null or false. */
public final class RepositoryStub {

    private final Map<String, Function<Object[], Object>> answers = new HashMap<>();

    public RepositoryStub on(String method, Function<Object[], Object> answer) {
        answers.put(method, answer);
        return this;
    }

    public IDatasourceManager manager() {
        return proxy(IDatasourceManager.class, (self, method, args) -> {
            Function<Object[], Object> answer = answers.get(method.getName());
            Object result = answer == null ? null : answer.apply(args);
            return result == null && method.getReturnType() == boolean.class ? (Object) false : result;
        });
    }

    public DatasourceService service() {
        IDatasourceManager manager = manager();
        DatasourceService service = new DatasourceService();
        service.setConnectionManager(proxy(
                IConnectionManager.class,
                (self, method, args) -> method.getName().equals("getDataSourceManager") ? manager : null));
        return service;
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
