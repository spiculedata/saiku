/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.olap.util;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.olap4j.CellSet;
import org.saiku.olap.dto.resultset.Matrix;

/** saiku#2745: identical queries share one result, and Mondrian lets one thread at a time read it. */
public class SharedCellSetTest {

    @Test
    public void oneThreadAtATimeFormatsASharedResult() throws Exception {
        CellSet shared = (CellSet) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {CellSet.class}, (p, method, args) -> null);
        AtomicInteger readers = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> requests = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                requests.add(pool.submit(() -> OlapResultSetUtil.cellSet2Matrix(shared, cellSet -> {
                    most.accumulateAndGet(readers.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    readers.decrementAndGet();
                    return new Matrix(1, 1);
                })));
            }
            for (Future<?> request : requests) {
                request.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, most.get());
    }
}
