/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.BeforeClass;
import org.junit.Test;

/** saiku#2800 and saiku#2801: what a schema and the reference to it may contain. */
public class SchemaRulesIT {

    private static final String DATASOURCES = "/rest/saiku/admin/datasources";
    private static SaikuItHarness harness;

    @BeforeClass
    public static void boot() throws Exception {
        harness = SaikuItHarness.shared();
    }

    private static JsonNode foodmart() throws Exception {
        for (JsonNode entry : harness.parse(harness.getAuth(DATASOURCES))) {
            if (entry.path("connectionname").asText().endsWith("foodmart")) {
                return entry;
            }
        }
        throw new AssertionError("the demo datasource is listed");
    }

    private static HttpResponse<String> save(String name, String catalog) throws Exception {
        JsonNode demo = foodmart();
        String advanced = String.join(
                "\n",
                "name=" + name,
                "driver=mondrian.olap4j.MondrianOlap4jDriver",
                "location=jdbc:mondrian:Jdbc=" + demo.path("jdbcurl").asText() + ";Catalog=" + catalog + ";JdbcDrivers="
                        + demo.path("driver").asText(),
                "username=" + demo.path("username").asText(),
                "password=");
        return harness.postAuthJson(
                DATASOURCES, new ObjectMapper().writeValueAsString(Map.of("id", name, "advanced", advanced)));
    }

    private static HttpResponse<String> tryQuery(String schema) throws Exception {
        return harness.postAuthJson(
                "/rest/saiku/admin/cube-designer/try-query",
                new ObjectMapper()
                        .writeValueAsString(Map.of(
                                "dataSourceId",
                                foodmart().path("id").asText(),
                                "mondrianXml",
                                schema,
                                "mdx",
                                "SELECT {[Measures].[Unit Sales]} ON COLUMNS FROM [Sales]")));
    }

    @Test
    public void aPreviewWithAClassIsRefusedAndOneWithoutWorks() throws Exception {
        String seed = Files.readString(harness.home().resolve("data/FoodMart4.xml"));
        HttpResponse<String> fine = tryQuery(seed);
        assertEquals(fine.body(), 200, fine.statusCode());
        assertEquals(fine.body(), 1, harness.parse(fine).path("rows").size());

        HttpResponse<String> refused = tryQuery(
                seed.replace("</Schema>", "<UserDefinedFunction name='x' className='java.lang.String'/></Schema>"));
        assertEquals(refused.body(), 400, refused.statusCode());
    }

    @Test
    public void aDatasourceCannotReferToOtherFiles() throws Exception {
        Path home = harness.home();
        for (String catalog : List.of(
                "jar:file:///tmp/x.jar!/s.xml",
                "FILE:///etc/hostname",
                "file:" + home + "/data/%2e%2e/conf/secret.key",
                "file:" + home + "/conf/secret.key",
                "res:log4j2.xml")) {
            HttpResponse<String> answer = save("schemarules", catalog);
            if (answer.statusCode() == 200) {
                harness.deleteAuth(DATASOURCES + "/schemarules");
            }
            assertEquals(catalog + ": " + answer.body(), 400, answer.statusCode());
        }
    }
}
