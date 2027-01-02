/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.BeforeClass;
import org.junit.Test;

/** Only the listed paths below {@code /rest/saiku/info} are public. */
public class PublicInfoPathsIT {

    private static SaikuItHarness harness;

    @BeforeClass
    public static void boot() throws Exception {
        harness = SaikuItHarness.shared();
    }

    @Test
    public void theListedPathsArePublic() throws Exception {
        for (String path : new String[] {"", "/", "/capabilities", "/mcp.dxt"}) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(harness.baseUrl() + "/rest/saiku/info" + path))
                    .build();
            assertEquals(path, 200, harness.send(request).statusCode());
        }
    }

    @Test
    public void everyOtherPathNeedsALogin() throws Exception {
        for (String path : new String[] {
            "/discover",
            "/discover/",
            "/discover/foodmart/refresh",
            "/query",
            "/query/q1",
            "/query/q1/result/flattened",
            "/export/saiku/xls",
            "/export/saiku/csv",
            "/filters",
            "/org.saiku.datasources",
            "/diagnostics",
            "/other"
        }) {
            assertEquals(path, 401, harness.getAnon("/rest/saiku/info" + path).statusCode());
        }
    }

    @Test
    public void aQueryNeedsALogin() throws Exception {
        for (String path : new String[] {"/query/q1", "/query/q1/result/flattened", "/query/q1/cell/0/1"}) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(harness.baseUrl() + "/rest/saiku/info" + path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Cookie", "XSRF-TOKEN=token")
                    .header("X-XSRF-TOKEN", "token")
                    .POST(HttpRequest.BodyPublishers.ofString("connection=foodmart&catalog=FoodMart&schema=FoodMart"
                            + "&cube=Sales&mdx=select+%7B%5BMeasures%5D.%5BUnit+Sales%5D%7D+on+0+from+%5BSales%5D"))
                    .build();
            HttpResponse<String> response = harness.send(request);
            assertEquals(path + ": " + response.body(), 401, response.statusCode());
        }
    }

    @Test
    public void aLoggedInUserStillHasThem() throws Exception {
        assertEquals(200, harness.getAuth("/rest/saiku/admin/discover").statusCode());
        assertEquals(
                200,
                harness.getAuth("viewer", "admin", "/rest/saiku/viewer/discover")
                        .statusCode());
    }
}
