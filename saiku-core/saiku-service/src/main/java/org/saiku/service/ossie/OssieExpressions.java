/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import bi.saiku.ossie.model.DialectExpression;
import bi.saiku.ossie.model.Expression;

/**
 * Which SQL Saiku runs for an Ossie field or metric expression it has read.
 *
 * <p>A {@code 0.3.0.dev0} document carries the portable {@code sql} form; that is the expression
 * Ossie's semantics apply to, so it wins. A legacy document (and a current one that carries only
 * vendor variants) falls back to the {@code ANSI_SQL} dialect entry, the dialect Saiku's SQL path
 * has always emitted. Writers (the dbt, LookML and Mondrian converters) still write ANSI_SQL.
 */
public final class OssieExpressions {

    private OssieExpressions() {}

    /** The portable {@code sql}, else the {@code ANSI_SQL} dialect entry, else null. Blank counts as absent. */
    public static String sqlOf(Expression e) {
        if (e == null) return null;
        if (!isBlank(e.getSql())) return e.getSql();
        String ansi = e.findDialect(DialectExpression.ANSI_SQL);
        return isBlank(ansi) ? null : ansi;
    }

    /** True when the expression carries a portable {@code sql} or any non-blank dialect entry. */
    public static boolean hasAny(Expression e) {
        if (e == null) return false;
        if (!isBlank(e.getSql())) return true;
        for (DialectExpression d : e.getNonportableDialects()) {
            if (d != null && !isBlank(d.getExpression())) return true;
        }
        return false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
