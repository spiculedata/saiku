/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

/**
 * The SQL type ({@link java.sql.Types}) of a dataset column as the live Ossie connection reports
 * it. The shelf translator uses it to type a filter literal when the model declares no datatype
 * for the field (saiku#2730).
 */
@FunctionalInterface
public interface OssieColumnTypes {

    /** Nothing is known; every undeclared field's literal is quoted. */
    OssieColumnTypes NONE = (dataset, column) -> null;

    /**
     * The {@link java.sql.Types} code of {@code dataset.column} (both matched ignoring case), or
     * null when it can't be determined.
     */
    Integer sqlType(String dataset, String column);
}
