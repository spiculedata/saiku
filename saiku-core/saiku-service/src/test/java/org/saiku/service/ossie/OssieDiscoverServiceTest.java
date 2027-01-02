/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.datasources.datasource.SaikuDatasource;
import org.saiku.service.datasource.RepositoryDatasourceManager;
import org.saiku.service.util.exception.SaikuAccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Unit tests for {@link OssieDiscoverService}: build a datasource with an Ossie YAML on disk,
 * install a stub {@link RepositoryDatasourceManager} that overrides only the lookup we care
 * about, and verify the projected {@link OssieModelDto} shape. Using a subclass rather than a
 * mocking framework (Mockito isn't on this module's test classpath) or a hand-rolled interface
 * stub (the {@code IDatasourceManager} surface is huge — 40+ methods).
 */
public class OssieDiscoverServiceTest {

    private OssieDiscoverService service;
    private StubDatasourceManager datasourceManager;
    private Path yaml;

    @Before
    public void setUp() throws Exception {
        yaml = Files.createTempFile("ossie-discover-", ".yaml");
        Files.writeString(
                yaml,
                "version: 0.2.0.dev0\n"
                        + "semantic_model:\n"
                        + "- name: SALES\n"
                        + "  datasets:\n"
                        + "  - name: CUSTOMERS\n"
                        + "    source: public.customers\n"
                        + "    primary_key: [id]\n"
                        + "    fields:\n"
                        + "    - name: id\n"
                        + "      expression:\n"
                        + "        dialects:\n"
                        + "        - dialect: ANSI_SQL\n"
                        + "          expression: id\n"
                        + "    - name: region\n"
                        + "      expression:\n"
                        + "        dialects:\n"
                        + "        - dialect: ANSI_SQL\n"
                        + "          expression: region\n"
                        + "      description: Sales region\n"
                        + "    - name: signup_date\n"
                        + "      expression:\n"
                        + "        dialects:\n"
                        + "        - dialect: ANSI_SQL\n"
                        + "          expression: signup_date\n"
                        + "      dimension:\n"
                        + "        is_time: true\n"
                        + "    - name: full_name\n"
                        + "      expression:\n"
                        + "        dialects:\n"
                        + "        - dialect: ANSI_SQL\n"
                        + "          expression: full_name\n"
                        + "      custom_extensions:\n"
                        + "      - vendor_name: SAIKU\n"
                        + "        data: '{\"pii\":true}'\n"
                        + "  - name: ORDERS\n"
                        + "    source: public.orders\n"
                        + "    fields: []\n"
                        + "  metrics:\n"
                        + "  - name: revenue\n"
                        + "    expression:\n"
                        + "      dialects:\n"
                        + "      - dialect: ANSI_SQL\n"
                        + "        expression: SUM(orders.amount)\n"
                        + "    custom_extensions:\n"
                        + "    - vendor_name: SAIKU\n"
                        + "      data: '{\"aggregation_kind\":\"SUM\"}'\n"
                        + "  relationships:\n"
                        + "  - name: orders_to_customers\n"
                        + "    from: ORDERS\n"
                        + "    to: CUSTOMERS\n"
                        + "    from_columns: [customer_id]\n"
                        + "    to_columns: [id]\n");
        datasourceManager = new StubDatasourceManager();
        service = new OssieDiscoverService();
        service.setDatasourceManager(datasourceManager);
    }

    @After
    public void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (yaml != null) Files.deleteIfExists(yaml);
    }

    private static void authenticateAs(String role) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        "someone", "n/a", List.of(new SimpleGrantedAuthority(role))));
    }

    @Test
    public void theModelOfASecuredDatasourceNeedsARoleThatMaySeeIt() {
        for (String type : List.of("lookup", "one2one")) {
            datasourceManager.put(
                    "SALES",
                    ossieDatasource(
                            "SALES",
                            propsOf(
                                    ISaikuConnection.OSSIE_YAML_KEY,
                                    yaml.toString(),
                                    ISaikuConnection.SECURITY_ENABLED_KEY,
                                    "true",
                                    ISaikuConnection.SECURITY_TYPE_KEY,
                                    type,
                                    ISaikuConnection.SECURITY_LOOKUP_KEY,
                                    "ROLE_SALES=Sales")));
            authenticateAs("ROLE_OTHER");
            assertThrows(type, SaikuAccessDeniedException.class, () -> service.getModel("SALES"));
            assertThrows(type, SaikuAccessDeniedException.class, () -> service.readDocument("SALES"));
            SecurityContextHolder.clearContext();
            assertThrows(type, SaikuAccessDeniedException.class, () -> service.getModel("SALES"));
            authenticateAs("ROLE_ADMIN");
            assertEquals("SALES", service.getModel("SALES").getName());
        }
    }

    @Test
    public void aRoleThatMaySeeTheDatasourceGetsItsModel() {
        datasourceManager.put(
                "SALES",
                ossieDatasource(
                        "SALES",
                        propsOf(
                                ISaikuConnection.OSSIE_YAML_KEY,
                                yaml.toString(),
                                ISaikuConnection.SECURITY_ENABLED_KEY,
                                "true",
                                ISaikuConnection.SECURITY_TYPE_KEY,
                                "lookup",
                                ISaikuConnection.SECURITY_LOOKUP_KEY,
                                "ROLE_SALES=Sales")));
        authenticateAs("ROLE_SALES");
        assertEquals("SALES", service.getModel("SALES").getName());
    }

    @Test
    public void errorsDoNotNameFilesOrTypes() throws Exception {
        datasourceManager.put(
                "GONE", ossieDatasource("GONE", propsOf(ISaikuConnection.OSSIE_YAML_KEY, "/srv/models/gone.yaml")));
        Files.writeString(yaml, "semantic_model: [");
        datasourceManager.put("BAD", ossieDatasource("BAD", propsOf(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString())));
        datasourceManager.put("CUBE", new SaikuDatasource("CUBE", SaikuDatasource.Type.OLAP, new Properties()));
        for (String name : List.of("GONE", "BAD", "CUBE", "NONE")) {
            String message = assertThrows(IllegalArgumentException.class, () -> service.getModel(name))
                    .getMessage();
            assertFalse(message, message.contains("/") || message.contains("OLAP"));
        }
        assertEquals(
                "another type of datasource looks like none at all",
                assertThrows(IllegalArgumentException.class, () -> service.getModel("NONE"))
                        .getMessage()
                        .replace("NONE", "CUBE"),
                assertThrows(IllegalArgumentException.class, () -> service.getModel("CUBE"))
                        .getMessage());
    }

    @Test
    public void theRulesForRolesAreNotInTheExtensions() throws Exception {
        Files.writeString(
                yaml,
                Files.readString(yaml)
                        .replace("'{\"pii\":true}'", "'{\"pii\":true,\"roles\":{\"allow\":[\"ROLE_BOARD\"]}}'"));
        datasourceManager.put(
                "SALES", ossieDatasource("SALES", propsOf(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString())));
        OssieModelDto.Field name =
                service.getModel("SALES").getDatasets().get(0).getFields().get(3);
        assertEquals("still applied", List.of("ROLE_BOARD"), List.copyOf(name.getAllowRoles()));
        String data = String.valueOf(name.getCustomExtensions().get(0).getData());
        assertTrue(data, data.contains("pii"));
        assertFalse(data, data.contains("ROLE_BOARD"));
    }

    @Test
    public void projectsSemanticModelIntoDto() {
        datasourceManager.put(
                "SALES",
                ossieDatasource("SALES", propsOf(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString(), "schema", "SALES")));

        OssieModelDto dto = service.getModel("SALES");

        assertEquals("SALES", dto.getConnection());
        assertEquals("SALES", dto.getName());
        assertEquals(2, dto.getDatasets().size());
        assertEquals("CUSTOMERS", dto.getDatasets().get(0).getName());
        assertEquals("public.customers", dto.getDatasets().get(0).getSource());
        assertEquals(4, dto.getDatasets().get(0).getFields().size());

        OssieModelDto.Field signup = dto.getDatasets().get(0).getFields().get(2);
        assertEquals("signup_date", signup.getName());
        assertTrue("is_time flag must survive", signup.isTime());
        assertFalse(signup.isPii());

        OssieModelDto.Field fullName = dto.getDatasets().get(0).getFields().get(3);
        assertTrue("PII custom_extensions must project through", fullName.isPii());

        assertEquals(1, dto.getMetrics().size());
        OssieModelDto.Metric revenue = dto.getMetrics().get(0);
        assertEquals("revenue", revenue.getName());
        assertEquals("SUM(orders.amount)", revenue.getExpression());
        assertEquals("SUM", revenue.getAggregationKind());

        assertEquals(1, dto.getRelationships().size());
        OssieModelDto.Relationship rel = dto.getRelationships().get(0);
        assertEquals("ORDERS", rel.getFrom());
        assertEquals("CUSTOMERS", rel.getTo());
        assertEquals(List.of("customer_id"), rel.getFromColumns());
    }

    @Test
    public void missingSchemaPropertyFallsBackToFirstModel() {
        datasourceManager.put(
                "SALES", ossieDatasource("SALES", propsOf(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString())));
        OssieModelDto dto = service.getModel("SALES");
        // Only one semantic_model in the fixture — 'SALES' — so fallback returns it.
        assertEquals("SALES", dto.getName());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonOssieDatasource() {
        datasourceManager.put("MDX", new SaikuDatasource("MDX", SaikuDatasource.Type.OLAP, new Properties()));
        service.getModel("MDX");
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsUnknownConnection() {
        service.getModel("no-such");
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsMissingYamlProperty() {
        datasourceManager.put("SALES", ossieDatasource("SALES", new Properties()));
        service.getModel("SALES");
    }

    // ---- synonym + custom_extensions passthrough (#1408 / #1409) ----

    @Test
    public void synonymAliasesPopulatedFromAiContext() throws Exception {
        Path yamlWithSynonyms = Files.createTempFile("ossie-syn-", ".yaml");
        Files.writeString(
                yamlWithSynonyms,
                "version: 0.2.0.dev0\n"
                        + "semantic_model:\n"
                        + "- name: T\n"
                        + "  datasets:\n"
                        + "  - name: customers\n"
                        + "    source: s.c\n"
                        + "    ai_context:\n"
                        + "      synonyms: [clients, buyers]\n"
                        + "    fields:\n"
                        + "    - name: region\n"
                        + "      expression:\n"
                        + "        dialects: [{dialect: ANSI_SQL, expression: r}]\n"
                        + "      ai_context:\n"
                        + "        synonyms: [state, geo]\n"
                        + "  metrics:\n"
                        + "  - name: net_revenue\n"
                        + "    expression:\n"
                        + "      dialects: [{dialect: ANSI_SQL, expression: SUM(x)}]\n"
                        + "    ai_context:\n"
                        + "      synonyms: [revenue, turnover, top-line]\n");
        try {
            datasourceManager.put(
                    "T", ossieDatasource("T", propsOf(ISaikuConnection.OSSIE_YAML_KEY, yamlWithSynonyms.toString())));
            OssieModelDto dto = service.getModel("T");
            assertEquals("net_revenue", dto.getMetricAliases().get("revenue"));
            assertEquals("net_revenue", dto.getMetricAliases().get("turnover"));
            assertEquals("net_revenue", dto.getMetricAliases().get("top-line"));
            assertEquals("customers", dto.getDatasetAliases().get("clients"));
            assertEquals("customers.region", dto.getFieldAliases().get("state"));
            assertEquals("customers.region", dto.getFieldAliases().get("geo"));
        } finally {
            Files.deleteIfExists(yamlWithSynonyms);
        }
    }

    @Test
    public void internalVisibilityExtensionsGetFiltered() throws Exception {
        Path yamlWithInternal = Files.createTempFile("ossie-ext-", ".yaml");
        Files.writeString(
                yamlWithInternal,
                "version: 0.2.0.dev0\n"
                        + "semantic_model:\n"
                        + "- name: T\n"
                        + "  datasets:\n"
                        + "  - name: d\n"
                        + "    source: s.d\n"
                        + "    fields:\n"
                        + "    - name: f\n"
                        + "      expression:\n"
                        + "        dialects: [{dialect: ANSI_SQL, expression: c}]\n"
                        + "      custom_extensions:\n"
                        + "      - vendor_name: PUBLIC\n"
                        + "        data: '{\"note\":\"visible\"}'\n"
                        + "      - vendor_name: INTERNAL\n"
                        + "        data: '{\"visibility\":\"internal\",\"secret\":true}'\n");
        try {
            datasourceManager.put(
                    "T", ossieDatasource("T", propsOf(ISaikuConnection.OSSIE_YAML_KEY, yamlWithInternal.toString())));
            OssieModelDto dto = service.getModel("T");
            var ext = dto.getDatasets().get(0).getFields().get(0).getCustomExtensions();
            // INTERNAL extension filtered out; PUBLIC remains.
            assertEquals(1, ext.size());
            assertEquals("PUBLIC", ext.get(0).getVendorName());
            assertNotNull(ext.get(0).getData());
            assertEquals("visible", ext.get(0).getData().get("note").asText());
        } finally {
            Files.deleteIfExists(yamlWithInternal);
        }
    }

    @Test
    public void descriptionsSurviveProjection() {
        // Belt-and-braces regression guard: a field with a description but no PII extension
        // must not get flagged as pii.
        datasourceManager.put(
                "SALES",
                ossieDatasource("SALES", propsOf(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString(), "schema", "SALES")));
        OssieModelDto dto = service.getModel("SALES");
        OssieModelDto.Field region = dto.getDatasets().get(0).getFields().get(1);
        assertEquals("region", region.getName());
        assertFalse("region has description but no PII marker", region.isPii());
        assertNotNull(region.getDescription());
        assertEquals("Sales region", region.getDescription());
    }

    // ---- well-known extensions (saiku#1409): display, roles, graded pii ----

    @Test
    public void wellKnownExtensionsProjectOntoFields() throws Exception {
        Path wkYaml = Files.createTempFile("ossie-wk-", ".yaml");
        Files.writeString(
                wkYaml,
                "version: 0.2.0.dev0\n"
                        + "semantic_model:\n"
                        + "- name: T\n"
                        + "  datasets:\n"
                        + "  - name: d\n"
                        + "    source: s.d\n"
                        + "    fields:\n"
                        + "    - name: revenue\n"
                        + "      expression:\n"
                        + "        dialects: [{dialect: ANSI_SQL, expression: r}]\n"
                        + "      custom_extensions:\n"
                        + "      - vendor_name: SAIKU\n"
                        + "        data: '{\"display\":{\"caption\":\"Net Revenue\",\"format\":\"$#,##0.00\",\"unit\":\"USD\"}}'\n"
                        + "    - name: ssn\n"
                        + "      expression:\n"
                        + "        dialects: [{dialect: ANSI_SQL, expression: ssn}]\n"
                        + "      custom_extensions:\n"
                        + "      - vendor_name: SAIKU\n"
                        + "        data: '{\"pii\":{\"level\":\"hash\"}}'\n"
                        + "    - name: internal_flag\n"
                        + "      expression:\n"
                        + "        dialects: [{dialect: ANSI_SQL, expression: f}]\n"
                        + "      custom_extensions:\n"
                        + "      - vendor_name: SAIKU\n"
                        + "        data: '{\"display\":{\"hidden\":true},\"roles\":{\"allow\":[\"ROLE_ADMIN\"]}}'\n");
        try {
            datasourceManager.put(
                    "T", ossieDatasource("T", propsOf(ISaikuConnection.OSSIE_YAML_KEY, wkYaml.toString())));
            OssieModelDto dto = service.getModel("T");

            OssieModelDto.Field revenue = dto.getDatasets().get(0).getFields().get(0);
            assertEquals("Net Revenue", revenue.getDisplayCaption());
            assertEquals("$#,##0.00", revenue.getDisplayFormat());
            assertEquals("USD", revenue.getDisplayUnit());
            assertFalse("no hidden flag", revenue.isDisplayHidden());

            OssieModelDto.Field ssn = dto.getDatasets().get(0).getFields().get(1);
            assertEquals("HASH", ssn.getPiiLevel());
            assertTrue("graded pii still flips the legacy boolean", ssn.isPii());

            OssieModelDto.Field internal = dto.getDatasets().get(0).getFields().get(2);
            assertTrue("hidden flag survives", internal.isDisplayHidden());
            assertEquals(List.of("ROLE_ADMIN"), internal.getAllowRoles());
            assertTrue("no deny roles set", internal.getDenyRoles().isEmpty());
        } finally {
            Files.deleteIfExists(wkYaml);
        }
    }

    @Test
    public void wellKnownExtensionsProjectOntoMetrics() throws Exception {
        Path wkYaml = Files.createTempFile("ossie-wk-m-", ".yaml");
        Files.writeString(
                wkYaml,
                "version: 0.2.0.dev0\n"
                        + "semantic_model:\n"
                        + "- name: T\n"
                        + "  datasets: [{name: d, source: s.d, fields: []}]\n"
                        + "  metrics:\n"
                        + "  - name: revenue\n"
                        + "    expression:\n"
                        + "      dialects: [{dialect: ANSI_SQL, expression: SUM(x)}]\n"
                        + "    custom_extensions:\n"
                        + "    - vendor_name: SAIKU\n"
                        + "      data: '{\"display\":{\"caption\":\"Net Revenue\",\"unit\":\"USD\"},\"roles\":{\"deny\":[\"ROLE_EMBED_GUEST\"]}}'\n");
        try {
            datasourceManager.put(
                    "T", ossieDatasource("T", propsOf(ISaikuConnection.OSSIE_YAML_KEY, wkYaml.toString())));
            OssieModelDto dto = service.getModel("T");
            OssieModelDto.Metric revenue = dto.getMetrics().get(0);
            assertEquals("Net Revenue", revenue.getDisplayCaption());
            assertEquals("USD", revenue.getDisplayUnit());
            assertTrue("no allow roles set", revenue.getAllowRoles().isEmpty());
            assertEquals(List.of("ROLE_EMBED_GUEST"), revenue.getDenyRoles());
        } finally {
            Files.deleteIfExists(wkYaml);
        }
    }

    @Test
    public void rowPredicatesProjectOntoDatasets() throws Exception {
        Path wkYaml = Files.createTempFile("ossie-wk-rp-", ".yaml");
        Files.writeString(
                wkYaml,
                "version: 0.2.0.dev0\n"
                        + "semantic_model:\n"
                        + "- name: T\n"
                        + "  datasets:\n"
                        + "  - name: geography\n"
                        + "    source: s.geo\n"
                        + "    fields: []\n"
                        + "    custom_extensions:\n"
                        + "    - vendor_name: SAIKU\n"
                        + "      data: '{\"roles\":{\"row_predicates\":["
                        + "{\"role\":\"ROLE_APAC\",\"expression\":\"REGION IN (''APAC'',''Japan'')\"}]}}'\n"
                        + "  - name: no_predicates\n"
                        + "    source: s.other\n"
                        + "    fields: []\n");
        try {
            datasourceManager.put(
                    "T", ossieDatasource("T", propsOf(ISaikuConnection.OSSIE_YAML_KEY, wkYaml.toString())));
            OssieModelDto dto = service.getModel("T");

            OssieModelDto.Dataset geography = dto.getDatasets().get(0);
            assertEquals(1, geography.getRowPredicates().size());
            assertEquals("ROLE_APAC", geography.getRowPredicates().get(0).getRole());
            assertEquals(
                    "REGION IN ('APAC','Japan')",
                    geography.getRowPredicates().get(0).getExpression());

            OssieModelDto.Dataset noPredicates = dto.getDatasets().get(1);
            assertTrue(
                    "dataset without the extension has no row predicates",
                    noPredicates.getRowPredicates().isEmpty());
        } finally {
            Files.deleteIfExists(wkYaml);
        }
    }

    // ---- Ossie 0.3.0.dev0 documents: portable sql first, declared datatype projected ----

    /** Roles, PII and row predicates written only under nonportable_extensions must be enforced. */
    @Test
    public void currentDocumentEnforcesRolesFromNonportableExtensions() throws Exception {
        Path current = Files.createTempFile("ossie-current-roles-", ".yaml");
        Files.writeString(
                current,
                "version: 0.3.0.dev0\n"
                        + "name: CUR\n"
                        + "datasets:\n"
                        + "- name: items\n"
                        + "  source: items\n"
                        + "  fields:\n"
                        + "  - name: id\n"
                        + "    expression: {sql: id}\n"
                        + "  - name: ssn\n"
                        + "    expression: {sql: ssn}\n"
                        + "    nonportable_extensions:\n"
                        + "    - vendor_name: SAIKU\n"
                        + "      data: {pii: true, roles: {allow: [ROLE_ADMIN]}}\n"
                        + "  nonportable_extensions:\n"
                        + "  - vendor_name: SAIKU\n"
                        + "    data: {roles: {row_predicates: [{role: ROLE_APAC, expression: \"REGION = 'APAC'\"}]}}\n"
                        + "metrics:\n"
                        + "- name: margin\n"
                        + "  expression: {sql: SUM(items.id)}\n"
                        + "  nonportable_extensions:\n"
                        + "  - vendor_name: SAIKU\n"
                        + "    data: {roles: {deny: [ROLE_APAC]}}\n");
        try {
            datasourceManager.put(
                    "CUR", ossieDatasource("CUR", propsOf(ISaikuConnection.OSSIE_YAML_KEY, current.toString())));
            OssieModelDto dto = service.getModel("CUR");
            assertTrue(dto.getDatasets().get(0).getFields().get(1).isPii());

            java.util.Set<String> apac = java.util.Set.of("ROLE_APAC");
            assertEquals(
                    List.of("REGION = 'APAC'"),
                    OssieRoleContext.resolve(apac, dto).rowPredicatesFor("items"));
            OssieModelDto visible = OssieRoleContext.filterHidden(dto, apac);
            assertEquals(1, visible.getDatasets().get(0).getFields().size());
            assertEquals("id", visible.getDatasets().get(0).getFields().get(0).getName());
            assertTrue(visible.getMetrics().isEmpty());

            OssieModelDto admin = OssieRoleContext.filterHidden(dto, java.util.Set.of("ROLE_ADMIN"));
            assertEquals(2, admin.getDatasets().get(0).getFields().size());
            assertEquals(1, admin.getMetrics().size());
        } finally {
            Files.deleteIfExists(current);
        }
    }

    @Test
    public void currentDocumentPrefersPortableSqlAndProjectsDatatype() throws Exception {
        Path current = Files.createTempFile("ossie-current-", ".yaml");
        Files.writeString(
                current,
                "version: 0.3.0.dev0\n"
                        + "name: CUR\n"
                        + "datasets:\n"
                        + "- name: items\n"
                        + "  source: items\n"
                        + "  primary_key: [id]\n"
                        + "  fields:\n"
                        + "  - name: id\n"
                        + "    datatype: Integer\n"
                        + "    expression: {sql: id}\n"
                        + "  - name: code\n"
                        + "    datatype: String\n"
                        + "    expression:\n"
                        + "      sql: code_col\n"
                        + "      nonportable_dialects: [{dialect: ANSI_SQL, expression: legacy_code}]\n"
                        + "  - name: legacy_only\n"
                        + "    expression:\n"
                        + "      nonportable_dialects: [{dialect: ANSI_SQL, expression: lo}]\n"
                        + "  - name: sold_on\n"
                        + "    datatype: Date\n"
                        + "    expression: {sql: sold_on}\n"
                        + "metrics:\n"
                        + "- name: total\n"
                        + "  expression:\n"
                        + "    sql: SUM(items.id)\n"
                        + "    nonportable_dialects: [{dialect: ANSI_SQL, expression: SUM(x)}]\n");
        try {
            datasourceManager.put(
                    "CUR", ossieDatasource("CUR", propsOf(ISaikuConnection.OSSIE_YAML_KEY, current.toString())));
            OssieModelDto dto = service.getModel("CUR");
            OssieModelDto.Dataset items = dto.getDatasets().get(0);
            OssieModelDto.Field id = items.getFields().get(0);
            OssieModelDto.Field code = items.getFields().get(1);
            OssieModelDto.Field legacyOnly = items.getFields().get(2);
            OssieModelDto.Field soldOn = items.getFields().get(3);
            assertEquals("code_col", code.getExpression());
            assertEquals("String", code.getDatatype());
            assertEquals("Integer", id.getDatatype());
            assertEquals("lo", legacyOnly.getExpression());
            assertEquals(null, legacyOnly.getDatatype());
            assertTrue("a Date field is a time dimension", soldOn.isTime());
            assertEquals("SUM(items.id)", dto.getMetrics().get(0).getExpression());
        } finally {
            Files.deleteIfExists(current);
        }
    }

    private static SaikuDatasource ossieDatasource(String name, Properties props) {
        return new SaikuDatasource(name, SaikuDatasource.Type.OSSIE, props);
    }

    private static Properties propsOf(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i + 1 < kv.length; i += 2) p.setProperty(kv[i], kv[i + 1]);
        return p;
    }

    /**
     * Subclass of the real {@link RepositoryDatasourceManager} that overrides only the two
     * {@code getDatasource} lookups the discover service uses. Extending the real class rather
     * than the interface avoids stubbing the 40+ other {@code IDatasourceManager} methods.
     * Never calls {@code load()} or any repository code, so the parent's uninitialised state
     * is fine.
     */
    static final class StubDatasourceManager extends RepositoryDatasourceManager {
        private final Map<String, SaikuDatasource> map = new HashMap<>();

        void put(String name, SaikuDatasource ds) {
            map.put(name, ds);
        }

        @Override
        public SaikuDatasource getDatasource(String datasourceName) {
            return map.get(datasourceName);
        }

        @Override
        public SaikuDatasource getDatasource(String datasourceName, boolean refresh) {
            return map.get(datasourceName);
        }

        @Override
        public Map<String, SaikuDatasource> getDatasources(String[] roles) {
            Map<String, SaikuDatasource> visible = new HashMap<>(map);
            // The rule itself is RepositoryDatasourceManager's, and tested there.
            if (!List.of(roles).contains("ROLE_ADMIN")) {
                visible.values()
                        .removeIf(ds -> !List.of(roles).contains("ROLE_SALES")
                                || !"lookup".equals(ds.getProperties().getProperty("security.type")));
            }
            return visible;
        }
    }
}
