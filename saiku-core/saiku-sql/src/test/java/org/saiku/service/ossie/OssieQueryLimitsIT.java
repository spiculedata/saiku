/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.datasources.connection.SaikuOssieConnection;
import org.saiku.datasources.datasource.SaikuDatasource;
import org.saiku.olap.query2.OssieQueryModel;
import org.saiku.olap.query2.ThinQuery;
import org.saiku.olap.util.QueryGuardrails;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** The row limit of an Ossie query, row predicates with an OR, and the password of the connection. */
public class OssieQueryLimitsIT {

    private static final String H2_URL = "jdbc:h2:mem:saiku_ossie_limits;DB_CLOSE_DELAY=-1;MODE=PostgreSQL";

    private Connection h2;
    private Path yaml;
    private Set<Path> modelFilesBefore;
    private SaikuOssieConnection connection;
    private OssieQueryService service;

    @Before
    public void setUp() throws Exception {
        h2 = DriverManager.getConnection(H2_URL, "sa", "");
        try (Statement s = h2.createStatement()) {
            s.execute("DROP TABLE IF EXISTS SHOP");
            s.execute("CREATE TABLE SHOP (ID INT PRIMARY KEY, REGION VARCHAR(32), KIND VARCHAR(32))");
            s.execute("INSERT INTO SHOP VALUES (1,'APAC','open'),(2,'JAPAN','closed'),(3,'EMEA','open'),"
                    + "(4,'APAC','closed')");
        }
        yaml = Files.createTempFile("ossie-limits-", ".yaml");
        Files.writeString(
                yaml,
                """
                version: 0.2.0.dev0
                semantic_model:
                - name: SHOPS
                  datasets:
                  - name: shop
                    source: SHOP
                    primary_key: [ID]
                    fields:
                    - name: id
                      expression: {dialects: [{dialect: ANSI_SQL, expression: ID}]}
                    - name: region
                      expression: {dialects: [{dialect: ANSI_SQL, expression: REGION}]}
                    - name: kind
                      expression: {dialects: [{dialect: ANSI_SQL, expression: KIND}]}
                    custom_extensions:
                    - vendor_name: SAIKU
                      data: '{"roles":{"row_predicates":[{"role":"ROLE_ASIA","expression":"REGION = ''APAC'' OR REGION = ''JAPAN''"}]}}'
                """);
        Properties props = new Properties();
        props.setProperty(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString());
        props.setProperty(ISaikuConnection.URL_KEY, H2_URL);
        props.setProperty(ISaikuConnection.USERNAME_KEY, "sa");
        props.setProperty(ISaikuConnection.PASSWORD_KEY, "");
        props.setProperty("schema", "SHOPS");
        OssieFuzzIT.StubDatasourceManager datasources = new OssieFuzzIT.StubDatasourceManager();
        datasources.put("SHOPS", new SaikuDatasource("SHOPS", SaikuDatasource.Type.OSSIE, props));
        modelFilesBefore = modelFiles();
        connection = new SaikuOssieConnection("SHOPS", props);
        connection.connect();
        OssieFuzzIT.FakeConnectionManager connections = new OssieFuzzIT.FakeConnectionManager();
        connections.put("SHOPS", connection);
        OssieDiscoverService discover = new OssieDiscoverService();
        discover.setDatasourceManager(datasources);
        service = new OssieQueryService();
        service.setOssieDiscoverService(discover);
        service.setOlapDiscoverService(new OssieFuzzIT.StubOlapDiscoverService(connections));
    }

    @After
    public void tearDown() throws Exception {
        System.clearProperty(QueryGuardrails.KEY_MAX_ROWS);
        SecurityContextHolder.clearContext();
        connection.getConnection().close();
        h2.close();
        Files.deleteIfExists(yaml);
    }

    @Test
    public void theServerRowLimitHoldsForEveryRequestedLimit() throws Exception {
        assertEquals(4, rows(null, null));
        System.setProperty(QueryGuardrails.KEY_MAX_ROWS, "2");
        assertEquals("no limit asked for", 2, rows(null, null));
        assertEquals("a higher limit", 2, rows(1000, null));
        assertEquals("a lower limit", 1, rows(1, null));
    }

    @Test
    public void aFilterDoesNotWidenARowPredicateWithAnOr() throws Exception {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        "asia", "n/a", List.of(new SimpleGrantedAuthority("ROLE_ASIA"))));
        assertEquals("the caller's shops", 3, rows(null, null));
        assertEquals("of these, the open ones", 1, rows(null, "open"));
    }

    @Test
    public void connectingLeavesNoFileWithThePassword() throws Exception {
        Set<Path> files = modelFiles();
        files.removeAll(modelFilesBefore);
        assertTrue("connected", connection.initialized());
        assertFalse("new files: " + files, files.stream().anyMatch(OssieQueryLimitsIT::isOfThisTest));
    }

    private static boolean isOfThisTest(Path file) {
        try {
            return Files.readString(file).contains("saiku_ossie_limits");
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static Set<Path> modelFiles() throws Exception {
        try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return files.filter(f -> f.getFileName().toString().endsWith(".json"))
                    .collect(Collectors.toSet());
        }
    }

    private int rows(Integer limit, String kind) throws Exception {
        OssieQueryModel m = new OssieQueryModel();
        m.setConnection("SHOPS");
        m.setModel("SHOPS");
        m.setFactDataset("shop");
        m.setRows(List.of(field("id")));
        m.setLimit(limit);
        if (kind != null) {
            OssieQueryModel.FilterExpr filter = new OssieQueryModel.FilterExpr();
            filter.setDataset("shop");
            filter.setField("kind");
            filter.setOp("EQ");
            filter.setValue(kind);
            m.setFilters(List.of(filter));
        }
        ThinQuery query = new ThinQuery();
        query.setName("limits");
        query.setQueryType("OSSIE");
        query.setOssieQueryModel(m);
        return service.execute(query).getCellSetBody().length;
    }

    private static OssieQueryModel.FieldRef field(String name) {
        OssieQueryModel.FieldRef ref = new OssieQueryModel.FieldRef();
        ref.setDataset("shop");
        ref.setField(name);
        return ref;
    }
}
