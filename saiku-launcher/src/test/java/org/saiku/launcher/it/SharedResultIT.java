/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** What the callers of one result see, against the real engine: saiku#2745 and saiku#2753. */
public class SharedResultIT {

    private static String body(String name, String mdx) {
        return """
                {"name": "%s", "type": "MDX", "queryType": "OLAP",
                 "cube": {"connection": "unknown_foodmart", "catalog": "FoodMart", "schema": "FoodMart",
                          "name": "Sales", "uniqueName": "[Sales]"},
                 "mdx": "%s"}
                """
                .formatted(name, mdx);
    }

    @Test
    public void identicalQueriesWithACalculatedMeasureAllSucceed() throws Exception {
        SaikuItHarness harness = SaikuItHarness.shared();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 30; round++) {
                String mdx = "with member [Measures].[C1] as [Measures].[Unit Sales] + " + round
                        + " select {[Measures].[C1], [Measures].[Unit Sales]} on columns,"
                        + " [Store].[Stores].[Store City].Members on rows from [Sales]";
                List<Future<JsonNode>> requests = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    String request = body("same-" + round + "-" + i, mdx);
                    requests.add(pool.submit(() -> {
                        HttpResponse<String> resp = harness.postAuthJson("/rest/saiku/api/query/execute", request);
                        assertEquals(resp.body(), 200, resp.statusCode());
                        return harness.parse(resp).path("cellset");
                    }));
                }
                JsonNode first = requests.get(0).get(60, TimeUnit.SECONDS);
                assertTrue(first.size() > 1);
                for (Future<JsonNode> request : requests) {
                    assertEquals(first, request.get(60, TimeUnit.SECONDS));
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void drillThroughHeadingsMatchTheCsvExport() throws Exception {
        SaikuItHarness harness = SaikuItHarness.shared();
        String name = "headings-" + System.nanoTime();
        HttpResponse<String> executed = harness.postAuthJson(
                "/rest/saiku/api/query/execute",
                body(
                        name,
                        "select {[Measures].[Unit Sales], [Measures].[Store Sales]} on columns,"
                                + " {[Store].[Stores].[USA].[CA]} on rows from [Sales]"));
        assertEquals(executed.body(), 200, executed.statusCode());
        String cookie = executed.headers().allValues("set-cookie").stream()
                .filter(c -> c.startsWith("JSESSIONID="))
                .findFirst()
                .orElseThrow()
                .split(";", 2)[0];
        // The measure comes before the level here, and after it in the result.
        String returns = "&returns=%5BMeasures%5D.%5BUnit%20Sales%5D,%5BStore%5D.%5BStores%5D.%5BStore%20State%5D";
        for (String query : new String[] {"?position=0:0&maxrows=3", "?position=0:0&maxrows=3" + returns}) {
            JsonNode headings = harness.parse(get(harness, cookie, name + "/drillthrough" + query))
                    .path("cellset")
                    .path(0);
            String csv = get(harness, cookie, name + "/drillthrough/export/csv" + query)
                    .body();
            List<String> names = new ArrayList<>();
            headings.forEach(h -> names.add("\"" + h.path("value").asText() + "\""));
            assertTrue(names.toString(), names.size() > 1);
            assertEquals(csv.lines().findFirst().orElse(""), String.join(",", names));
        }
    }

    private static HttpResponse<String> get(SaikuItHarness harness, String cookie, String path) throws Exception {
        HttpResponse<String> resp =
                harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + "/rest/saiku/api/query/" + path))
                        .header("Authorization", harness.adminBasicAuth())
                        .header("Cookie", cookie)
                        .GET()
                        .build());
        assertEquals(resp.body(), 200, resp.statusCode());
        return resp;
    }
}
