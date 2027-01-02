/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.Test;

/** saiku#2797: reads the pattern of the shipped log4j2.xml, which the admin Logs panel shows. */
public class LogPatternTest {

    private static String format(String message, Throwable thrown) throws Exception {
        String xml = Files.readString(Path.of("../../saiku-webapp/src/main/webapp/WEB-INF/classes/log4j2.xml"));
        Matcher pattern =
                Pattern.compile("<Property name=\"pattern\">(.*?)</Property>").matcher(xml);
        assertTrue(pattern.find());
        PatternLayout layout = PatternLayout.newBuilder()
                .withPattern(pattern.group(1))
                .withAlwaysWriteExceptions(!xml.contains("alwaysWriteExceptions=\"false\""))
                .build();
        return layout.toSerializable(Log4jLogEvent.newBuilder()
                .setLoggerName("org.saiku.Test")
                .setLevel(Level.ERROR)
                .setMessage(new SimpleMessage(message))
                .setThrown(thrown)
                .build());
    }

    private static long entries(String text) {
        return text.lines()
                .filter(line -> line.matches("\\d{4}-\\d\\d-\\d\\d.*"))
                .count();
    }

    @Test
    public void anExceptionCannotForgeALogEntry() throws Exception {
        String forged = "2027-01-01T00:00:00,000 INFO  [Login] admin logged in";
        for (String lineBreak : new String[] {"\n", "\r\n", "\r", "\n\n"}) {
            Exception thrown = new IllegalStateException("bad" + lineBreak + forged, new Exception("c\n" + forged));
            String text = format("Query failed", thrown);
            assertEquals(text, 1, entries(text));
            assertEquals("the exception is written once", 2, text.split("admin logged in", -1).length - 1);
            assertTrue(text, text.contains("LogPatternTest"));
        }
    }

    @Test
    public void anEntryWithoutAnExceptionIsOneLine() throws Exception {
        String text = format("Hello\nthere", null);
        assertEquals(text, 1, text.lines().count());
        assertTrue(text, text.endsWith("\\nthere" + System.lineSeparator()));
    }
}
