/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;

/** What a guest who may author can save, and what a reader of the same folder gets to see. */
public class EmbedAuthoringIT {

    private static final String CUBE = "foodmart/FoodMart/FoodMart/Sales";
    private static final String AUTHORING = "/rest/saiku/api/embed/authoring/" + CUBE;
    private static final String FOLDER = "homes/admin/embed-guest-acme/";

    private final SaikuItHarness harness;

    public EmbedAuthoringIT() throws Exception {
        harness = SaikuItHarness.shared();
    }

    private String mint(String kind, String path) throws Exception {
        HttpResponse<String> minted = harness.postAuthJson(
                "/rest/saiku/api/embed/tokens",
                "{\"resourceKind\":\"" + kind + "\",\"resourcePath\":\"" + path
                        + "\",\"ttlHours\":1,\"tenantId\":\"acme\"}");
        assertEquals(minted.body(), 200, minted.statusCode());
        return harness.parse(minted).path("token").asText();
    }

    /** An embed token that the host page's server signs: the kind that authoring and row filters use. */
    private static String jwt(String kind, String path, String filters) throws Exception {
        String secret = "embed-authoring-it-secret-0123456789";
        System.setProperty("saiku.embed.jwt.secret", secret);
        System.setProperty("saiku.embed.jwt.audience", "saiku-embed");
        String claims = "{\"sub\":\"u\",\"aud\":\"saiku-embed\",\"iss\":\"https://embedder.example\",\"exp\":"
                + (System.currentTimeMillis() / 1000 + 600) + ",\"saiku.owner\":\"admin\",\"saiku.tenantId\":\"acme\","
                + "\"saiku.resourceKind\":\"" + kind + "\",\"saiku.resourcePath\":\"" + path + "\""
                + (filters == null ? "" : ",\"saiku.filters\":" + filters) + "}";
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String signed = b64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signed + "." + b64.encodeToString(mac.doFinal(signed.getBytes(StandardCharsets.UTF_8)));
    }

    private HttpResponse<String> post(String token, String path, String json) throws Exception {
        return harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + path))
                .header("X-Saiku-Embed-Token", token)
                .header("Content-Type", "application/json")
                // Any client that is not a browser can send a pair of its own.
                .header("Cookie", "XSRF-TOKEN=it")
                .header("X-XSRF-TOKEN", "it")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build());
    }

    private static String dashboard(String tile) {
        return "{\"name\":\"board\",\"dashboard\":{\"id\":\"b\",\"name\":\"board\",\"layout\":{\"tiles\":[" + tile
                + "]}}}";
    }

    @Test
    public void aGuestCannotReadAnotherCubeThroughASavedTile() throws Exception {
        String author = jwt("authoring", CUBE, null);
        String text = "{\"id\":\"t\",\"type\":\"text\",\"text\":\"hello\"}";
        HttpResponse<String> first = post(author, AUTHORING + "/dashboard", dashboard(text));
        assertEquals(first.body(), 200, first.statusCode());
        String reader = mint("dashboard", FOLDER + "board.saikudash");

        String inline = "{\"id\":\"t\",\"type\":\"chart\",\"query\":{\"kind\":\"inline\",\"body\":{"
                + "\"cube\":{\"connectionName\":\"foodmart\",\"catalog\":\"FoodMart\",\"schema\":\"FoodMart\","
                + "\"cubeName\":\"HR\"},\"measures\":[{\"name\":\"Org Salary\"}]}}}";
        HttpResponse<String> saved = post(author, AUTHORING + "/dashboard", dashboard(inline));
        HttpResponse<String> seen =
                post(reader, "/rest/saiku/api/embed/dashboard/" + FOLDER + "board.saikudash/tile/t/query", "{}");

        assertEquals("the tile answers: " + seen.body(), 404, seen.statusCode());
        assertEquals(saved.body(), 400, saved.statusCode());
    }

    @Test
    public void aSaveByTheGuestStopsALinkThatTheOwnerMade() throws Exception {
        String author = jwt("authoring", CUBE, null);
        String name = "\"name\":\"board\"";
        String one =
                dashboard("{\"id\":\"t\",\"type\":\"text\",\"text\":\"one\"}").replaceFirst(name, "\"name\":\"two\"");
        assertEquals(200, post(author, AUTHORING + "/dashboard", one).statusCode());
        String reader = mint("dashboard", FOLDER + "two.saikudash");
        String view = "/rest/saiku/api/embed/dashboard/" + FOLDER + "two.saikudash";
        HttpRequest read = HttpRequest.newBuilder(URI.create(harness.baseUrl() + view))
                .header("X-Saiku-Embed-Token", reader)
                .GET()
                .build();
        assertEquals(200, harness.send(read).statusCode());

        assertEquals(
                200,
                post(author, AUTHORING + "/dashboard", one.replace("\"one\"", "\"changed\""))
                        .statusCode());
        assertEquals(409, harness.send(read).statusCode());
    }

    /** What the creator in the browser sends still saves, and its dashboard still draws. */
    @Test
    public void theGuestsOwnQueryAndDashboardWork() throws Exception {
        String author = jwt("authoring", CUBE, null);
        String query = "{\"name\":\"q\",\"query\":{\"name\":\"embed-creator\",\"type\":\"QUERYMODEL\","
                + "\"queryType\":\"OLAP\",\"parameters\":{},\"typedParameters\":[],\"queryModel\":{\"axes\":{"
                + "\"FILTER\":{\"location\":\"FILTER\",\"hierarchies\":[],\"nonEmpty\":false},"
                + "\"COLUMNS\":{\"location\":\"COLUMNS\",\"hierarchies\":[],\"nonEmpty\":true},"
                + "\"ROWS\":{\"location\":\"ROWS\",\"hierarchies\":[],\"nonEmpty\":true}},"
                + "\"calculatedMembers\":[],\"calculatedMeasures\":[],\"namedSets\":[],"
                + "\"details\":{\"axis\":\"COLUMNS\",\"location\":\"BOTTOM\",\"measures\":[{\"name\":\"NAME\","
                + "\"uniqueName\":\"[Measures].[Unit Sales]\",\"caption\":\"Unit Sales\",\"type\":\"EXACT\","
                + "\"aggs\":[]}]}}}}";
        HttpResponse<String> saved =
                post(author, AUTHORING + "/query", query.replace("NAME", "[Measures].[Unit Sales]"));
        assertEquals(saved.body(), 200, saved.statusCode());
        String tile = "{\"id\":\"t\",\"type\":\"chart\",\"query\":{\"kind\":\"reference\",\"path\":\"/" + FOLDER
                + "q.saiku\"}}";
        HttpResponse<String> board = post(
                author,
                AUTHORING + "/dashboard",
                dashboard(tile).replaceFirst("\"name\":\"board\"", "\"name\":\"three\""));
        assertEquals(board.body(), 200, board.statusCode());
        HttpResponse<String> rows = post(
                mint("dashboard", FOLDER + "three.saikudash"),
                "/rest/saiku/api/embed/dashboard/" + FOLDER + "three.saikudash/tile/t/query",
                "{}");
        assertEquals(rows.body(), 200, rows.statusCode());
        assertEquals(
                rows.body(),
                true,
                rows.body().contains("266,773") || rows.body().contains("266773"));

        // A permitted unique name with another name selects the permitted one.
        HttpResponse<String> other = post(author, AUTHORING + "/preview", query.replace("NAME", "Store Cost"));
        assertEquals(other.body(), 200, other.statusCode());
        assertEquals(
                other.body(),
                true,
                other.body().contains("266,773") || other.body().contains("266773"));
    }

    /** The row filter of a token holds for the list of members and for the whole AI and authoring kind. */
    @Test
    public void theRowFilterOfATokenHoldsEverywhere() throws Exception {
        String path = "homes/admin/members-it.saikudash";
        String board = "{\"id\":\"m\",\"name\":\"m\",\"layout\":{\"tiles\":[{\"id\":\"f\",\"type\":\"filter\","
                + "\"cube\":{\"connectionName\":\"foodmart\",\"catalog\":\"FoodMart\",\"schema\":\"FoodMart\","
                + "\"cubeName\":\"Sales\"},\"target\":{\"dimension\":\"Store\",\"hierarchy\":\"Stores\","
                + "\"level\":\"Store Country\"}}]}}";
        HttpResponse<String> saved = harness.postAuthJson("/rest/saiku/api/dashboards/" + path, board);
        assertEquals(saved.body(), 200, saved.statusCode());

        String members = "/rest/saiku/api/embed/dashboard/" + path + "/tile/f/members";
        String all = get(jwt("dashboard", path, null), members).body();
        assertTrue(all, all.contains("Canada") && all.contains("USA"));
        int at = all.indexOf("\"uniqueName\":\"", all.lastIndexOf('{', all.indexOf("USA"))) + 14;
        String usa = all.substring(at, all.indexOf('"', at));
        String filter = "[{\"dimension\":\"Store\",\"hierarchy\":\"Stores\",\"level\":\"Store Country\","
                + "\"members\":[\"" + usa + "\"]}]";
        String some = get(jwt("dashboard", path, filter), members).body();
        assertTrue(some, some.contains("USA") && !some.contains("Canada"));

        assertEquals(
                403, get(jwt("authoring", CUBE, filter), AUTHORING + "/context").statusCode());
        assertEquals(
                403,
                post(
                                jwt("ai", CUBE, filter),
                                "/rest/saiku/api/embed/ai/" + CUBE + "/ask",
                                "{\"question\":\"sales per country\"}")
                        .statusCode());
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        return harness.send(HttpRequest.newBuilder(URI.create(harness.baseUrl() + path))
                .header("X-Saiku-Embed-Token", token)
                .GET()
                .build());
    }
}
