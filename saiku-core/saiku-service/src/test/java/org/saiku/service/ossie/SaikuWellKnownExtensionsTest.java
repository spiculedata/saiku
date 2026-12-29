/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import bi.saiku.ossie.model.CustomExtension;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/**
 * Parsing behaviour + backward-compatibility guarantees for the SAIKU vendor well-knowns
 * (saiku#1409): {@code display}, {@code roles}, and the graded {@code pii} shape.
 */
public class SaikuWellKnownExtensionsTest {

    @Test
    public void nullOrEmptyReturnsEmpty() {
        assertTrue(SaikuWellKnownExtensions.read(null).isEmpty());
        assertTrue(SaikuWellKnownExtensions.read(List.of()).isEmpty());
    }

    @Test
    public void nonSaikuVendorReturnsEmpty() {
        SaikuWellKnownExtensions.Parsed w =
                SaikuWellKnownExtensions.read(List.of(saiku("BIRST", "{\"display\":{\"caption\":\"X\"}}")));
        assertTrue(w.isEmpty());
    }

    @Test
    public void malformedJsonReturnsEmpty() {
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "not json at all")));
        assertTrue(w.isEmpty());
    }

    @Test
    public void parsesDisplay() {
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(
                List.of(
                        saiku(
                                "SAIKU",
                                "{\"display\":{\"caption\":\"Net Revenue\",\"format\":\"$#,##0.00\",\"unit\":\"USD\",\"hidden\":false}}")));
        assertNotNull(w.display());
        assertEquals("Net Revenue", w.display().caption());
        assertEquals("$#,##0.00", w.display().format());
        assertEquals("USD", w.display().unit());
        assertFalse(w.display().hidden());
    }

    @Test
    public void parsesHiddenOnly() {
        SaikuWellKnownExtensions.Parsed w =
                SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"display\":{\"hidden\":true}}")));
        assertNotNull(w.display());
        assertTrue(w.display().hidden());
        assertNull(w.display().caption());
    }

    @Test
    public void displayWithOnlyDefaultsReturnsNull() {
        // `hidden:false` with no other fields is functionally empty — no overlay to apply.
        SaikuWellKnownExtensions.Parsed w =
                SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"display\":{\"hidden\":false}}")));
        assertNull(w.display());
    }

    @Test
    public void parsesRoles() {
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(
                saiku("SAIKU", "{\"roles\":{\"allow\":[\"ROLE_SALES\",\"ROLE_ANALYST\"],\"deny\":[\"ROLE_EMBED\"]}}")));
        assertNotNull(w.roles());
        assertEquals(Set.of("ROLE_SALES", "ROLE_ANALYST"), w.roles().allow());
        assertEquals(Set.of("ROLE_EMBED"), w.roles().deny());
    }

    @Test
    public void rolesEmptyBothReturnsNull() {
        SaikuWellKnownExtensions.Parsed w =
                SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"roles\":{\"allow\":[],\"deny\":[]}}")));
        assertNull(w.roles());
    }

    @Test
    public void rolesPermits() {
        SaikuWellKnownExtensions.Roles r = new SaikuWellKnownExtensions.Roles(
                Set.of("ROLE_SALES", "ROLE_ANALYST"), Set.of("ROLE_EMBED"), List.of());

        assertTrue(r.permits(Set.of("ROLE_SALES")));
        assertTrue(r.permits(Set.of("ROLE_ANALYST", "ROLE_ADMIN")));
        assertFalse("no allowed role", r.permits(Set.of("ROLE_ADMIN")));
        assertFalse("deny overrides allow", r.permits(Set.of("ROLE_SALES", "ROLE_EMBED")));
        assertFalse("null caller = no roles", r.permits(null));
    }

    @Test
    public void emptyAllowMeansAllowAll() {
        SaikuWellKnownExtensions.Roles r =
                new SaikuWellKnownExtensions.Roles(Set.of(), Set.of("ROLE_EMBED"), List.of());
        assertTrue(r.permits(Set.of("ROLE_ANYTHING")));
        assertTrue(r.permits(Set.of()));
        assertFalse(r.permits(Set.of("ROLE_EMBED", "ROLE_OTHER")));
    }

    @Test
    public void parsesRowPredicates() {
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(saiku(
                "SAIKU",
                "{\"roles\":{\"row_predicates\":["
                        + "{\"role\":\"ROLE_APAC\",\"expression\":\"REGION IN ('APAC','Japan')\"},"
                        + "{\"role\":\"ROLE_EMEA\",\"expression\":\"REGION = 'EMEA'\"}]}}")));
        assertNotNull(w.roles());
        assertTrue(
                "allow/deny absent, row_predicates alone is enough to keep the roles block",
                w.roles().allow().isEmpty());
        assertEquals(
                List.of(
                        new SaikuWellKnownExtensions.Roles.RowPredicate("ROLE_APAC", "REGION IN ('APAC','Japan')"),
                        new SaikuWellKnownExtensions.Roles.RowPredicate("ROLE_EMEA", "REGION = 'EMEA'")),
                w.roles().rowPredicates());
    }

    @Test
    public void rowPredicateEntryMissingRoleOrExpressionIsSkipped() {
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(saiku(
                "SAIKU",
                "{\"roles\":{\"row_predicates\":["
                        + "{\"role\":\"ROLE_APAC\"},"
                        + "{\"expression\":\"1=1\"},"
                        + "{\"role\":\"ROLE_OK\",\"expression\":\"1=1\"}]}}")));
        assertEquals(
                List.of(new SaikuWellKnownExtensions.Roles.RowPredicate("ROLE_OK", "1=1")),
                w.roles().rowPredicates());
    }

    @Test
    public void parsesLegacyPiiBoolean() {
        // Backwards compat: `pii: true` still means REDACT.
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"pii\":true}")));
        assertEquals(SaikuWellKnownExtensions.PiiLevel.REDACT, w.pii());
    }

    @Test
    public void piiFalseMeansAbsent() {
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"pii\":false}")));
        assertNull(w.pii());
    }

    @Test
    public void parsesGradedPiiLevel() {
        assertEquals(
                SaikuWellKnownExtensions.PiiLevel.MASK,
                SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"pii\":{\"level\":\"mask\"}}")))
                        .pii());
        assertEquals(
                SaikuWellKnownExtensions.PiiLevel.HASH,
                SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"pii\":{\"level\":\"HASH\"}}")))
                        .pii());
        assertEquals(
                SaikuWellKnownExtensions.PiiLevel.REDACT,
                SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"pii\":{\"level\":\"redact\"}}")))
                        .pii());
    }

    @Test
    public void unknownPiiLevelReturnsNull() {
        assertNull(SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", "{\"pii\":{\"level\":\"invisible\"}}")))
                .pii());
    }

    @Test
    public void allThreeWellKnownsCoexist() {
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(saiku(
                "SAIKU",
                "{\"display\":{\"caption\":\"Rev\"},"
                        + "\"roles\":{\"allow\":[\"ROLE_A\"]},"
                        + "\"pii\":{\"level\":\"mask\"}}")));
        assertNotNull(w.display());
        assertNotNull(w.roles());
        assertNotNull(w.pii());
        assertFalse(w.isEmpty());
    }

    @Test
    public void firstSaikuEntryWins() {
        // Two SAIKU entries — the first one is authoritative. Downstream code doesn't need to
        // merge across entries; that would create ordering ambiguity.
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(List.of(
                saiku("SAIKU", "{\"display\":{\"caption\":\"First\"}}"),
                saiku("SAIKU", "{\"display\":{\"caption\":\"Second\"}}")));
        assertEquals("First", w.display().caption());
    }

    @Test
    public void unknownKeysInSaikuBlobAreIgnored() {
        // Unknown keys under SAIKU shouldn't crash parsing — the annotation namespace is
        // deliberately extensible.
        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.read(
                List.of(saiku("SAIKU", "{\"display\":{\"caption\":\"X\"},\"future_extension\":42}")));
        assertNotNull(w.display());
        assertEquals("X", w.display().caption());
    }

    // ---- saiku#2728: both extension forms --------------------------------------------------

    private static final String BLOB =
            "{\"display\":{\"caption\":\"Net Revenue\"},\"roles\":{\"allow\":[\"ROLE_ADMIN\"]},\"pii\":true}";

    private static JsonNode yaml(String text) throws Exception {
        return new ObjectMapper(new YAMLFactory()).readTree(text);
    }

    @Test
    public void readFromNodeReadsLegacyCustomExtensionsWithStringData() throws Exception {
        JsonNode field = yaml("name: revenue\ncustom_extensions:\n- vendor_name: SAIKU\n  data: '" + BLOB + "'\n");

        SaikuWellKnownExtensions.Parsed fromNode = SaikuWellKnownExtensions.readFromNode(field);

        assertEquals(SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", BLOB))), fromNode);
        assertEquals("Net Revenue", fromNode.display().caption());
        assertEquals(SaikuWellKnownExtensions.PiiLevel.REDACT, fromNode.pii());
    }

    @Test
    public void readFromNodeReadsNonportableExtensionsWithObjectData() throws Exception {
        JsonNode field = yaml("name: revenue\nnonportable_extensions:\n- vendor_name: OTHER\n  data: {x: 1}\n"
                + "- vendor_name: SAIKU\n  data: " + BLOB + "\n");

        SaikuWellKnownExtensions.Parsed w = SaikuWellKnownExtensions.readFromNode(field);

        assertEquals(SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", BLOB))), w);
        assertTrue(w.roles().permits(Set.of("ROLE_ADMIN")));
        assertFalse(w.roles().permits(Set.of("ROLE_USER")));
    }

    @Test
    public void readFromNodePrefersNonportableExtensionsWhenBothKeysCarrySaiku() throws Exception {
        JsonNode field = yaml("name: revenue\n"
                + "custom_extensions:\n- vendor_name: SAIKU\n  data: '{\"display\":{\"caption\":\"Legacy\"}}'\n"
                + "nonportable_extensions:\n- vendor_name: SAIKU\n  data: {display: {caption: Current}}\n");

        assertEquals(
                "Current",
                SaikuWellKnownExtensions.readFromNode(field).display().caption());
    }

    @Test
    public void readFromNodeReturnsEmptyForMalformedPayloads() throws Exception {
        for (String body : List.of(
                "nonportable_extensions:\n- vendor_name: SAIKU\n  data: [1, 2]\n",
                "custom_extensions:\n- vendor_name: SAIKU\n  data: 'not json'\n",
                "custom_extensions:\n- vendor_name: SAIKU\n  data: '[1]'\n",
                "nonportable_extensions: {vendor_name: SAIKU, data: {display: {caption: X}}}\n",
                "nonportable_extensions:\n- just a string\n",
                "name: no extensions at all\n")) {
            assertTrue(body, SaikuWellKnownExtensions.readFromNode(yaml(body)).isEmpty());
        }
        assertTrue(SaikuWellKnownExtensions.readFromNode(null).isEmpty());
    }

    @Test
    public void readFromNodeSkipsUnusableEntriesAndFallsBackToTheLegacyKey() throws Exception {
        JsonNode field = yaml("nonportable_extensions:\n"
                + "- vendor_name: SAIKU\n  data: null\n"
                + "- vendor_name: [SAIKU]\n  data: {display: {caption: WrongVendorShape}}\n"
                + "- vendor_name: SAIKU\n  data: [1]\n"
                + "custom_extensions:\n- vendor_name: SAIKU\n  data: 'not json'\n"
                + "- vendor_name: SAIKU\n  data: '{\"display\":{\"caption\":\"Fallback\"}}'\n");

        assertEquals(
                "Fallback",
                SaikuWellKnownExtensions.readFromNode(field).display().caption());
        assertTrue(SaikuWellKnownExtensions.readFromNode(yaml("[1, 2]")).isEmpty());
        assertTrue(SaikuWellKnownExtensions.readFromNode(yaml("just text")).isEmpty());
    }

    @Test
    public void readFromDtosAcceptsLegacyStringData() {
        CustomExtensionDto legacy = new CustomExtensionDto();
        legacy.setVendorName("SAIKU");
        legacy.setData(TextNode.valueOf(BLOB));
        CustomExtensionDto notAnObject = new CustomExtensionDto();
        notAnObject.setVendorName("SAIKU");
        notAnObject.setData(TextNode.valueOf("not json"));

        assertEquals(
                SaikuWellKnownExtensions.read(List.of(saiku("SAIKU", BLOB))),
                SaikuWellKnownExtensions.readFromDtos(List.of(legacy)));
        assertTrue(SaikuWellKnownExtensions.readFromDtos(List.of(notAnObject)).isEmpty());
    }

    private static CustomExtension saiku(String vendor, String data) {
        CustomExtension ext = new CustomExtension();
        ext.setVendorName(vendor);
        ext.setData(data);
        return ext;
    }
}
