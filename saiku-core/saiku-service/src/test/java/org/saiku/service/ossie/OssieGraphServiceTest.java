/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.saiku.datasources.connection.IConnectionManager;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.service.olap.OlapDiscoverService;
import org.saiku.service.util.exception.SaikuAccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** The roles of the model apply to the entity search, the profile and the signals too. */
public class OssieGraphServiceTest {

    private static final String URL = "jdbc:h2:mem:ossie_graph;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=FALSE";

    private Connection h2;
    private OssieModelDto model;
    private OssieGraphService service;

    @Before
    public void setUp() throws Exception {
        h2 = DriverManager.getConnection(URL, "sa", "");
        try (Statement s = h2.createStatement()) {
            s.execute("DROP ALL OBJECTS");
            s.execute("CREATE TABLE \"entity\" (\"id\" VARCHAR, \"name\" VARCHAR, \"jurisdiction\" VARCHAR,"
                    + " \"status\" VARCHAR)");
            s.execute("INSERT INTO \"entity\" VALUES ('1','Acme One','GB','live'),('2','Acme Two','IM','live'),"
                    + "('3','Acme Three','FR','live')");
            s.execute("CREATE TABLE \"risk\" (\"entity_id\" VARCHAR, \"risk_score\" DOUBLE)");
            s.execute("INSERT INTO \"risk\" VALUES ('1', 10), ('3', 30)");
        }
        model = new OssieModelDto();
        model.setName("KYC");
        model.getDatasets().add(dataset("entity", "entity", "id", "id", "name", "jurisdiction", "status"));
        model.getDatasets().add(dataset("risk", "risk", "entity_id", "entity_id", "risk_score"));
        model.getDatasets().add(dataset("flag", "flag", "id", "id", "os_name", "risk_topics", "match_type", "status"));

        Properties props = new Properties();
        props.setProperty(ISaikuConnection.URL_KEY, URL);
        props.setProperty(ISaikuConnection.USERNAME_KEY, "sa");
        props.setProperty(ISaikuConnection.PASSWORD_KEY, "");
        ISaikuConnection connection = stub(ISaikuConnection.class, "getProperties", props);
        IConnectionManager connections = stub(IConnectionManager.class, "getConnection", connection);
        service = new OssieGraphService();
        service.setOssieDiscoverService(new OssieDiscoverService() {
            @Override
            public OssieModelDto getModel(String connectionName) {
                return model;
            }
        });
        service.setOlapDiscoverService(new OlapDiscoverService() {
            @Override
            public IConnectionManager getConnectionManager() {
                return connections;
            }
        });
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(
                        "uk", "n/a", List.of(new SimpleGrantedAuthority("ROLE_UK"))));
    }

    @After
    public void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        h2.close();
    }

    @Test
    public void withoutRulesEverythingIsFound() throws Exception {
        assertEquals(List.of("1", "2", "3"), found());
        assertEquals("Acme Three", service.entityProfile("KYC", "3").get("name"));
        assertEquals(30.0, service.entityProfile("KYC", "3").get("risk_score"));
    }

    @Test
    public void aTableNameWithAQuoteIsOneName() throws Exception {
        try (Statement s = h2.createStatement()) {
            s.execute("ALTER TABLE \"entity\" RENAME TO \"ent\"\"ity\"");
        }
        model.getDatasets().get(0).setSource("ent\"ity");
        assertEquals(List.of("1", "2", "3"), found());
        assertEquals("Acme One", service.entityProfile("KYC", "1").get("name"));
    }

    @Test
    public void aRowPredicateLimitsTheSearchAndTheProfile() throws Exception {
        limitRows("entity", "\"jurisdiction\" = 'GB' OR \"jurisdiction\" = 'IM'");
        assertEquals(List.of("1", "2"), found());
        assertEquals("Acme One", service.entityProfile("KYC", "1").get("name"));
        assertTrue(service.entityProfile("KYC", "3").isEmpty());
    }

    @Test
    public void aRowPredicateOnAJoinedDatasetHidesItsValue() throws Exception {
        limitRows("risk", "\"risk_score\" < 20");
        assertEquals(10.0, service.entityProfile("KYC", "1").get("risk_score"));
        assertEquals(null, service.entityProfile("KYC", "3").get("risk_score"));
    }

    @Test
    public void limitsThatCannotBeAppliedRefuseTheRequest() {
        limitRows("risk", "\"risk_score\" < 20");
        assertThrows(SaikuAccessDeniedException.class, this::found);
        assertThrows(SaikuAccessDeniedException.class, () -> service.signals("KYC", 5, 5));
    }

    @Test
    public void aHiddenOrPiiFieldIsRefused() {
        OssieModelDto.Field status = model.getDatasets().get(0).getFields().get(3);
        status.setDenyRoles(List.of("ROLE_UK"));
        assertThrows(SaikuAccessDeniedException.class, this::found);
        assertThrows(SaikuAccessDeniedException.class, () -> service.entityProfile("KYC", "1"));
        status.setDenyRoles(List.of());
        model.getDatasets().get(0).getFields().get(1).setPii(true);
        assertThrows(SaikuAccessDeniedException.class, this::found);
        assertThrows(SaikuAccessDeniedException.class, () -> service.signals("KYC", 5, 5));
    }

    @Test
    public void theOwnershipGraphHasTheSameRules() {
        model.getDatasets().add(dataset("person", "person", "id", "id", "name"));
        model.getDatasets().add(dataset("owns", "owns", "id", "subject", "party", "percentage"));
        model.getRelationships().add(relationship("entity", "subject"));
        model.getRelationships().add(relationship("person", "party"));
        limitRows("person", "\"id\" <> '9'");
        assertThrows(SaikuAccessDeniedException.class, () -> service.ownershipGraph("KYC", "1", 2));
        model.getDatasets().get(3).getRowPredicates().clear();
        model.getDatasets().get(3).getFields().get(1).setDenyRoles(List.of("ROLE_UK"));
        assertThrows(SaikuAccessDeniedException.class, () -> service.ownershipGraph("KYC", "1", 2));
    }

    private List<Object> found() throws Exception {
        return service.searchEntities("KYC", "acme", 10).stream()
                .map(row -> row.get("id"))
                .sorted()
                .toList();
    }

    private void limitRows(String dataset, String predicate) {
        for (OssieModelDto.Dataset ds : model.getDatasets()) {
            if (ds.getName().equals(dataset)) {
                ds.getRowPredicates().add(new OssieModelDto.RowPredicate("ROLE_UK", predicate));
            }
        }
    }

    private static OssieModelDto.Dataset dataset(String name, String source, String key, String... fields) {
        OssieModelDto.Dataset ds = new OssieModelDto.Dataset();
        ds.setName(name);
        ds.setSource(source);
        ds.setPrimaryKey(List.of(key));
        Stream.of(fields).forEach(field -> {
            OssieModelDto.Field f = new OssieModelDto.Field();
            f.setName(field);
            f.setExpression(field);
            ds.getFields().add(f);
        });
        return ds;
    }

    private static OssieModelDto.Relationship relationship(String to, String column) {
        OssieModelDto.Relationship r = new OssieModelDto.Relationship();
        r.setFrom("owns");
        r.setTo(to);
        r.setFromColumns(List.of(column));
        r.setToColumns(List.of("id"));
        return r;
    }

    private static <T> T stub(Class<T> type, String method, Object result) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[] {type},
                (proxy, called, args) -> called.getName().equals(method) ? result : null));
    }
}
