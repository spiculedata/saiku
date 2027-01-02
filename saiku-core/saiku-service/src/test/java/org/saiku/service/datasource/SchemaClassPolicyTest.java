/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.datasource;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Test;

/** saiku#2800: a schema cannot make the server load a class or run a script. */
public class SchemaClassPolicyTest {

    private static final String UDF =
            "<Schema name='S'><UserDefinedFunction name='x' className='java.lang.String'/></Schema>";
    private static final String SCRIPT =
            "<Schema name='S'><UserDefinedFunction name='x'><Script>1</Script></UserDefinedFunction></Schema>";

    @After
    public void reset() {
        System.clearProperty("saiku.schema.allowedClasses");
        System.clearProperty("saiku.schema.allowScripts");
        SaikuVirtualFileHandler.setRepositoryReader(null);
    }

    private static void load(String xml) throws IOException {
        SaikuVirtualFileHandler.setRepositoryReader(path -> xml);
        try (var in = new SaikuVirtualFileHandler().readVirtualFile("mondrian:///datasources/s.xml")) {
            assertEquals(xml, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    public void mondrianDoesNotGetASchemaThatNamesAClass() {
        for (String xml : List.of(
                UDF,
                "<Schema name='S'><Role name='r' className='a.B'/></Schema>",
                "<Schema name='S'><Measure name='m' formatter='a.B'/></Schema>",
                "<Schema name='S'><CellFormatter className='a.B'/></Schema>",
                "<Schema name='S'><Hierarchy memberReaderClass='a.B'/></Schema>",
                "<Schema name='S'><Hierarchy memberReaderClass='&#97;.B'/></Schema>",
                "\uFEFF" + UDF,
                "  " + UDF,
                SCRIPT)) {
            assertThrows(xml, IOException.class, () -> load(xml));
        }
    }

    @Test
    public void anUploadIsRefusedBeforeItIsSaved() {
        DatasourceService service = new DatasourceService();
        assertThrows(IllegalArgumentException.class, () -> service.addSchema(UDF, "/datasources/s.xml", "s"));
    }

    @Test
    public void schemaInAConnectStringIsCheckedToo() {
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUrlPolicy.validate(
                        "jdbc:mondrian:Jdbc=jdbc:h2:mem:x;JdbcDrivers=org.h2.Driver;CatalogContent=\"" + UDF + "\""));
    }

    @Test
    public void anOperatorCanAllowAClassAndScripts() throws Exception {
        System.setProperty("saiku.schema.allowedClasses", "com.acme.Other, java.lang.String");
        System.setProperty("saiku.schema.allowScripts", "true");
        load(UDF);
        load(SCRIPT);
        assertThrows(IOException.class, () -> load(UDF.replace("java.lang.String", "java.lang.StringBuilder")));
    }

    @Test
    public void aDoctypeIsRefused() {
        assertThrows(IOException.class, () -> load("<!DOCTYPE Schema [<!ENTITY a 'b'>]><Schema name='S'/>"));
    }

    @Test
    public void textOfATranslationIsServedAsItIs() throws Exception {
        load("Sales.caption=Ventes\nclassName=x\n");
    }

    @Test
    public void theSeedSchemasLoad() throws Exception {
        Path seed = Path.of("../../saiku-launcher/src/main/resources/seed");
        List<Path> schemas;
        try (Stream<Path> files = Files.walk(seed)) {
            schemas = files.filter(f -> f.toString().endsWith(".xml")).toList();
        }
        assertTrue("seed schemas found", schemas.size() >= 2);
        for (Path schema : schemas) {
            load(Files.readString(schema));
        }
    }
}
