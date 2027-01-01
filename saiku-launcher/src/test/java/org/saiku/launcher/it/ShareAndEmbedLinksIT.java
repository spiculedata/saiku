/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import org.junit.Test;

/** Links for guests, end to end: saiku#2760, saiku#2761 and saiku#2762. */
public class ShareAndEmbedLinksIT {

    private static final String DASHBOARD =
            """
            {"id": "d", "name": "Shared", "layout": {"cols": 12, "tiles": [
              {"id": "t", "x": 0, "y": 0, "w": 4, "h": 2, "type": "text", "text": "hello",
               "refreshInterval": 60, "chartOptions": {"legend": false}}]}}
            """;

    private final SaikuItHarness harness;

    public ShareAndEmbedLinksIT() throws Exception {
        harness = SaikuItHarness.shared();
    }

    private HttpResponse<String> post(String user, String path, String json) throws Exception {
        String login = Base64.getEncoder().encodeToString((user + ":admin").getBytes(StandardCharsets.UTF_8));
        return harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + path))
                .header("Authorization", "Basic " + login)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build());
    }

    private HttpResponse<String> asGuest(String path, String header, String token) throws Exception {
        return harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + path))
                .header(header, token)
                .header("Accept", "application/json")
                .GET()
                .build());
    }

    private HttpResponse<String> share(String user) throws Exception {
        String path = "homes/" + user + "/shared-it.saikudash";
        // Logging in makes the user's home folder.
        HttpResponse<String> login =
                harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + "/rest/saiku/session"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("username=" + user + "&password=admin"))
                        .build());
        assertEquals(login.body(), 200, login.statusCode());
        HttpResponse<String> saved = post(user, "/rest/saiku/api/dashboards/" + path, DASHBOARD);
        assertEquals(saved.body(), 200, saved.statusCode());
        return post(user, "/rest/saiku/share/mint", "{\"dashboardPath\": \"/" + path + "\"}");
    }

    @Test
    public void aSharedDashboardWithTileSettingsOpensForAGuest() throws Exception {
        HttpResponse<String> minted = share("admin");
        assertEquals(minted.body(), 200, minted.statusCode());
        String token = harness.parse(minted).path("token").asText();

        HttpResponse<String> seen = asGuest("/rest/saiku/share/view/dashboard", "X-Saiku-Share-Token", token);

        assertEquals(seen.body(), 200, seen.statusCode());
        JsonNode tile = harness.parse(seen).path("layout").path("tiles").path(0);
        assertEquals("hello", tile.path("text").asText());
        assertEquals("{\"legend\":false}", tile.path("chartOptions").toString());
    }

    @Test
    public void aUserWithoutAnAccountIsToldThatTheLinkWouldNotOpen() throws Exception {
        // The harness lists "viewer" in users.properties only.
        HttpResponse<String> refused = share("viewer");
        assertEquals(refused.body(), 409, refused.statusCode());
        assertTrue(refused.body(), refused.body().contains("user list"));
    }

    /** Plain Basic, without a login first, as the quickstart's curl does it. */
    @Test
    public void theEmbedQuickstartWorksAsWritten() throws Exception {
        // The demo's example query; this server does not run in demo mode.
        Path example = harness.home().resolve("repository/data/unknown/homes/admin/FoodMartTrend.saiku");
        Files.createDirectories(example.getParent());
        try (InputStream seed = getClass().getResourceAsStream("/seed/FoodMartTrend.saiku")) {
            Files.copy(seed, example, StandardCopyOption.REPLACE_EXISTING);
        }
        HttpResponse<String> minted = post(
                "admin",
                "/rest/saiku/api/embed/tokens",
                """
                {"resourceKind": "query", "resourcePath": "homes/admin/FoodMartTrend.saiku",
                 "ttlHours": 72, "label": "Quickstart test"}
                """);
        assertEquals(minted.body(), 200, minted.statusCode());
        String token = harness.parse(minted).path("token").asText();

        String query = "/rest/saiku/api/embed/query/";
        HttpResponse<String> seen = asGuest(query + "homes/admin/FoodMartTrend.saiku", "X-Saiku-Embed-Token", token);
        assertEquals(seen.body(), 200, seen.statusCode());
        assertEquals(
                401,
                asGuest(query + "homes/admin/Other.saiku", "X-Saiku-Embed-Token", token)
                        .statusCode());
    }
}
