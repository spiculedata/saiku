/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.drillthrough;

import java.sql.ResultSet;

public class DrillThroughResult {
    private final ResultSet resultSet;
    private final String[] simpleHeaders;

    public DrillThroughResult(ResultSet resultSet, String[] simpleHeaders) {
        this.resultSet = resultSet;
        this.simpleHeaders = simpleHeaders;
    }

    /** One heading for each column of the result set, in its order. */
    public String[] getSimpleHeaders() {
        return simpleHeaders;
    }

    public ResultSet getResultSet() {
        return resultSet;
    }
}
