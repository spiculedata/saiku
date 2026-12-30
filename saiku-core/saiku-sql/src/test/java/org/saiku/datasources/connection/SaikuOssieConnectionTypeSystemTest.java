/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.datasources.connection;

import static org.junit.Assert.assertTrue;

import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.After;
import org.junit.Test;

/**
 * A Calcite connection over {@code OssieSchemaFactory} must be opened with the Ossie type system
 * for a {@code 0.3.0.dev0} document (ossie 0.2.0 refuses the query otherwise, and its integer
 * AVG would be truncated); a legacy document must keep Calcite's default type system so its
 * results stay as they were.
 */
public class SaikuOssieConnectionTypeSystemTest {

    static final String TYPE_SYSTEM = ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE";

    private Path yaml;

    @After
    public void tearDown() throws Exception {
        if (yaml != null) Files.deleteIfExists(yaml);
    }

    @Test
    public void currentDocumentGetsTheOssieTypeSystem() throws Exception {
        yaml = Files.createTempFile("ossie-current-", ".yaml");
        Files.writeString(yaml, OssieDocumentFixtures.CURRENT);
        String url = SaikuOssieConnection.buildCalciteConnectString(yaml, "Cur", "jdbc:h2:mem:x", "sa", "");
        assertTrue(url, url.startsWith("jdbc:calcite:model="));
        assertTrue(url, url.endsWith(";caseSensitive=false" + TYPE_SYSTEM));
    }

    @Test
    public void legacyDocumentGetsExactlyWhatOssieAsksForIfAnything() throws Exception {
        // Ossie owns the rule: today a legacy document needs no extra properties, so its results
        // stay as on 0.1.0. Saiku must append exactly what connectionProperties(version) returns,
        // never a hard-coded version split.
        for (String version : new String[] {"0.1.0", "0.1.1", "0.2.0.dev0"}) {
            yaml = Files.createTempFile("ossie-legacy-", ".yaml");
            Files.writeString(yaml, OssieDocumentFixtures.legacy(version));
            String url = SaikuOssieConnection.buildCalciteConnectString(yaml, "Leg", "jdbc:h2:mem:x", "sa", "");
            assertTrue(version + ": " + url, url.endsWith(";caseSensitive=false" + expectedSuffix(version)));
            Files.deleteIfExists(yaml);
        }
    }

    public static String expectedSuffix(String version) {
        java.util.Properties props = OssieSchemaFactory.connectionProperties(version);
        StringBuilder out = new StringBuilder();
        for (String key : new java.util.TreeSet<>(props.stringPropertyNames())) {
            out.append(';').append(key).append('=').append(props.getProperty(key));
        }
        return out.toString();
    }
}
