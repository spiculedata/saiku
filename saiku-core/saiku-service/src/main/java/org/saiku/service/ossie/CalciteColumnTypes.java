/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link OssieColumnTypes} read from a Calcite connection's {@link DatabaseMetaData}: the columns
 * of the connection's default schema, which is the Ossie semantic model the shelf SQL runs
 * against (saiku#2730).
 *
 * <p>The column map is read once per connection and cached for that connection's lifetime. A
 * refreshed datasource opens a new connection, so a changed model is read afresh. When the
 * metadata can't be read the result knows nothing, and the translator falls back to quoting.
 */
public final class CalciteColumnTypes implements OssieColumnTypes {

    private static final Logger log = LoggerFactory.getLogger(CalciteColumnTypes.class);

    private static final Map<Connection, CalciteColumnTypes> CACHE = Collections.synchronizedMap(new WeakHashMap<>());

    /** lower-case dataset -> lower-case column -> java.sql.Types code. */
    private final Map<String, Map<String, Integer>> types;

    private CalciteColumnTypes(Map<String, Map<String, Integer>> types) {
        this.types = types;
    }

    /** The column types of {@code calcite}'s default schema; cached per connection. */
    public static OssieColumnTypes of(Connection calcite) {
        if (calcite == null) return NONE;
        return CACHE.computeIfAbsent(calcite, CalciteColumnTypes::read);
    }

    @Override
    public Integer sqlType(String dataset, String column) {
        if (dataset == null || column == null) return null;
        Map<String, Integer> columns = types.get(dataset.toLowerCase(Locale.ROOT));
        return columns == null ? null : columns.get(column.toLowerCase(Locale.ROOT));
    }

    private static CalciteColumnTypes read(Connection calcite) {
        Map<String, Map<String, Integer>> out = new HashMap<>();
        try {
            String schema = calcite.getSchema();
            DatabaseMetaData meta = calcite.getMetaData();
            try (ResultSet rs = meta.getColumns(null, schema, null, null)) {
                while (rs.next()) {
                    out.computeIfAbsent(rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT), k -> new HashMap<>())
                            .put(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT), rs.getInt("DATA_TYPE"));
                }
            }
        } catch (SQLException | RuntimeException e) {
            log.warn(
                    "Could not read the Ossie connection's column types; filter values on fields without a"
                            + " declared datatype will be quoted: {}",
                    e.getMessage());
        }
        return new CalciteColumnTypes(out);
    }
}
