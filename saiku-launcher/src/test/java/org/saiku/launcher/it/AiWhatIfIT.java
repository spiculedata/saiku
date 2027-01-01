/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** saiku#2774: what-if on a cube with scenarios, where the name of a customer is PII. */
public class AiWhatIfIT {

    private static final String NAME = "whatifmart";

    private SaikuItHarness harness;

    @Before
    public void createDatasource() throws Exception {
        harness = SaikuItHarness.shared();
        FoodMartVariant.create(
                harness,
                NAME,
                "(?s)<Cube name='Sales'(.*?<Level attribute='Name'>\\s*<Annotations>)",
                "<Cube name='Sales' enableScenarios='true'$1<Annotation name='saiku.semantic.pii'>true</Annotation>");
    }

    @After
    public void deleteDatasource() throws Exception {
        FoodMartVariant.delete(harness, NAME);
    }

    private HttpResponse<String> whatIf(String measure, String level, String member) throws Exception {
        return harness.postAuthJson(
                "/rest/saiku/api/ai/scenario/whatif",
                """
                {"connection": "%s", "cube": "Sales", "measure": "%s", "level": "%s", "member": "%s", "value": 100000}"""
                        .formatted(NAME, measure, level, member));
    }

    @Test
    public void anAllowedLevelStillWorks() throws Exception {
        HttpResponse<String> response =
                whatIf("Unit Sales", "[Product].[Products].[Product Family]", "[Product].[Products].[Drink]");
        assertEquals(response.body(), 200, response.statusCode());
        JsonNode body = harness.parse(response);
        assertEquals(3, body.path("rows").size());
        assertEquals(266773, body.path("actualTotal").asInt());
    }

    @Test
    public void aPiiLevelIsRefused() throws Exception {
        HttpResponse<String> response = whatIf(
                "Unit Sales",
                "[Customer].[Customers].[Name]",
                "[Customer].[Customers].[USA].[WA].[Spokane].[Mary Francis Benigar]");
        assertEquals(response.body(), 400, response.statusCode());
        assertFalse(response.body(), response.body().contains("Benigar"));
    }

    @Test
    public void anErrorHasOnlyAReference() throws Exception {
        HttpResponse<String> response = harness.postAuthJson(
                "/rest/saiku/api/ai/scenario/whatif",
                """
                {"connection": "foodmart", "cube": "Sales", "measure": "Unit Sales", "value": 1,
                 "level": "[Product].[Products].[Product Family]", "member": "[Product].[Products].[Drink]"}""");
        assertEquals("the demo cube has no scenarios: " + response.body(), 500, response.statusCode());
        String error = harness.parse(response).path("error").asText();
        assertTrue(error, error.matches("what-if failed \\(reference [0-9a-f]{8}\\)"));
    }
}
