/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * saiku#2755: queries that ran while a datasource was reloaded sometimes failed with "Query
 * required more than 12 iterations". Random queries run beside reloads for 30 seconds.
 */
public class QueriesBesideReloadIT {

    private static final String[] LEVELS = {
        "[Store].[Stores].[Store State]",
        "[Store].[Stores].[Store City]",
        "[Product].[Products].[Product Family]",
        "[Product].[Products].[Product Department]",
        "[Time].[Time].[Quarter]",
        "[Time].[Time].[Month]"
    };
    private static final String[] MEASURES = {"Unit Sales", "Store Sales", "Store Cost"};

    private static String query(Random random, int n) {
        int row = random.nextInt(LEVELS.length);
        // The levels come in pairs of one dimension; step to another pair for the columns.
        int column = (row + 2 + random.nextInt(LEVELS.length - 3)) / 2 * 2 % LEVELS.length;
        return """
               {"name": "reload-%d", "type": "MDX", "queryType": "OLAP",
                "cube": {"connection": "unknown_foodmart", "catalog": "FoodMart", "schema": "FoodMart",
                         "name": "Sales", "uniqueName": "[Sales]"},
                "mdx": "with member [Measures].[Z] as [Measures].[%s] + %d select crossjoin(%s.Members, {[Measures].[Z]}) on columns, %s.Members on rows from [Sales]"}
               """
                .formatted(n, MEASURES[random.nextInt(MEASURES.length)], n, LEVELS[column], LEVELS[row]);
    }

    @Test
    public void queriesBesideReloadsNeverFail() throws Exception {
        SaikuItHarness harness = SaikuItHarness.shared();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        AtomicInteger queries = new AtomicInteger();
        AtomicInteger reloads = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(7);
        try {
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < 6; t++) {
                Random random = new Random(t);
                all.add(pool.submit(() -> {
                    while (System.nanoTime() < end) {
                        HttpResponse<String> resp = harness.postAuthJson(
                                "/rest/saiku/api/query/execute", query(random, queries.incrementAndGet()));
                        if (resp.statusCode() != 200) {
                            String error = harness.parse(resp).path("error").asText();
                            errors.merge(resp.statusCode() + " " + error, 1, Integer::sum);
                        }
                    }
                    return null;
                }));
            }
            all.add(pool.submit(() -> {
                while (System.nanoTime() < end) {
                    Thread.sleep(400);
                    harness.flushFoodmartOlapCache();
                    reloads.incrementAndGet();
                }
                return null;
            }));
            for (Future<?> one : all) {
                one.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        String ran = queries + " queries beside " + reloads + " reloads";
        System.out.println("QueriesBesideReloadIT: " + ran);
        assertTrue(ran, queries.get() > 20 && reloads.get() > 5);
        assertEquals(ran, Map.of(), errors);
    }
}
