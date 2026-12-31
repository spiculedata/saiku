/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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

/**
 * saiku#2746: XMLA and ordinary queries share one OLAP connection for each datasource, and a
 * successful XMLA query used to close it under everybody else.
 */
public class XmlaSharedConnectionIT {

    private static String execute(String format, int n) {
        return "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://schemas.xmlsoap.org/soap/envelope/\"><SOAP-ENV:Body>"
                + "<Execute xmlns=\"urn:schemas-microsoft-com:xml-analysis\"><Command><Statement>"
                + "with member [Measures].[X] as [Measures].[Unit Sales] + " + n
                + " select {[Measures].[X]} on columns, [Product].[Products].[Product Family].Members on rows"
                + " from [Sales]</Statement></Command><Properties><PropertyList>"
                + "<DataSourceInfo>unknown_foodmart</DataSourceInfo><Catalog>FoodMart</Catalog><Format>" + format
                + "</Format>"
                + "<AxisFormat>TupleFormat</AxisFormat></PropertyList></Properties></Execute>"
                + "</SOAP-ENV:Body></SOAP-ENV:Envelope>";
    }

    private static void xmla(SaikuItHarness harness, String format, int n) throws Exception {
        HttpResponse<String> resp = harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + "/xmla"))
                .header("Content-Type", "text/xml")
                .header("Authorization", harness.adminBasicAuth())
                .POST(HttpRequest.BodyPublishers.ofString(execute(format, n)))
                .build());
        assertEquals(resp.body(), 200, resp.statusCode());
        assertFalse(resp.body(), resp.body().contains("Fault>"));
        assertTrue(resp.body(), resp.body().contains("Drink"));
    }

    private static void query(SaikuItHarness harness, int n) throws Exception {
        String body =
                """
                {"name": "shared-%d", "type": "MDX", "queryType": "OLAP",
                 "cube": {"connection": "unknown_foodmart", "catalog": "FoodMart", "schema": "FoodMart",
                          "name": "Sales", "uniqueName": "[Sales]"},
                 "mdx": "with member [Measures].[Y] as [Measures].[Store Sales] + %d select {[Measures].[Y]} on columns, [Store].[Stores].[Store State].Members on rows from [Sales]"}
                """
                        .formatted(n, n);
        HttpResponse<String> resp = harness.postAuthJson("/rest/saiku/api/query/execute", body);
        assertEquals(resp.body(), 200, resp.statusCode());
        assertTrue(resp.body(), harness.parse(resp).path("cellset").size() > 1);
    }

    @Test
    public void xmlaBesideOrdinaryQueriesNeverFails() throws Exception {
        SaikuItHarness harness = SaikuItHarness.shared();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 25; round++) {
                int n = round * 10;
                List<Future<?>> requests = new ArrayList<>();
                requests.add(pool.submit(() -> {
                    xmla(harness, "Multidimensional", n);
                    return null;
                }));
                requests.add(pool.submit(() -> {
                    xmla(harness, "Tabular", n + 1);
                    return null;
                }));
                for (int i = 2; i < 4; i++) {
                    int q = n + i;
                    requests.add(pool.submit(() -> {
                        query(harness, q);
                        return null;
                    }));
                }
                for (Future<?> request : requests) {
                    request.get(60, TimeUnit.SECONDS);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
