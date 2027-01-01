/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/** What a non-admin gets from an Ossie model with rules for their role. */
public class OssieRolesIT {

    private static final String DATASOURCES = "/rest/saiku/admin/datasources";
    private static final String AI = "/rest/saiku/api/ai/ossie";
    private static final String NAME = "RestrictedFlights";
    private static final String CONNECTION = "unknown_" + NAME;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static SaikuItHarness harness;

    @BeforeClass
    public static void boot() throws Exception {
        harness = SaikuItHarness.shared();
        Path data = harness.home().resolve("data");
        String yaml = Files.readString(data.resolve("flights.ossie.yaml"));
        String restricted = yaml.replaceFirst(
                        "(?m)^( *)- name: hub_state\\n",
                        "$0$1  custom_extensions: [{vendor_name: SAIKU, data: '{\"roles\":{\"deny\":[\"ROLE_USER\"]}}'}]\n")
                .replaceFirst(
                        "(?m)^( *)- name: carrier\\n",
                        "$0$1  custom_extensions: [{vendor_name: SAIKU, data: '{\"roles\":{\"row_predicates\":"
                                + "[{\"role\":\"ROLE_USER\",\"expression\":"
                                + "\"IATA_CODE = ''DL'' OR IATA_CODE = ''AA''\"}]}}'}]\n");
        assertNotEquals("the model is changed", yaml, restricted);
        Path model = data.resolve(NAME + ".ossie.yaml");
        Files.writeString(model, restricted);
        HttpResponse<String> created = harness.postAuthJson(
                DATASOURCES,
                JSON.writeValueAsString(Map.of(
                        "id",
                        NAME,
                        "connectionname",
                        NAME,
                        "connectiontype",
                        "OSSIE",
                        "jdbcurl",
                        "jdbc:h2:" + data.resolve("flights") + ";MODE=PostgreSQL;AUTO_SERVER=TRUE",
                        "schema",
                        "Flights",
                        "username",
                        "sa",
                        "password",
                        "",
                        "ossieYaml",
                        model.toString())));
        assertEquals(created.body(), 200, created.statusCode());
    }

    @AfterClass
    public static void cleanUp() throws Exception {
        harness.deleteAuth(DATASOURCES + "/" + NAME);
    }

    @Test
    public void theModelDoesNotSayWhoMaySeeWhat() throws Exception {
        String body = harness.getAuth("viewer", "admin", "/rest/saiku/viewer/discover/" + CONNECTION + "/ossie-model")
                .body();
        assertTrue(body, body.contains("carrier_name"));
        for (String secret : List.of("row_predicates", "ROLE_USER", "hub_state")) {
            assertFalse(secret + " in " + body, body.contains(secret));
        }
    }

    @Test
    public void theListOfFieldsInAnErrorHasNoHiddenField() throws Exception {
        HttpResponse<String> resp = query("nonsense", null);
        assertEquals(400, resp.statusCode());
        assertTrue(resp.body(), resp.body().contains("carrier_name"));
        assertFalse(resp.body(), resp.body().contains("hub_state"));
    }

    @Test
    public void aFilterDoesNotWidenTheRowsOfTheRole() throws Exception {
        TreeSet<String> all = carriers(query("iata_code", null));
        assertEquals("the carriers of the role", new TreeSet<>(List.of("AA", "DL")), all);
        assertEquals("the filter still applies", new TreeSet<>(List.of("DL")), carriers(query("iata_code", "DL")));
        assertEquals("nothing outside of them", new TreeSet<>(), carriers(query("iata_code", "UA")));
    }

    @Test
    public void anErrorNamesNoFileOrType() throws Exception {
        for (String connection : List.of("unknown_foodmart", "nothing")) {
            HttpResponse<String> resp = harness.getAuth("viewer", "admin", AI + "/schema/" + connection + "/Flights");
            assertTrue(connection + " " + resp.statusCode(), resp.statusCode() >= 400);
            assertFalse(resp.body(), resp.body().contains("OLAP") || resp.body().contains(".yaml"));
        }
    }

    @Test
    public void theValueSearchWorksMoreThanOnceOnTheSharedConnection() throws Exception {
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> resp = harness.getAuth(
                    "viewer",
                    "admin",
                    AI + "/values/search?connection=" + CONNECTION
                            + "&model=Flights&dataset=carrier&field=iata_code&q=A");
            assertEquals(resp.body(), 200, resp.statusCode());
            assertTrue(resp.body(), resp.body().contains("AA"));
        }
        assertEquals(200, query("iata_code", null).statusCode());
    }

    private static HttpResponse<String> query(String field, String carrier) throws Exception {
        List<Map<String, String>> filters = carrier == null
                ? List.of()
                : List.of(Map.of("dataset", "carrier", "field", "iata_code", "op", "EQ", "value", carrier));
        String body = JSON.writeValueAsString(Map.of(
                "connection",
                CONNECTION,
                "model",
                "Flights",
                "values",
                List.of(Map.of("metric", "flight_count")),
                "rows",
                List.of(Map.of("dataset", "carrier", "field", field)),
                "filters",
                filters));
        String login = Base64.getEncoder().encodeToString("viewer:admin".getBytes(StandardCharsets.UTF_8));
        return harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + AI + "/query?format=records"))
                .header("Authorization", "Basic " + login)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());
    }

    private static TreeSet<String> carriers(HttpResponse<String> resp) throws Exception {
        assertEquals(resp.body(), 200, resp.statusCode());
        TreeSet<String> ids = new TreeSet<>();
        JSON.readTree(resp.body())
                .path("records")
                .forEach(r -> ids.add(r.iterator().next().asText()));
        return ids;
    }
}
