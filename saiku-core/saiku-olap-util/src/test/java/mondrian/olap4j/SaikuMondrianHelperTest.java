/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package mondrian.olap4j;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import mondrian.olap.OlapElement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.olap4j.OlapConnection;
import org.olap4j.metadata.Cube;
import org.olap4j.metadata.Dimension;

/**
 * Focused tests for {@link SaikuMondrianHelper#getMeasureGroupsForDimension}
 * (saiku#2290). The helper builds the measure-group applicability set the SPA
 * uses to mute dimensions that cannot join the selected measures, so a wrong
 * set mutes a usable dimension or presents one that cannot join.
 *
 * <p>The fixture loads a small Mondrian 4 cube (two measure groups, three
 * dimensions) over an in-process HSQLDB — no FoodMart, no network. The cube is
 * deliberately asymmetric:
 *
 * <ul>
 *   <li>{@code Region} has a real (non-NoLink) join to BOTH measure groups, so
 *       its link set also pins the declaration-order guarantee;</li>
 *   <li>{@code Product} joins only {@code ShipMG} — its {@code StoreMG}
 *       relationship is a {@code <NoLink/>}, which must be omitted;</li>
 *   <li>{@code Extra} is {@code <NoLink/>}d from every measure group and must
 *       yield an empty set, not {@code null}.</li>
 * </ul>
 */
class SaikuMondrianHelperTest {

    private static Connection hsqldb;
    private static OlapConnection olap;
    private static Map<String, Dimension> dimensions;

    @BeforeAll
    static void startFixture() throws Exception {
        // Mondrian validates the JDBC credentials when the connection is
        // created, so bring the in-memory database up first and keep a plain
        // JDBC connection open — an HSQLDB mem database dies with its last
        // connection.
        Class.forName("org.hsqldb.jdbcDriver");
        hsqldb = DriverManager.getConnection("jdbc:hsqldb:mem:saikumgtest", "sa", "");
        Statement st = hsqldb.createStatement();
        // Idempotent setup: a previous failed attempt in the same JVM must not
        // leave tables behind that break the next fixture start.
        st.execute("DROP TABLE sales_fact IF EXISTS");
        st.execute("DROP TABLE ship_fact IF EXISTS");
        st.execute("DROP TABLE region IF EXISTS");
        st.execute("DROP TABLE product IF EXISTS");
        st.execute("DROP TABLE extra IF EXISTS");
        st.execute("CREATE TABLE region (region_id INTEGER, region_name VARCHAR(30))");
        st.execute("CREATE TABLE product (product_id INTEGER, product_name VARCHAR(30))");
        st.execute("CREATE TABLE extra (extra_id INTEGER)");
        st.execute("CREATE TABLE sales_fact (region_id INTEGER, product_id INTEGER, store_sales DOUBLE)");
        st.execute("CREATE TABLE ship_fact (region_id INTEGER, product_id INTEGER, ship_cost DOUBLE)");
        st.execute("INSERT INTO region VALUES (1, 'North'), (2, 'South')");
        st.execute("INSERT INTO product VALUES (1, 'Boat'), (2, 'Car')");
        st.execute("INSERT INTO extra VALUES (1)");
        st.execute("INSERT INTO sales_fact VALUES (1, 1, 10.0), (2, 2, 20.0)");
        st.execute("INSERT INTO ship_fact VALUES (1, 1, 5.0)");
        st.close();

        File catalog = File.createTempFile("saiku-mg-test-schema", ".xml");
        catalog.deleteOnExit();
        PrintWriter writer = new PrintWriter(catalog, "UTF-8");
        writer.print(schemaXml());
        writer.close();

        Class.forName("mondrian.olap4j.MondrianOlap4jDriver");
        String url = "jdbc:mondrian:Jdbc='jdbc:hsqldb:mem:saikumgtest'"
                + ";JdbcUser=sa;JdbcPassword=;"
                + "JdbcDrivers=org.hsqldb.jdbcDriver"
                + ";Catalog=" + catalog.toURI().toString();
        olap = DriverManager.getConnection(url).unwrap(OlapConnection.class);

        Cube cube = olap.getOlapCatalogs().get(0).getSchemas().get(0).getCubes().get("Sales");
        assertNotNull(cube, "the fixture cube must load");
        dimensions = new HashMap<String, Dimension>();
        for (Dimension dimension : cube.getDimensions()) {
            dimensions.put(dimension.getName(), dimension);
        }
    }

    @AfterAll
    static void stopFixture() throws Exception {
        if (olap != null) {
            olap.close();
        }
        // Closed last: dropping the last mem-DB connection drops the database.
        if (hsqldb != null) {
            hsqldb.close();
        }
    }

    /** C1 — every measure group with a real (non-NoLink) join, in declaration order. */
    @Test
    void linkedMeasureGroupsAreReturnedInDeclarationOrder() {
        Set<String> groups = SaikuMondrianHelper.getMeasureGroupsForDimension(dimensions.get("Region"));
        assertNotNull(groups);
        assertEquals(Arrays.asList("StoreMG", "ShipMG"), new ArrayList<String>(groups));
    }

    /** C2 — a NoLink relationship is not applicability: only the real join is reported. */
    @Test
    void noLinkMeasureGroupsAreOmitted() {
        Set<String> groups = SaikuMondrianHelper.getMeasureGroupsForDimension(dimensions.get("Product"));
        assertNotNull(groups);
        assertEquals(Arrays.asList("ShipMG"), new ArrayList<String>(groups));
    }

    /** C2 — a dimension NoLinked from every group is an empty set, not null. */
    @Test
    void fullyNoLinkedDimensionYieldsEmptySet() {
        Set<String> groups = SaikuMondrianHelper.getMeasureGroupsForDimension(dimensions.get("Extra"));
        assertNotNull(groups);
        assertTrue(groups.isEmpty());
    }

    /** C3 — a non-Mondrian dimension yields null: callers assume applicability. */
    @Test
    void nonMondrianDimensionYieldsNull() {
        Dimension foreignDimension =
                (Dimension) Proxy.newProxyInstance(
                        Dimension.class.getClassLoader(),
                        new Class<?>[] {Dimension.class},
                        (proxy, method, args) -> {
                            throw new UnsupportedOperationException("foreign provider");
                        });
        assertNull(SaikuMondrianHelper.getMeasureGroupsForDimension(foreignDimension));
    }

    /** C4 — a metadata introspection failure yields null, never an exception. */
    @Test
    void introspectionFailureYieldsNull() {
        MondrianOlap4jSchema schema = new MondrianOlap4jSchema(null, "failure-fixture", null);
        MondrianOlap4jDimension throwingDimension = new MondrianOlap4jDimension(schema, null) {
            @Override
            protected OlapElement getOlapElement() {
                throw new RuntimeException("synthetic introspection failure");
            }
        };
        assertNull(SaikuMondrianHelper.getMeasureGroupsForDimension(throwingDimension));
    }

    /** C4 — a wrapper with no Mondrian element inside yields null (not a cube dimension). */
    @Test
    void nullWrappedElementYieldsNull() {
        MondrianOlap4jSchema schema = new MondrianOlap4jSchema(null, "null-fixture", null);
        MondrianOlap4jDimension emptyDimension = new MondrianOlap4jDimension(schema, null);
        assertNull(SaikuMondrianHelper.getMeasureGroupsForDimension(emptyDimension));
    }

    /**
     * The fixture schema. {@code Region} links to both measure groups, {@code
     * Product} only to {@code ShipMG} ({@code NoLink} from {@code StoreMG})
     * and {@code Extra} to neither. The test sourceset compiles at Java 8, so
     * the XML is assembled as a literal list rather than a text block.
     */
    private static String schemaXml() {
        return String.join(
                "\n",
                "<?xml version='1.0'?>",
                "<Schema name='MeasureGroupTest' metamodelVersion='4.0'>",
                "  <PhysicalSchema>",
                "    <Table name='sales_fact'>",
                "      <Key><Column name='region_id'/><Column name='product_id'/></Key>",
                "    </Table>",
                "    <Table name='ship_fact'>",
                "      <Key><Column name='region_id'/><Column name='product_id'/></Key>",
                "    </Table>",
                "    <Table name='region'/>",
                "    <Table name='product'/>",
                "    <Table name='extra'/>",
                "  </PhysicalSchema>",
                "  <Dimension name='Region' table='region' key='Region Id'>",
                "    <Attributes>",
                "      <Attribute name='Region Id' keyColumn='region_id' hasHierarchy='false'/>",
                "    </Attributes>",
                "    <Hierarchies>",
                "      <Hierarchy name='Region' allMemberName='All Regions'>",
                "        <Level attribute='Region Id'/>",
                "      </Hierarchy>",
                "    </Hierarchies>",
                "  </Dimension>",
                "  <Dimension name='Product' table='product' key='Product Id'>",
                "    <Attributes>",
                "      <Attribute name='Product Id' keyColumn='product_id' hasHierarchy='false'/>",
                "    </Attributes>",
                "    <Hierarchies>",
                "      <Hierarchy name='Product' allMemberName='All Products'>",
                "        <Level attribute='Product Id'/>",
                "      </Hierarchy>",
                "    </Hierarchies>",
                "  </Dimension>",
                "  <Dimension name='Extra' table='extra' key='Extra Id'>",
                "    <Attributes>",
                "      <Attribute name='Extra Id' keyColumn='extra_id' hasHierarchy='false'/>",
                "    </Attributes>",
                "    <Hierarchies>",
                "      <Hierarchy name='Extra' allMemberName='All Extras'>",
                "        <Level attribute='Extra Id'/>",
                "      </Hierarchy>",
                "    </Hierarchies>",
                "  </Dimension>",
                "  <Cube name='Sales' defaultMeasure='Store Sales'>",
                "    <Dimensions>",
                "      <Dimension source='Region'/>",
                "      <Dimension source='Product'/>",
                "      <Dimension source='Extra'/>",
                "    </Dimensions>",
                "    <MeasureGroups>",
                "      <MeasureGroup name='StoreMG' table='sales_fact'>",
                "        <Measures>",
                "          <Measure name='Store Sales' column='store_sales' aggregator='sum'/>",
                "        </Measures>",
                "        <DimensionLinks>",
                "          <ForeignKeyLink dimension='Region' foreignKeyColumn='region_id'/>",
                "          <NoLink dimension='Product'/>",
                "          <NoLink dimension='Extra'/>",
                "        </DimensionLinks>",
                "      </MeasureGroup>",
                "      <MeasureGroup name='ShipMG' table='ship_fact'>",
                "        <Measures>",
                "          <Measure name='Ship Cost' column='ship_cost' aggregator='sum'/>",
                "        </Measures>",
                "        <DimensionLinks>",
                "          <ForeignKeyLink dimension='Region' foreignKeyColumn='region_id'/>",
                "          <ForeignKeyLink dimension='Product' foreignKeyColumn='product_id'/>",
                "          <NoLink dimension='Extra'/>",
                "        </DimensionLinks>",
                "      </MeasureGroup>",
                "    </MeasureGroups>",
                "  </Cube>",
                "</Schema>");
    }
}
