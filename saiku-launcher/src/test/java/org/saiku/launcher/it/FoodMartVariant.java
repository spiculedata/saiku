/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** A datasource with the demo data and a changed copy of its schema. */
final class FoodMartVariant {

    private static final String DATASOURCES = "/rest/saiku/admin/datasources";

    private FoodMartVariant() {}

    /** @param name Without an underscore: Saiku takes what comes before one as the name of a workspace. */
    static void create(SaikuItHarness harness, String name, String regex, String replacement) throws Exception {
        JsonNode foodmart = null;
        for (JsonNode entry : harness.parse(harness.getAuth(DATASOURCES))) {
            if (entry.path("connectionname").asText().endsWith("foodmart")) {
                foodmart = entry;
            }
        }
        assertTrue("the demo datasource is listed", foodmart != null);
        String seed;
        try (var in = org.saiku.launcher.SaikuLauncher.class.getResourceAsStream("/seed/FoodMart4.xml")) {
            seed = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String changed = seed.replaceFirst(regex, replacement);
        assertNotEquals("the schema is changed", seed, changed);
        Path schema = harness.home().resolve("data").resolve(name + ".xml");
        Files.createDirectories(schema.getParent());
        Files.writeString(schema, changed);
        String advanced = String.join(
                "\n",
                "name=" + name,
                "driver=mondrian.olap4j.MondrianOlap4jDriver",
                "location=jdbc:mondrian:Jdbc=" + foodmart.path("jdbcurl").asText() + ";Catalog=" + schema.toUri()
                        + ";JdbcDrivers=" + foodmart.path("driver").asText(),
                "username=" + foodmart.path("username").asText(),
                "password=");
        String body = new ObjectMapper().writeValueAsString(Map.of("id", name, "advanced", advanced));
        HttpResponse<String> created = harness.postAuthJson(DATASOURCES, body);
        assertEquals(created.body(), 200, created.statusCode());
    }

    static void delete(SaikuItHarness harness, String name) throws Exception {
        harness.deleteAuth(DATASOURCES + "/" + name);
    }
}
