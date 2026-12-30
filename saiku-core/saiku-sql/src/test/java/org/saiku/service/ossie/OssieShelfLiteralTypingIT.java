/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.datasources.connection.SaikuOssieConnection;
import org.saiku.datasources.datasource.SaikuDatasource;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.dto.resultset.DataCell;
import org.saiku.olap.query2.OssieQueryModel;
import org.saiku.olap.query2.ThinQuery;

/**
 * saiku#2730 — shelf filters on a text column match only the exact strings, even when the value
 * looks like a number ({@code '007'} must not match {@code '7'}), while numeric columns still
 * compare numerically. Runs the translator's SQL through the real Calcite/Ossie connection
 * against H2.
 */
public class OssieShelfLiteralTypingIT {

    private static final String H2_URL = "jdbc:h2:mem:saiku_ossie_literal_it;DB_CLOSE_DELAY=-1;MODE=PostgreSQL";

    private Connection h2;
    private Path yaml;
    private SaikuOssieConnection connection;
    private OssieModelDto semantic;
    private final OssieShelfSqlTranslator translator = new OssieShelfSqlTranslator();

    @Before
    public void setUp() throws Exception {
        h2 = DriverManager.getConnection(H2_URL, "sa", "");
        try (Statement s = h2.createStatement()) {
            s.execute("DROP TABLE IF EXISTS PRODUCTS");
            s.execute("CREATE TABLE PRODUCTS (ID INT PRIMARY KEY, CODE VARCHAR(16), QTY INT)");
            s.execute("INSERT INTO PRODUCTS VALUES" + " (1,'007',7),(2,'7',7),(3,'7.0',3),(4,'-1.50',-1),(5,'ABC',10)");
        }
        yaml = Files.createTempFile("ossie-literal-typing-", ".yaml");
        Files.writeString(
                yaml,
                "version: 0.2.0.dev0\n"
                        + "semantic_model:\n"
                        + "- name: SALES\n"
                        + "  datasets:\n"
                        + "  - name: PRODUCTS\n"
                        + "    source: PRODUCTS\n"
                        + "    fields:\n"
                        + "    - name: id\n      expression:\n        dialects:\n"
                        + "        - dialect: ANSI_SQL\n          expression: ID\n"
                        + "    - name: code\n      expression:\n        dialects:\n"
                        + "        - dialect: ANSI_SQL\n          expression: CODE\n"
                        + "    - name: qty\n      expression:\n        dialects:\n"
                        + "        - dialect: ANSI_SQL\n          expression: QTY\n"
                        + "  metrics:\n"
                        + "  - name: row_count\n"
                        + "    expression:\n"
                        + "      dialects:\n"
                        + "      - dialect: ANSI_SQL\n"
                        + "        expression: COUNT(*)\n");

        Properties props = new Properties();
        props.setProperty(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString());
        props.setProperty(ISaikuConnection.URL_KEY, H2_URL);
        props.setProperty(ISaikuConnection.USERNAME_KEY, "sa");
        props.setProperty(ISaikuConnection.PASSWORD_KEY, "");
        props.setProperty("schema", "SALES");
        connection = new SaikuOssieConnection("SALES", props);
        assertTrue(connection.connect());

        semantic = new OssieModelDto();
        semantic.setName("SALES");
        OssieModelDto.Dataset products = new OssieModelDto.Dataset();
        products.setName("PRODUCTS");
        products.getFields().add(field("code", "CODE", "String"));
        products.getFields().add(field("qty", "QTY", "Integer"));
        products.getFields().add(field("untyped_qty", "QTY", null));
        products.getFields().add(field("untyped_code", "CODE", null));
        semantic.getDatasets().add(products);
        OssieModelDto.Metric rowCount = new OssieModelDto.Metric();
        rowCount.setName("row_count");
        rowCount.setExpression("COUNT(*)");
        semantic.getMetrics().add(rowCount);
    }

    @After
    public void tearDown() throws Exception {
        if (connection != null && connection.getConnection() != null)
            connection.getConnection().close();
        if (h2 != null) h2.close();
        if (yaml != null) Files.deleteIfExists(yaml);
    }

    @Test
    public void textFieldEqualityMatchesOnlyTheExactString() throws Exception {
        assertEquals(1, count(filter("code", "EQ", "007")));
        assertEquals(1, count(filter("code", "EQ", "7")));
        assertEquals(1, count(filter("code", "EQ", "-1.50")));
        assertEquals(4, count(filter("code", "NEQ", "007")));
    }

    @Test
    public void textFieldInAndBetweenCompareAsStrings() throws Exception {
        assertEquals(2, count(filter("code", "IN", "007", "-1.50")));
        // String order: '-1.50' < '007' < '7' < '7.0' < 'ABC'.
        assertEquals(2, count(filter("code", "BETWEEN", "007", "7")));
        assertEquals(2, count(filter("code", "GT", "7")));
        assertEquals(1, count(filter("code", "LT", "007")));
        assertEquals(3, count(filter("code", "GTE", "7")));
        assertEquals(2, count(filter("code", "LTE", "007")));
    }

    @Test
    public void numericFieldStillComparesNumerically() throws Exception {
        assertEquals(2, count(filter("qty", "EQ", "7")));
        assertEquals(2, count(filter("qty", "EQ", "007")));
        assertEquals(4, count(filter("qty", "GT", "-0.50")));
        assertEquals(3, count(filter("qty", "BETWEEN", "3", "7")));
        assertEquals(3, count(filter("qty", "IN", "7", "10")));
    }

    @Test
    public void undeclaredNumericColumnComparesNumericallyFromItsActualType() throws Exception {
        // No datatype in the model: the column's type comes from the connection's metadata.
        assertEquals(2, count(filter("untyped_qty", "EQ", "7")));
        assertEquals(3, count(filter("untyped_qty", "IN", "7", "10")));
        assertEquals(3, count(filter("untyped_qty", "BETWEEN", "3", "7")));
        assertEquals(4, count(filter("untyped_qty", "GT", "-0.50")));
        assertEquals(1, count(filter("untyped_qty", "LT", "0")));
    }

    @Test
    public void undeclaredTextColumnMatchesOnlyTheExactString() throws Exception {
        assertEquals(1, count(filter("untyped_code", "EQ", "007")));
        assertEquals(2, count(filter("untyped_code", "IN", "007", "-1.50")));
    }

    @Test
    public void serviceTypesLiteralsFromTheColumnsOfALegacyModel() throws Exception {
        // The legacy document declares no datatypes, so OssieQueryService must type the literals
        // from the live connection's column types.
        assertEquals(4, serviceCount(filter("qty", "GT", "-0.50")));
        assertEquals(1, serviceCount(filter("code", "EQ", "007")));
    }

    private int serviceCount(OssieQueryModel.FilterExpr filter) throws Exception {
        Properties props = connection.getProperties();
        OssieQueryServiceIT.StubDatasourceManager ds = new OssieQueryServiceIT.StubDatasourceManager();
        ds.put("SALES", new SaikuDatasource("SALES", SaikuDatasource.Type.OSSIE, props));
        OssieQueryServiceIT.FakeConnectionManager cm = new OssieQueryServiceIT.FakeConnectionManager();
        cm.put("SALES", connection);
        OssieDiscoverService discover = new OssieDiscoverService();
        discover.setDatasourceManager(ds);
        OssieQueryService service = new OssieQueryService();
        service.setOssieDiscoverService(discover);
        service.setOlapDiscoverService(new OssieQueryServiceIT.StubOlapDiscoverService(cm));
        OssieQueryModel m = new OssieQueryModel();
        m.setConnection("SALES");
        m.setModel("SALES");
        m.setFactDataset("PRODUCTS");
        m.setValues(List.of(metric("row_count")));
        m.setFilters(List.of(filter));
        ThinQuery tq = new ThinQuery();
        tq.setName("literal-typing");
        tq.setQueryType("OSSIE");
        tq.setOssieQueryModel(m);
        CellDataSet result = service.execute(tq);
        return (int) ((DataCell) result.getCellSetBody()[0][0]).getRawNumber().doubleValue();
    }

    private int count(OssieQueryModel.FilterExpr filter) throws Exception {
        OssieQueryModel m = new OssieQueryModel();
        m.setConnection("SALES");
        m.setModel("SALES");
        m.setFactDataset("PRODUCTS");
        m.setValues(List.of(metric("row_count")));
        m.setFilters(List.of(filter));
        String sql =
                translator.translate(m, semantic, Set.of(), H2_URL, CalciteColumnTypes.of(connection.getConnection()));
        try (Statement st = connection.getConnection().createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertTrue(sql, rs.next());
            return rs.getInt(1);
        }
    }

    private static OssieModelDto.Field field(String name, String expression, String datatype) {
        OssieModelDto.Field f = new OssieModelDto.Field();
        f.setName(name);
        f.setExpression(expression);
        f.setDatatype(datatype);
        return f;
    }

    private static OssieQueryModel.FilterExpr filter(String field, String op, String... values) {
        OssieQueryModel.FilterExpr f = new OssieQueryModel.FilterExpr();
        f.setDataset("PRODUCTS");
        f.setField(field);
        f.setOp(op);
        if (values.length == 1 && !"IN".equals(op)) {
            f.setValue(values[0]);
        } else {
            f.setValues(List.of(values));
        }
        return f;
    }

    private static OssieQueryModel.MetricRef metric(String name) {
        OssieQueryModel.MetricRef m = new OssieQueryModel.MetricRef();
        m.setMetric(name);
        return m;
    }
}
