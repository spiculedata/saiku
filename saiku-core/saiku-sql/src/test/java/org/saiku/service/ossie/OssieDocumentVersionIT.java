/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.datasources.connection.SaikuOssieConnection;
import org.saiku.datasources.datasource.SaikuDatasource;
import org.saiku.olap.dto.resultset.AbstractBaseCell;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.dto.resultset.DataCell;
import org.saiku.olap.query2.OssieQueryModel;
import org.saiku.olap.query2.ThinQuery;

/**
 * Ossie 0.2.0 end to end through {@link SaikuOssieConnection} on H2, for both document shapes.
 *
 * <ul>
 *   <li>A {@code 0.3.0.dev0} document opens with the Ossie type system, so an AVG over integers
 *       returns the fraction (2.666667) on the raw-SQL path and on the shelf path, whose
 *       expressions come from the portable {@code sql} form.
 *   <li>A legacy document keeps Calcite's default type system: its AVG result is the one Saiku
 *       returned on ossie 0.1.0.
 * </ul>
 */
public class OssieDocumentVersionIT {

    private static final String H2_URL = "jdbc:h2:mem:saiku_ossie_version_it;DB_CLOSE_DELAY=-1;MODE=PostgreSQL";

    /** Group a: (1 + 2 + 5) / 3. Group b: 4 (its NULL is not counted). */
    private static final String AVG_GROUP_A = "SELECT AVG(\"m\".\"QTY\") AS av FROM \"m\" WHERE \"m\".\"GRP\" = 'a'";

    /** What ossie 0.1.0 returned for {@link #AVG_GROUP_A} on a legacy document (integer AVG). */
    private static final BigDecimal LEGACY_AVG_ON_0_1_0 = new BigDecimal("2");

    private static final String CURRENT_DOC = "version: 0.3.0.dev0\n"
            + "name: Fp\n"
            + "datasets:\n"
            + "- name: m\n"
            + "  source: FP\n"
            + "  primary_key: [id]\n"
            + "  fields:\n"
            + "  - {name: id, datatype: Integer, expression: {sql: ID}}\n"
            + "  - name: grp\n"
            + "    datatype: String\n"
            + "    expression:\n"
            + "      sql: GRP\n"
            + "      nonportable_dialects: [{dialect: ANSI_SQL, expression: NO_SUCH_COLUMN}]\n"
            + "  - {name: qty, datatype: Integer, expression: {sql: QTY}}\n"
            + "metrics:\n"
            + "- name: avg_qty\n"
            + "  expression:\n"
            + "    sql: AVG(m.QTY)\n"
            + "    nonportable_dialects: [{dialect: ANSI_SQL, expression: NO_SUCH_FUNCTION(QTY)}]\n";

    private static final String LEGACY_DOC = "version: 0.2.0.dev0\n"
            + "semantic_model:\n"
            + "- name: Fp\n"
            + "  datasets:\n"
            + "  - name: m\n"
            + "    source: FP\n"
            + "    primary_key: [id]\n"
            + "    fields:\n"
            + "    - name: id\n"
            + "      expression: {dialects: [{dialect: ANSI_SQL, expression: ID}]}\n"
            + "    - name: grp\n"
            + "      expression: {dialects: [{dialect: ANSI_SQL, expression: GRP}]}\n"
            + "    - name: qty\n"
            + "      expression: {dialects: [{dialect: ANSI_SQL, expression: QTY}]}\n"
            + "  metrics:\n"
            + "  - name: avg_qty\n"
            + "    expression: {dialects: [{dialect: ANSI_SQL, expression: AVG(QTY)}]}\n";

    private Connection h2;
    private Path yaml;
    private SaikuOssieConnection connection;

    @Before
    public void setUp() throws Exception {
        h2 = DriverManager.getConnection(H2_URL, "sa", "");
        try (Statement s = h2.createStatement()) {
            s.execute("DROP TABLE IF EXISTS FP");
            s.execute("CREATE TABLE FP (ID INT PRIMARY KEY, GRP VARCHAR(8), QTY INT)");
            s.execute("INSERT INTO FP VALUES (1,'a',1),(2,'a',2),(3,'a',5),(4,'b',4),(5,'b',NULL)");
        }
    }

    @After
    public void tearDown() throws Exception {
        if (connection != null && connection.getConnection() != null)
            connection.getConnection().close();
        if (h2 != null) h2.close();
        if (yaml != null) Files.deleteIfExists(yaml);
    }

    @Test
    public void currentDocumentAvgOverIntegersReturnsTheFraction() throws Exception {
        open(CURRENT_DOC);
        assertEquals(2.666667, scalar(AVG_GROUP_A).doubleValue(), 1e-9);
    }

    @Test
    public void currentDocumentShelfQueryUsesPortableSqlAndTheOssieTypeSystem() throws Exception {
        open(CURRENT_DOC);
        Map<String, Double> byGroup = shelfAverages(null);
        assertEquals(2.666667, byGroup.get("a"), 1e-9);
        assertEquals(4.0, byGroup.get("b"), 1e-9);
    }

    @Test
    public void currentDocumentNumericFilterUsesTheDeclaredDatatype() throws Exception {
        open(CURRENT_DOC);
        // qty is declared Integer, so 1.5 is emitted as a number: group a keeps 2 and 5.
        OssieQueryModel.FilterExpr f = new OssieQueryModel.FilterExpr();
        f.setDataset("m");
        f.setField("qty");
        f.setOp("GT");
        f.setValue("1.5");
        assertEquals(3.5, shelfAverages(f).get("a"), 1e-9);
    }

    @Test
    public void legacyDocumentAvgIsUnchangedFromOssie010() throws Exception {
        open(LEGACY_DOC);
        assertEquals(0, LEGACY_AVG_ON_0_1_0.compareTo(scalar(AVG_GROUP_A)));
    }

    private void open(String doc) throws Exception {
        yaml = Files.createTempFile("ossie-version-it-", ".yaml");
        Files.writeString(yaml, doc);
        connection = new SaikuOssieConnection("FP", props());
        assertTrue(connection.connect());
    }

    private Properties props() {
        Properties p = new Properties();
        p.setProperty(ISaikuConnection.OSSIE_YAML_KEY, yaml.toString());
        p.setProperty(ISaikuConnection.URL_KEY, H2_URL);
        p.setProperty(ISaikuConnection.USERNAME_KEY, "sa");
        p.setProperty(ISaikuConnection.PASSWORD_KEY, "");
        p.setProperty("schema", "Fp");
        return p;
    }

    private BigDecimal scalar(String sql) throws Exception {
        try (Statement st = connection.getConnection().createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertTrue(sql, rs.next());
            return rs.getBigDecimal(1);
        }
    }

    private Map<String, Double> shelfAverages(OssieQueryModel.FilterExpr filter) throws Exception {
        OssieQueryServiceIT.StubDatasourceManager ds = new OssieQueryServiceIT.StubDatasourceManager();
        ds.put("FP", new SaikuDatasource("FP", SaikuDatasource.Type.OSSIE, props()));
        OssieQueryServiceIT.FakeConnectionManager cm = new OssieQueryServiceIT.FakeConnectionManager();
        cm.put("FP", connection);
        OssieDiscoverService discover = new OssieDiscoverService();
        discover.setDatasourceManager(ds);
        OssieQueryService service = new OssieQueryService();
        service.setOssieDiscoverService(discover);
        service.setOlapDiscoverService(new OssieQueryServiceIT.StubOlapDiscoverService(cm));

        OssieQueryModel qm = new OssieQueryModel();
        qm.setConnection("FP");
        qm.setModel("Fp");
        qm.setFactDataset("m");
        OssieQueryModel.FieldRef grp = new OssieQueryModel.FieldRef();
        grp.setDataset("m");
        grp.setField("grp");
        qm.setRows(List.of(grp));
        OssieQueryModel.MetricRef avg = new OssieQueryModel.MetricRef();
        avg.setMetric("avg_qty");
        qm.setValues(List.of(avg));
        if (filter != null) qm.setFilters(List.of(filter));
        ThinQuery tq = new ThinQuery();
        tq.setName("version-it");
        tq.setQueryType("OSSIE");
        tq.setOssieQueryModel(qm);

        CellDataSet result = service.execute(tq);
        Map<String, Double> out = new HashMap<>();
        for (AbstractBaseCell[] row : result.getCellSetBody()) {
            out.put(
                    row[0].getFormattedValue(),
                    ((DataCell) row[1]).getRawNumber().doubleValue());
        }
        return out;
    }
}
