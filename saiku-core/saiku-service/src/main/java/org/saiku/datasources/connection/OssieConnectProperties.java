/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.datasources.connection;

import bi.saiku.ossie.OssieYamlReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.Properties;
import java.util.TreeSet;

/**
 * The Calcite connection properties a {@code jdbc:calcite:} connection over Ossie's {@code
 * OssieSchemaFactory} needs for a given document, as a connect-string suffix.
 *
 * <p>Calcite fixes a connection's type system when it opens the connection, before it reads the
 * model, so the schema factory cannot choose it. For a {@code 0.3.0.dev0} document ossie 0.2.0
 * requires {@code typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE} (without it,
 * queries that read the model fail; it is what makes an integer AVG return its fraction). Legacy
 * documents need nothing, so their results stay as they were. Ossie owns that rule ({@code
 * OssieSchemaFactory.connectionProperties(version)}); this class only asks it.
 *
 * <p>{@code ossie-sql} is a runtime dependency of this module (the factory is named by string in
 * the Calcite model), so the call is reflective.
 */
public final class OssieConnectProperties {

    static final String SCHEMA_FACTORY = "bi.saiku.ossie.sql.internal.OssieSchemaFactory";

    private OssieConnectProperties() {}

    /** {@code ;key=value} pairs to append to the connect string; empty for a legacy document. */
    public static String suffixFor(Path ossieYaml) {
        return toSuffix(connectionProperties(documentVersion(ossieYaml)));
    }

    static String documentVersion(Path ossieYaml) {
        try {
            return new OssieYamlReader().read(ossieYaml).getVersion();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the Ossie document " + ossieYaml, e);
        }
    }

    static Properties connectionProperties(String documentVersion) {
        try {
            Object props = Class.forName(SCHEMA_FACTORY)
                    .getMethod("connectionProperties", String.class)
                    .invoke(null, documentVersion);
            return (Properties) props;
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("Ossie could not name the connection properties", e.getCause());
        } catch (ReflectiveOperationException | ClassCastException e) {
            throw new IllegalStateException(
                    SCHEMA_FACTORY + ".connectionProperties(String) is not available — ossie-sql 0.2.0+ is required",
                    e);
        }
    }

    static String toSuffix(Properties props) {
        StringBuilder out = new StringBuilder();
        for (String key : new TreeSet<>(props.stringPropertyNames())) {
            String value = props.getProperty(key);
            if (key.indexOf(';') >= 0 || key.indexOf('=') >= 0 || value.indexOf(';') >= 0) {
                throw new IllegalStateException("Connection property cannot be put in a connect string: " + key);
            }
            out.append(';').append(key).append('=').append(value);
        }
        return out.toString();
    }
}
