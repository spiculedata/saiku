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
import java.net.URLEncoder;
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

    private HttpResponse<String> save(String user, String path, String content) throws Exception {
        String login = Base64.getEncoder().encodeToString((user + ":admin").getBytes(StandardCharsets.UTF_8));
        String form = "file=" + URLEncoder.encode(path, StandardCharsets.UTF_8)
                + (content == null ? "" : "&content=" + URLEncoder.encode(content, StandardCharsets.UTF_8));
        return harness.send(
                HttpRequest.newBuilder(URI.create(harness.baseUrl() + "/rest/saiku/api/repository/resource"))
                        .header("Authorization", "Basic " + login)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form))
                        .build());
    }

    /** saiku#2783: a save by someone else is noticed, however they write the path. */
    @Test
    public void aSaveByAnotherUserThroughAnotherSpellingOfThePathStopsTheLink() throws Exception {
        assertEquals(200, share("admin").statusCode()); // makes the home folder
        String folder = "homes/admin/team-2783";
        assertEquals(200, save("admin", folder, null).statusCode());
        String acl =
                "{\"owner\":\"admin\",\"type\":\"SECURED\",\"roles\":{},\"users\":{\"viewer\":[\"READ\",\"WRITE\"]}}";
        String form = "file=" + URLEncoder.encode(folder, StandardCharsets.UTF_8) + "&acl="
                + URLEncoder.encode(acl, StandardCharsets.UTF_8);
        HttpResponse<String> shared = harness.send(HttpRequest.newBuilder(
                        URI.create(harness.baseUrl() + "/rest/saiku/api/repository/resource/acl"))
                .header(
                        "Authorization",
                        "Basic " + Base64.getEncoder().encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build());
        assertEquals(shared.body(), 200, shared.statusCode());

        int n = 0;
        for (String alias : new String[] {"/./d%d.saikudash", "/x/../d%d.saikudash", "//d%d.saikudash"}) {
            String file = "/d" + (++n) + ".saikudash";
            assertEquals(200, save("admin", folder + file, DASHBOARD).statusCode());
            HttpResponse<String> minted =
                    post("admin", "/rest/saiku/share/mint", "{\"dashboardPath\": \"/" + folder + file + "\"}");
            assertEquals(minted.body(), 200, minted.statusCode());
            String token = harness.parse(minted).path("token").asText();
            String view = "/rest/saiku/share/view/dashboard";
            assertEquals(200, asGuest(view, "X-Saiku-Share-Token", token).statusCode());

            // The same bytes: only the record that someone else wrote the file can stop the link.
            HttpResponse<String> changed = save("viewer", folder + String.format(alias, n), DASHBOARD);
            assertEquals(alias + " " + changed.body(), 200, changed.statusCode());
            HttpResponse<String> seen = asGuest(view, "X-Saiku-Share-Token", token);
            assertEquals(alias + " " + seen.body(), 409, seen.statusCode());
        }
    }

    private static String sha256(String text) throws Exception {
        return java.util.HexFormat.of()
                .formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** saiku#2802: the list has an id to revoke a link with, and the id does not open it. */
    @Test
    public void aLinkIsRevokedByTheIdInTheList() throws Exception {
        String token = harness.parse(share("admin")).path("token").asText();
        String view = "/rest/saiku/share/view/dashboard";
        HttpResponse<String> list = harness.getAuth("/rest/saiku/share/tokens");
        assertEquals(200, list.statusCode());
        assertEquals("no token in the list", false, list.body().contains(token));
        String id = sha256(token);
        assertEquals("its id is there", true, list.body().contains(id));
        assertEquals(401, asGuest(view, "X-Saiku-Share-Token", id).statusCode());
        assertEquals(200, asGuest(view, "X-Saiku-Share-Token", token).statusCode());
        assertEquals(200, harness.deleteAuth("/rest/saiku/share/tokens/" + id).statusCode());
        assertEquals(401, asGuest(view, "X-Saiku-Share-Token", token).statusCode());
    }

    /** saiku#2783: a link from before 4.10 has no hash. */
    @Test
    public void aLinkWithoutAHashOpensOnlyWhileTheFileIsUnchanged() throws Exception {
        String token = harness.parse(share("admin")).path("token").asText();
        String name = sha256(token) + ".json";
        Path record;
        try (var files = Files.walk(harness.home())) {
            record = files.filter(f -> f.getFileName().toString().equals(name))
                    .findFirst()
                    .orElseThrow();
        }
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        var old = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(record.toFile());
        old.putNull("contentSha256");
        old.putNull("referenceSha256");
        String view = "/rest/saiku/share/view/dashboard";

        long created = old.path("createdAt").asLong();
        json.writeValue(record.toFile(), old.deepCopy().put("createdAt", 1000L));
        assertEquals(409, asGuest(view, "X-Saiku-Share-Token", token).statusCode());

        json.writeValue(record.toFile(), old.put("createdAt", created));
        HttpResponse<String> seen = asGuest(view, "X-Saiku-Share-Token", token);
        assertEquals(seen.body(), 200, seen.statusCode());
    }
}
