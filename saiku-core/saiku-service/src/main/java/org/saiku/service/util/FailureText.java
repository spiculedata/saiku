/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.util;

import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.olap4j.OlapException;
import org.saiku.olap.util.exception.SaikuOlapException;
import org.saiku.service.util.exception.SaikuValidationException;
import org.slf4j.Logger;

/**
 * What a caller may read about a failure (saiku#2797, the rule of saiku#1920 for the other endpoints).
 *
 * <p>An exception can quote generated SQL, tables, hosts or a JDBC URL, so the caller gets a reference
 * and the text is in the server log under that reference. The one exception is a message about the
 * caller's own query, such as a misspelt member: without it nobody could correct an MDX statement, and
 * it says nothing beyond what the caller sent.
 */
public final class FailureText {

    private static final int MAX_CHARS = 1_000;

    private FailureText() {}

    /** Logs {@code failure} and returns the text for the caller. {@code what} is like "The export". */
    public static String of(Logger log, String what, Throwable failure) {
        String aboutTheQuery = aboutTheQuery(failure);
        if (aboutTheQuery != null) {
            log.warn("{} failed: {}", what, aboutTheQuery);
            return aboutTheQuery;
        }
        String ref = UUID.randomUUID().toString().substring(0, 8);
        log.error("{} failed [ref={}]", what, ref, failure);
        return what + " failed; see the server log for ref " + ref;
    }

    private static String aboutTheQuery(Throwable failure) {
        boolean known = false;
        for (Throwable t : ExceptionUtils.getThrowableList(failure)) {
            if (t instanceof SQLException && !(t instanceof OlapException)) {
                return null;
            }
            known = isAboutTheQuery(t); // of the last one, the root cause
        }
        if (!known) {
            return null;
        }
        String message = ExceptionUtils.getRootCauseMessage(failure);
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("internal error") || lower.contains("sql") || lower.contains("jdbc")) {
            return null;
        }
        return message.length() > MAX_CHARS ? message.substring(0, MAX_CHARS) + "…" : message;
    }

    private static boolean isAboutTheQuery(Throwable t) {
        return t instanceof SaikuOlapException
                || t instanceof SaikuValidationException
                || t instanceof OlapException
                || t.getClass().getName().startsWith("mondrian.");
    }
}
