/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * saiku#2754: a Tabular XMLA request failed for every role that sees only part of a hierarchy.
 * FoodMart's "California manager" sees the stores and customers of California, except Los Angeles.
 */
public class XmlaRestrictedRoleIT {

    private static final String DATASOURCES = "/rest/saiku/admin/datasources";
    private static final String NAME = "restricted_foodmart";

    private SaikuItHarness harness;

    @Before
    public void createDatasourceWithARole() throws Exception {
        harness = SaikuItHarness.shared();
        JsonNode foodmart = null;
        for (JsonNode entry : harness.parse(harness.getAuth(DATASOURCES))) {
            if (entry.path("connectionname").asText().endsWith("foodmart")) {
                foodmart = entry;
            }
        }
        assertTrue("the demo datasource is listed", foodmart != null);
        String advanced = String.join(
                "\n",
                "name=" + NAME,
                "driver=mondrian.olap4j.MondrianOlap4jDriver",
                "location=jdbc:mondrian:Jdbc=" + foodmart.path("jdbcurl").asText() + ";Catalog="
                        + foodmart.path("schema").asText() + ";JdbcDrivers="
                        + foodmart.path("driver").asText(),
                "username=" + foodmart.path("username").asText(),
                "password=",
                "security.enabled=true",
                "security.type=lookup",
                "security.mapping=ROLE_USER=California manager");
        String body = new ObjectMapper().writeValueAsString(Map.of("id", NAME, "advanced", advanced));
        HttpResponse<String> created = harness.postAuthJson(DATASOURCES, body);
        assertEquals(created.body(), 200, created.statusCode());
    }

    @After
    public void deleteDatasource() throws Exception {
        harness.deleteAuth(DATASOURCES + "/" + NAME);
    }

    @Test
    public void aTabularRequestReturnsOnlyWhatTheRoleAllows() throws Exception {
        String request =
                """
                <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"><SOAP-ENV:Body>
                <Execute xmlns="urn:schemas-microsoft-com:xml-analysis"><Command><Statement>
                select {[Measures].[Unit Sales]} on columns, [Store].[Stores].[Store City].Members on rows from [Sales]
                </Statement></Command><Properties><PropertyList>
                <DataSourceInfo>%s</DataSourceInfo><Catalog>FoodMart</Catalog><Format>Tabular</Format>
                <AxisFormat>TupleFormat</AxisFormat></PropertyList></Properties></Execute>
                </SOAP-ENV:Body></SOAP-ENV:Envelope>"""
                        .formatted(NAME);
        String viewer = Base64.getEncoder().encodeToString("viewer:admin".getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> resp = harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + "/xmla"))
                .header("Content-Type", "text/xml")
                .header("Authorization", "Basic " + viewer)
                .POST(HttpRequest.BodyPublishers.ofString(request))
                .build());

        assertEquals(resp.body(), 200, resp.statusCode());
        assertFalse(resp.body(), resp.body().contains("Fault>"));
        assertTrue(resp.body(), resp.body().contains("San Francisco"));
        assertFalse("a city outside the role: " + resp.body(), resp.body().contains("Seattle"));
        assertFalse("a city the role hides: " + resp.body(), resp.body().contains("Los Angeles"));
    }
}
