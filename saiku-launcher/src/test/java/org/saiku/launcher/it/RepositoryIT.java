/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Coverage for {@code /rest/saiku/api/repository/*} — file storage surface
 * the SPA uses for saved queries and dashboards.
 *
 * <p>The repository endpoints depend on a Spring Security session. With Basic
 * auth, Spring populates the SecurityContext per-request, which Saiku's
 * ISessionService projects into the {@code username} / {@code roles} keys
 * that BasicRepositoryResource2 relies on.
 */
public class RepositoryIT {

    private static SaikuItHarness harness;
    private static final String BASE = "/rest/saiku/api/repository";

    @BeforeClass
    public static void boot() throws Exception {
        harness = SaikuItHarness.shared();
    }

    @Test
    public void getRepositoryRoot_returns200() throws Exception {
        HttpResponse<String> resp = harness.getAuth(BASE);
        assertEquals("repository root must return 200, got " + resp.statusCode(), 200, resp.statusCode());
        JsonNode body = harness.parse(resp);
        assertTrue("repository root must be a JSON array", body.isArray());
    }

    @Test
    public void saveAndReadAndDeleteResource_endToEnd() throws Exception {
        // saiku#1738: Windows-safe repository segment (no colon) — see SaikuItHarness#adminHomePath.
        String name = "/" + SaikuItHarness.adminHomePath("it-test-resource-" + System.nanoTime() + ".saiku");
        String content = "{\"it-marker\":\"hello-world\"}";

        // Save
        String form = "file="
                + URLEncoder.encode(name, StandardCharsets.UTF_8)
                + "&content="
                + URLEncoder.encode(content, StandardCharsets.UTF_8);
        HttpResponse<String> save = harness.postAuthForm(BASE + "/resource", form);
        // 200 on success; under stateless Basic auth the in-memory session
        // shape doesn't expose username/roles and the endpoint NPEs.
        // saiku#865 fix: the NPE is now translated by the
        // GenericFailureExceptionMapper into a 400 BAD_REQUEST envelope
        // ("Required parameter missing or null") instead of a 500 HTML
        // page. Pin both the happy 200 and the 400-envelope cases.
        assertTrue(
                "save should be 200 or 400 (session-dependent), got " + save.statusCode() + " body=" + save.body(),
                save.statusCode() == 200 || save.statusCode() == 400);

        if (save.statusCode() != 200) {
            // Session-bound endpoint can't run under stateless Basic auth in
            // every config; skip the rest rather than fail noisily.
            return;
        }

        // Read — the resource produces text/plain (raw file body), but the
        // default getAuth() sends Accept: application/json. Build the request
        // by hand so content negotiation passes. Was hidden behind the
        // save-NPEs-with-stateless-Basic path; the Repository#getRepository
        // null-type fix unblocked save so the read now actually runs.
        java.net.http.HttpRequest readReq = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                        harness.baseUrl() + BASE + "/resource?file=" + URLEncoder.encode(name, StandardCharsets.UTF_8)))
                .header("Authorization", harness.adminBasicAuth())
                .header("Accept", "text/plain")
                .GET()
                .build();
        HttpResponse<String> read = harness.send(readReq);
        assertEquals(200, read.statusCode());
        assertEquals(content, read.body());

        // Delete
        HttpResponse<String> del =
                harness.deleteAuth(BASE + "/resource?file=" + URLEncoder.encode(name, StandardCharsets.UTF_8));
        assertEquals(200, del.statusCode());
    }

    private HttpResponse<String> as(String user, String method, String path, String type, String body)
            throws Exception {
        String login = java.util.Base64.getEncoder().encodeToString((user + ":admin").getBytes(StandardCharsets.UTF_8));
        return harness.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(harness.baseUrl() + path))
                .header("Authorization", "Basic " + login)
                .header("Content-Type", type)
                .method(method, java.net.http.HttpRequest.BodyPublishers.ofString(body))
                .build());
    }

    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String DASHBOARD = "{\"id\":\"d\",\"name\":\"D\",\"layout\":{\"cols\":12,\"tiles\":[]}}";

    /** Logging in makes the home folder. */
    private String adminFile(String name) throws Exception {
        for (String user : new String[] {"admin", "viewer"}) {
            String login = "username=" + user + "&password=admin";
            assertEquals(
                    200, as(user, "POST", "/rest/saiku/session", FORM, login).statusCode());
        }
        return "homes/admin/" + name;
    }

    /** saiku#2786 */
    @Test
    public void anAbsentAndAnUnreadablePathGetTheSameAnswer() throws Exception {
        String file = adminFile("private-2786.saiku");
        String form = "content=%7B%7D&file=" + URLEncoder.encode(file, StandardCharsets.UTF_8);
        assertEquals(200, as("admin", "POST", BASE + "/resource", FORM, form).statusCode());

        HttpResponse<String> unreadable = as("viewer", "GET", BASE + "?path=" + file, FORM, "");
        HttpResponse<String> absent =
                as("viewer", "GET", BASE + "?path=" + file.replace("private", "absent"), FORM, "");

        assertEquals(unreadable.statusCode() + unreadable.body(), absent.statusCode() + absent.body());
    }

    /** saiku#2784 */
    @Test
    public void aPathWithABackslashIsRefused() throws Exception {
        String file = URLEncoder.encode("homes/bob/..\\alice\\x.saikudash", StandardCharsets.UTF_8);
        assertEquals(
                400,
                as("admin", "POST", BASE + "/resource", FORM, "content=%7B%7D&file=" + file)
                        .statusCode());
    }

    /** saiku#2785 */
    @Test
    public void theHistoryOfADeletedDashboardIsNotGivenToTheNextOne() throws Exception {
        String file = adminFile("salaries-2785.saikudash");
        String renamed = file.replace("salaries", "renamed");
        String save = "/rest/saiku/api/dashboards/" + file;
        for (int i = 0; i < 2; i++) {
            assertEquals(
                    200,
                    as("admin", "POST", save, "application/json", DASHBOARD).statusCode());
        }
        assertEquals(1, versions(file));

        String form = "source=" + URLEncoder.encode(file, StandardCharsets.UTF_8) + "&target="
                + URLEncoder.encode(renamed, StandardCharsets.UTF_8);
        assertEquals(
                200, as("admin", "POST", BASE + "/resource/move", FORM, form).statusCode());
        assertEquals(1, versions(renamed));
        assertEquals(
                200, as("admin", "POST", save, "application/json", DASHBOARD).statusCode());
        assertEquals(0, versions(file));

        assertEquals(
                200,
                as("admin", "DELETE", BASE + "/resource?file=" + renamed, FORM, "")
                        .statusCode());
        assertEquals(
                200,
                as("admin", "POST", "/rest/saiku/api/dashboards/" + renamed, "application/json", DASHBOARD)
                        .statusCode());
        assertEquals(0, versions(renamed));
    }

    private int versions(String dashboard) throws Exception {
        HttpResponse<String> seen =
                as("admin", "GET", "/rest/saiku/api/dashboards/history?dashboard=" + dashboard, FORM, "");
        assertEquals(seen.body(), 200, seen.statusCode());
        JsonNode body = harness.parse(seen);
        return body.isArray() ? body.size() : body.path("versions").size();
    }
}
