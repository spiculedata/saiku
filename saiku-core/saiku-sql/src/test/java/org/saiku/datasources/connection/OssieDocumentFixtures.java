/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.datasources.connection;

/** Minimal Ossie documents of the current (0.3.0.dev0) and legacy shapes. */
public final class OssieDocumentFixtures {

    public static final String CURRENT = "version: 0.3.0.dev0\n"
            + "name: Cur\n"
            + "datasets:\n"
            + "- name: m\n"
            + "  source: m\n"
            + "  primary_key: [id]\n"
            + "  fields:\n"
            + "  - {name: id, datatype: Integer, expression: {sql: id}}\n";

    private OssieDocumentFixtures() {}

    public static String legacy(String version) {
        return "version: " + version + "\n"
                + "semantic_model:\n"
                + "- name: Leg\n"
                + "  datasets:\n"
                + "  - name: m\n"
                + "    source: m\n"
                + "    primary_key: [id]\n"
                + "    fields:\n"
                + "    - name: id\n"
                + "      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n";
    }
}
