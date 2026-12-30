/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.sql.server;

import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import org.saiku.datasources.connection.OssieDocumentFixtures;

/** The SQL server's Calcite connection uses the Ossie type system for 0.3.0.dev0 documents only. */
public class OssieSqlServerConnectStringTest {

    private static final String TYPE_SYSTEM = ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE";

    @Test
    public void currentDocumentGetsTheOssieTypeSystem() throws Exception {
        Path yaml = Files.createTempFile("ossie-current-", ".yaml");
        try {
            Files.writeString(yaml, OssieDocumentFixtures.CURRENT);
            String url = OssieSqlServer.buildCalciteConnectString(yaml, "Cur", "jdbc:h2:mem:x", "sa", "");
            assertTrue(url, url.endsWith(";caseSensitive=false" + TYPE_SYSTEM));
        } finally {
            Files.deleteIfExists(yaml);
        }
    }

    @Test
    public void legacyDocumentGetsExactlyWhatOssieAsksForIfAnything() throws Exception {
        Path yaml = Files.createTempFile("ossie-legacy-", ".yaml");
        try {
            Files.writeString(yaml, OssieDocumentFixtures.legacy("0.2.0.dev0"));
            String url = OssieSqlServer.buildCalciteConnectString(yaml, "Leg", "jdbc:h2:mem:x", "sa", "");
            assertTrue(
                    url,
                    url.endsWith(";caseSensitive=false"
                            + org.saiku.datasources.connection.SaikuOssieConnectionTypeSystemTest.expectedSuffix(
                                    "0.2.0.dev0")));
        } finally {
            Files.deleteIfExists(yaml);
        }
    }
}
