/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * End-to-end Saiku user workflow ITs. Where the per-resource ITs each pin a
 * specific contract, this class threads several endpoints together the way the
 * SPA actually uses them — so coupling bugs (e.g., schema → query → cellset
 * mismatch) surface even when the individual endpoints look fine in isolation.
 */
public class UserWorkflowIT {

    private static SaikuItHarness harness;
    // Deliberately the pre-saiku#1871 spelling — this whole workflow exercising the legacy
    // `unknown_` name end to end is what proves existing saved content survives the rename.
    private static final String CUBE = "unknown_foodmart/FoodMart/FoodMart/Sales";

    @BeforeClass
    public static void boot() throws Exception {
        harness = SaikuItHarness.shared();
    }

    @Test
    public void discoverThenAiQuery_endToEnd() throws Exception {
        // Step 1: enumerate cubes via /api/ai/cubes
        HttpResponse<String> cubes = harness.getAuth("/rest/saiku/api/ai/cubes");
        assertEquals(200, cubes.statusCode());
        boolean salesPresent = false;
        for (JsonNode c : harness.parse(cubes)) {
            if ("Sales".equals(c.path("cubeName").asText())) {
                salesPresent = true;
                break;
            }
        }
        assertTrue("Sales cube must be discoverable", salesPresent);

        // Step 2: fetch the cube schema
        HttpResponse<String> schema = harness.getAuth("/rest/saiku/api/ai/schema/" + CUBE);
        assertEquals(200, schema.statusCode());
        JsonNode schemaBody = harness.parse(schema);
        // Read a measure name from the live schema and use it in step 3 to
        // prove the discover → query coupling holds end-to-end.
        JsonNode measures = schemaBody.path("measures");
        assertTrue("schema must expose at least one measure", measures.fields().hasNext());
        String firstMeasureName =
                measures.fields().next().getValue().path("name").asText();
        assertFalse("measure name must be non-blank", firstMeasureName.isBlank());

        // Step 3: query that measure
        String body =
                """
                {
                  "cube": "%s",
                  "measures": [{"name": "%s"}],
                  "rows": [{"dimension": "Product", "hierarchy": "Products", "level": "Product Family"}]
                }
                """
                        .formatted(CUBE, firstMeasureName);
        HttpResponse<String> query = harness.postAuthJson("/rest/saiku/api/ai/query", body);
        assertEquals(200, query.statusCode());
        JsonNode queryBody = harness.parse(query);
        assertEquals("SUCCESS", queryBody.path("status").asText());
        assertEquals(
                "schema-derived query must return all 3 product families",
                3,
                queryBody.path("totalRows").asInt());
    }

    @Test
    public void legacyDiscoverThenLegacyExecute_endToEnd() throws Exception {
        // Walk the older OlapDiscoverResource → Query2Resource path that
        // pre-AiQueryResource clients use.
        HttpResponse<String> conns = harness.getAuth("/rest/saiku/admin/discover");
        assertEquals(200, conns.statusCode());
        boolean foundFoodmart = false;
        for (JsonNode c : harness.parse(conns)) {
            if ("foodmart".equals(c.path("name").asText())) {
                foundFoodmart = true;
                break;
            }
        }
        assertTrue(foundFoodmart);

        // The discover route resolves to a CubeMetadata; we don't read it
        // here. Jump straight to executing a vanilla MDX statement via the
        // /api/query/execute endpoint.
        String mdx =
                """
                {
                  "name": "workflow-it",
                  "cube": {
                    "connection": "unknown_foodmart",
                    "catalog": "FoodMart",
                    "schema": "FoodMart",
                    "name": "Sales",
                    "uniqueName": "[Sales]"
                  },
                  "mdx": "SELECT NON EMPTY {[Measures].[Store Sales]} ON COLUMNS, NON EMPTY {[Product].[Products].[Product Family].Members} ON ROWS FROM [Sales]"
                }
                """;
        HttpResponse<String> exec = harness.postAuthJson("/rest/saiku/api/query/execute", mdx);
        assertEquals(200, exec.statusCode());
        JsonNode r = harness.parse(exec);
        assertTrue("cellset shape present", r.has("cellset"));
        assertTrue(r.path("cellset").isArray());
        // header row + 3 product families = 4 rows minimum
        assertTrue(
                "cellset must contain at least header + 3 product families, got "
                        + r.path("cellset").size(),
                r.path("cellset").size() >= 4);
    }

    /**
     * saiku#2449 — the SCIM leaver workflow, end to end over HTTP: console-create an H2 row for
     * the seeded properties user {@code scimleaver}, mint a SCIM bearer, PATCH
     * {@code active:false} through /rest/scim/v2 and watch the basic login start refusing;
     * re-activate and watch it answer again.
     *
     * <p>The PATCH step is the regression lock for the bug itself: with {@code scimAuthFilter}
     * registered {@code before="FIRST"}, Spring Security 6's SecurityContextHolderFilter replaced
     * the principal the filter had installed and every bearer call answered 401 — this test could
     * not even list the directory. The account exists in BOTH stores on purpose (properties row
     * vouches for the credential, H2 row carries the ENABLED flag the AccountStatusPolicy
     * enforces), so the deactivation is observable as a refused login, not a vacuous 401.
     */
    @Test
    public void scimDeactivate_revokesLogin() throws Exception {
        // 1. Console-create the H2 row. The password is policy-validated but inert: no
        //    AuthenticationProvider reads the H2 hash (saiku#1514). Login auth comes from the
        //    seeded properties row (password "admin", same as viewer).
        HttpResponse<String> created = harness.postAuthJson(
                "/rest/saiku/admin/users",
                "{\"username\":\"scimleaver\",\"email\":\"scimleaver@example.com\","
                        + "\"password\":\"ScimLeaver-2449!\",\"roles\":[\"ROLE_USER\"]}");
        assertEquals(
                "console-create of the scimleaver row must succeed, body=" + created.body(), 200, created.statusCode());

        // 2. Mint a SCIM bearer through the admin surface.
        HttpResponse<String> minted =
                harness.postAuthJson("/rest/saiku/admin/scim/tokens", "{\"label\":\"it-2449\",\"idp\":\"it\"}");
        assertEquals("token mint must succeed, body=" + minted.body(), 201, minted.statusCode());
        String bearer = harness.parse(minted).path("token").asText();
        assertFalse("mint response must carry the one-time secret", bearer.isBlank());

        // 3. A valid bearer must reach the SCIM surface (saiku#2449: this used to 401).
        HttpResponse<String> list = scim("GET", "/rest/scim/v2/Users?startIndex=1&count=1000", bearer, null);
        assertEquals(
                "SCIM directory listing with a valid bearer must answer 200, body=" + list.body(),
                200,
                list.statusCode());

        // 4. An absent and an invalid bearer must both stay 401 (the filter is still the boundary).
        assertEquals(
                "SCIM call without a bearer must stay 401",
                401,
                scim("GET", "/rest/scim/v2/Users", null, null).statusCode());
        assertEquals(
                "SCIM call with an unknown bearer must stay 401",
                401,
                scim("GET", "/rest/scim/v2/Users", "not-a-real-secret", null).statusCode());

        // 5. Find the leaver's SCIM id from the directory.
        String leaverId = null;
        for (JsonNode u : harness.parse(list).path("Resources")) {
            if ("scimleaver".equals(u.path("userName").asText())) {
                leaverId = u.path("id").asText();
                break;
            }
        }
        assertFalse("scimleaver must be listed by the SCIM directory", leaverId == null || leaverId.isBlank());

        // 6. PATCH active:false — the IdP deprovision call. Must be 2xx (the bug 401'd here),
        //    and the change must be visible on a subsequent read.
        HttpResponse<String> deactivated = scim(
                "PATCH",
                "/rest/scim/v2/Users/" + leaverId,
                bearer,
                "{\"Operations\":[{\"op\":\"replace\",\"path\":\"active\",\"value\":false}]}");
        assertEquals(
                "SCIM PATCH active:false must succeed with a valid bearer, body=" + deactivated.body(),
                200,
                deactivated.statusCode());
        assertFalse(
                "deactivated user must read back active=false",
                harness.parse(scim("GET", "/rest/scim/v2/Users/" + leaverId, bearer, null))
                        .path("active")
                        .asBoolean(true));

        // 7. The leaver's basic login is refused. The policy caches row lookups for ~2s, so poll
        //    briefly for the revocation to land.
        HttpResponse<String> refused =
                pollBasicUntil("scimleaver", "/rest/saiku/api/discover", 401, Duration.ofSeconds(10));
        assertEquals("deactivated account must be refused at login, body=" + refused.body(), 401, refused.statusCode());

        // 8. Re-activate through SCIM; the leaver is a person again.
        HttpResponse<String> reactivated = scim(
                "PATCH",
                "/rest/scim/v2/Users/" + leaverId,
                bearer,
                "{\"Operations\":[{\"op\":\"replace\",\"path\":\"active\",\"value\":true}]}");
        assertEquals("SCIM PATCH active:true must succeed, body=" + reactivated.body(), 200, reactivated.statusCode());
        HttpResponse<String> readmitted =
                pollBasicUntil("scimleaver", "/rest/saiku/api/discover", 200, Duration.ofSeconds(10));
        assertEquals("re-activated account must log in again, body=" + readmitted.body(), 200, readmitted.statusCode());
    }

    /** Raw SCIM call: bearer auth, SCIM media type, any method. */
    private HttpResponse<String> scim(String method, String path, String bearer, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(harness.baseUrl() + path))
                .timeout(Duration.ofSeconds(60))
                .header("Accept", "application/scim+json, application/json");
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        if (json != null) {
            b.header("Content-Type", "application/scim+json");
            b.method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return harness.send(b.build());
    }

    /**
     * Drive a basic-auth GET until it answers {@code expected} — the account-status policy caches
     * H2 lookups for ~2s, so a revocation or re-admission lands on a later request, not the very
     * first. Returns the last response (caller asserts on it, so the failure names the body).
     */
    private HttpResponse<String> pollBasicUntil(String user, String path, int expected, Duration timeout)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        HttpResponse<String> resp = harness.getAuth(user, "admin", path);
        while (resp.statusCode() != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(250);
            resp = harness.getAuth(user, "admin", path);
        }
        return resp;
    }
}
