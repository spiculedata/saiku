/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.datasource;

import java.io.IOException;
import java.io.StringReader;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import javax.xml.parsers.ParserConfigurationException;
import org.saiku.service.util.xml.SecureXml;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Refuses a Mondrian schema that names a class or contains a script (saiku#2800).
 *
 * <p>Mondrian loads the class of a user-defined function, formatter, member reader or role by name, so
 * such a schema runs code on the server, and whoever can save a schema is not meant to have that power
 * ({@link JdbcUrlPolicy} refuses the same in a connect string). An operator who uses such classes lists
 * them in {@value #ALLOWED_CLASSES_PROPERTY}.
 */
public final class SchemaClassPolicy {

    /** Full class names, separated by commas. */
    public static final String ALLOWED_CLASSES_PROPERTY = "saiku.schema.allowedClasses";

    /** {@code true} permits {@code <Script>} elements. */
    public static final String ALLOW_SCRIPTS_PROPERTY = "saiku.schema.allowScripts";

    private static final Set<String> CLASS_ATTRIBUTES = Set.of("classname", "formatter", "memberreaderclass");

    private SchemaClassPolicy() {}

    /** @throws IllegalArgumentException with a text for the admin */
    public static void check(String schemaXml) {
        if (schemaXml == null || schemaXml.isBlank()) {
            return;
        }
        String xml = withoutByteOrderMark(schemaXml);
        if (!xml.stripLeading().startsWith("<")) {
            return; // not XML, such as the properties file of a <Translation>; no parser reads it as a schema
        }
        try {
            SecureXml.secureSaxParserFactory()
                    .newSAXParser()
                    .parse(new InputSource(new StringReader(xml)), new Handler());
        } catch (SAXException e) {
            throw new IllegalArgumentException(
                    "The schema is not well-formed XML, or it has a DOCTYPE, which is not supported", e);
        } catch (IOException | ParserConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String withoutByteOrderMark(String xml) {
        return xml.charAt(0) == '\uFEFF' ? xml.substring(1) : xml;
    }

    private static final class Handler extends DefaultHandler {
        private final Set<String> allowed = Arrays.stream(
                        System.getProperty(ALLOWED_CLASSES_PROPERTY, "").split(","))
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toSet());

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes) {
            if (localName.equalsIgnoreCase("Script") && !Boolean.getBoolean(ALLOW_SCRIPTS_PROPERTY)) {
                throw new IllegalArgumentException("The schema has a <Script>. An operator can allow scripts with -D"
                        + ALLOW_SCRIPTS_PROPERTY + "=true");
            }
            for (int i = 0; i < attributes.getLength(); i++) {
                String value = attributes.getValue(i).trim();
                if (CLASS_ATTRIBUTES.contains(attributes.getLocalName(i).toLowerCase(Locale.ROOT))
                        && !value.isEmpty()
                        && !allowed.contains(value)) {
                    throw new IllegalArgumentException(
                            "The schema names a class that is not allowed (" + localName + " "
                                    + attributes.getLocalName(i) + "). An operator can allow it with -D"
                                    + ALLOWED_CLASSES_PROPERTY);
                }
            }
        }
    }
}
