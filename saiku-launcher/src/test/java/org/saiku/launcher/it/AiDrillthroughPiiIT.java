/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** saiku#2773: no PII column in an AI drill-through. Here the name of a customer is PII. */
public class AiDrillthroughPiiIT {

    private static final String AI = "/rest/saiku/api/ai";
    private static final String NAME = "piimart";

    private SaikuItHarness harness;
    private String queryId;

    @Before
    public void createDatasource() throws Exception {
        harness = SaikuItHarness.shared();
        FoodMartVariant.create(
                harness,
                NAME,
                "(<Level attribute='Name'>\\s*<Annotations>)",
                "$1<Annotation name='saiku.semantic.pii'>true</Annotation>");

        String cube = NAME + "/FoodMart/FoodMart/Sales";
        HttpResponse<String> cubeSchema = harness.getAuth(AI + "/schema/" + cube);
        assertTrue(
                cubeSchema.body(),
                harness.parse(cubeSchema).path("cubeId").asText().endsWith(cube));

        HttpResponse<String> query = harness.postAuthJson(
                AI + "/query",
                """
                {"cube": "%s", "measures": [{"name": "Unit Sales"}],
                 "rows": [{"dimension": "Customer", "hierarchy": "Customers", "level": "City"}]}"""
                        .formatted(cube));
        assertEquals(query.body(), 200, query.statusCode());
        queryId = harness.parse(query).path("queryId").asText();
    }

    @After
    public void deleteDatasource() throws Exception {
        FoodMartVariant.delete(harness, NAME);
    }

    private HttpResponse<String> drill(String suffix) throws Exception {
        String admin = Base64.getEncoder().encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));
        // No Accept header: the export is CSV.
        return harness.send(HttpRequest.newBuilder(
                        URI.create(harness.baseUrl() + AI + "/query/" + queryId + "/drillthrough" + suffix))
                .header("Authorization", "Basic " + admin)
                .build());
    }

    @Test
    public void defaultColumnsHaveNoPii() throws Exception {
        for (String position : new String[] {"", "&position=0:0"}) {
            HttpResponse<String> rows = drill("?maxrows=5" + position);
            assertEquals(rows.body(), 200, rows.statusCode());
            JsonNode body = harness.parse(rows);
            String columns = body.path("columns").toString();
            assertTrue(rows.body(), body.path("rowCount").asInt() > 0);
            assertFalse(columns, columns.contains("\"Name\""));
            assertTrue(columns, columns.contains("\"City\""));
            assertTrue(columns, columns.contains("\"Unit Sales\""));
        }
    }

    @Test
    public void columnListHasNoPii() throws Exception {
        HttpResponse<String> columns = drill("/columns");
        assertEquals(columns.body(), 200, columns.statusCode());
        assertFalse(columns.body(), columns.body().contains("\"Name\""));
        assertTrue(columns.body(), columns.body().contains("\"City\""));
    }

    @Test
    public void csvHasNoPii() throws Exception {
        HttpResponse<String> csv = drill("/export/csv?maxrows=5");
        assertEquals(csv.body(), 200, csv.statusCode());
        String header = csv.body().lines().findFirst().orElse("");
        assertFalse(
                header, java.util.List.of(header.replace("\"", "").split(",")).contains("Name"));
        assertTrue(header, header.contains("City"));
    }

    @Test
    public void everySpellingOfAPiiColumnIsRefused() throws Exception {
        for (String column : new String[] {
            "Name",
            "[Customer].[Customers].[Name]",
            "[customer].[customers].[name]",
            "[Customer].[Customers] . [Name]",
            "[Customer].[Name]",
            "[Customers].[Name]",
            "[Customer].[Customers].[USA].[CA].[Altadena].[Amy Petranoff]",
            "[Customer]"
        }) {
            String returns = URLEncoder.encode(column, StandardCharsets.UTF_8);
            for (String path : new String[] {"?returns=" + returns, "/export/csv?returns=" + returns}) {
                HttpResponse<String> response = drill(path);
                assertEquals(column + ": " + response.body(), 400, response.statusCode());
            }
        }
    }

    @Test
    public void otherColumnsStillWork() throws Exception {
        String returns = URLEncoder.encode("City,[Measures].[Unit Sales]", StandardCharsets.UTF_8);
        HttpResponse<String> rows = drill("?maxrows=5&returns=" + returns);
        assertEquals(rows.body(), 200, rows.statusCode());
        // The key of a city has three columns.
        assertEquals(
                "[\"City\",\"City_0\",\"City_1\",\"Unit Sales\"]",
                harness.parse(rows).path("columns").toString());
    }
}
