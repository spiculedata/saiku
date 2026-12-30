/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import bi.saiku.ossie.model.Expression;
import org.junit.Test;

/** Which expression Saiku runs for a field or metric: the portable {@code sql} first, then ANSI_SQL. */
public class OssieExpressionsTest {

    @Test
    public void portableSqlWinsOverTheAnsiSqlDialectEntry() {
        Expression e = Expression.portable("code_col").add("ANSI_SQL", "legacy_code");
        assertEquals("code_col", OssieExpressions.sqlOf(e));
    }

    @Test
    public void fallsBackToTheAnsiSqlEntryWhenThereIsNoPortableSql() {
        Expression e = new Expression().add("MDX", "[Measures].[x]").add("ansi_sql", "lo");
        assertEquals("lo", OssieExpressions.sqlOf(e));
    }

    @Test
    public void blankPortableSqlFallsBackToAnsiSql() {
        Expression e = Expression.portable("  ").add("ANSI_SQL", "lo");
        assertEquals("lo", OssieExpressions.sqlOf(e));
    }

    @Test
    public void noSqlAtAllIsNull() {
        assertNull(OssieExpressions.sqlOf(null));
        assertNull(OssieExpressions.sqlOf(new Expression()));
        assertNull(OssieExpressions.sqlOf(new Expression().add("MDX", "[Measures].[x]")));
    }

    @Test
    public void hasAnyCountsPortableSqlAndAnyNonBlankDialect() {
        assertTrue(OssieExpressions.hasAny(Expression.portable("x")));
        assertTrue(OssieExpressions.hasAny(new Expression().add("MDX", "[Measures].[x]")));
        assertFalse(OssieExpressions.hasAny(null));
        assertFalse(OssieExpressions.hasAny(new Expression()));
        assertFalse(OssieExpressions.hasAny(Expression.portable(" ").add("ANSI_SQL", "")));
    }
}
