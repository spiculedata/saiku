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
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** saiku#2781: the password of a datasource is not on disk in plain text, and in no answer. */
public class DatasourcePasswordIT {

    private static final String ADMIN = "/rest/saiku/admin/datasources";
    private static final String NAME = "secretive";
    private static final String SECRET = "s3cr3t-marker";
    private static final String IN_LOCATION = "l0cation-marker";
    private static final ObjectMapper JSON = new ObjectMapper();

    private SaikuItHarness harness;

    @Before
    public void create() throws Exception {
        harness = SaikuItHarness.shared();
        String advanced = String.join(
                "\n",
                "name=" + NAME,
                "driver=mondrian.olap4j.MondrianOlap4jDriver",
                "location=jdbc:mondrian:Jdbc=jdbc:h2:mem:secretive;JdbcPassword=" + IN_LOCATION
                        + ";Catalog=mondrian:///datasources/foodmart4.xml;JdbcDrivers=org.h2.Driver;locale=en_GB;",
                "username=sa",
                "password=" + SECRET);
        assertClean(
                harness.postAuthJson(ADMIN, JSON.writeValueAsString(Map.of("id", NAME, "advanced", advanced))), 200);
    }

    @After
    public void delete() throws Exception {
        assertClean(harness.deleteAuth(ADMIN + "/" + NAME), 200);
    }

    @Test
    public void theFileDoesNotHaveThePassword() throws Exception {
        assertTrue(file().contains("jdbc:h2:mem:secretive"));
        assertFalse(file(), file().contains(SECRET));
    }

    @Test
    public void noAnswerHasAPassword() throws Exception {
        assertClean(harness.getAuth(ADMIN), 200);
        assertClean(harness.putAuthJson(ADMIN + "/" + NAME + "/locale", "de_DE"), 200);
    }

    @Test
    public void savingWhatTheServerSentKeepsThePasswordInTheLocation() throws Exception {
        ObjectNode sent = null;
        for (JsonNode entry : harness.parse(harness.getAuth(ADMIN))) {
            if (NAME.equals(entry.path("id").asText())) sent = (ObjectNode) entry;
        }
        assertTrue(sent.toString(), sent.path("advanced").asText().contains("JdbcPassword=***"));
        assertClean(harness.putAuthJson(ADMIN + "/" + NAME, sent.toString()), 200);
        assertTrue(file(), file().contains("JdbcPassword=" + IN_LOCATION));

        sent.put("advanced", sent.path("advanced").asText().replace("mem:secretive", "mem:other"));
        assertClean(harness.putAuthJson(ADMIN + "/" + NAME, sent.toString()), 400);
    }

    private static void assertClean(HttpResponse<String> resp, int status) {
        assertEquals(resp.body(), status, resp.statusCode());
        // The answer to a create or an update has what the admin sent, but not the secrets.
        assertFalse(resp.body(), resp.body().contains(SECRET) || resp.body().contains(IN_LOCATION));
    }

    private String file() throws Exception {
        try (Stream<Path> files = Files.walk(harness.home())) {
            Path sds = files.filter(f -> f.getFileName().toString().equals(NAME + ".sds"))
                    .findFirst()
                    .orElseThrow();
            return Files.readString(sds);
        }
    }
}
