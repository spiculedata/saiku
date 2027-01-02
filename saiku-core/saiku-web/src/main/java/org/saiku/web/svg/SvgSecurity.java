/*
 *   Copyright 2026 Spicule Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 */
package org.saiku.web.svg;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;
import org.saiku.service.util.xml.SecureXml;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * saiku#1165 hardening for user-supplied SVG fed to Batik transcoders.
 *
 * <p>The chart/PDF export endpoints accept an SVG string from any authenticated
 * user and hand it to Batik. By default Batik resolves external references and
 * DOCTYPE entities, so a crafted SVG can mount SSRF
 * ({@code <image href="http://169.254.169.254/...">}), local file read
 * ({@code href="file:///etc/passwd"}) or XXE. Saiku's chart SVGs are always
 * self-contained (inline geometry + optional inline {@code data:} images), so we
 * reject anything that would make Batik reach off-document: a DOCTYPE
 * declaration, or any {@code href}/{@code url(...)} target that is not a raster
 * {@code data:} image or a same-document {@code #fragment}.
 *
 * <p>saiku#2792: the check reads the parsed document, so it sees what Batik sees: {@code u&#114;l(...)}
 * and the CSS escape {@code \40 import} are decoded first. It also limits the size of the document,
 * counting an element again for every reference that draws it: thirty nested groups that each use the
 * one before twice are a few hundred characters and a billion elements.
 */
public final class SvgSecurity {

    static final int MAX_CHARS = 20 * 1024 * 1024;
    static final int MAX_ELEMENTS = 500_000;
    static final int MAX_DEPTH = 200;

    private SvgSecurity() {}

    private static final Pattern CSS_URL = Pattern.compile("url\\(\\s*['\"]?([^'\")]*)", Pattern.CASE_INSENSITIVE);

    /** Any CSS {@code @import} rule, whatever its target syntax (saiku#2347). */
    private static final Pattern CSS_IMPORT = Pattern.compile("@\\s*import\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern CSS_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern CSS_ESCAPE = Pattern.compile("\\\\(?:([0-9a-fA-F]{1,6})\\s?|(.))", Pattern.DOTALL);
    private static final Pattern RASTER =
            Pattern.compile("data:image/(?:png|jpe?g|gif|webp)[;,].*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * @throws SvgExportException 413 if the SVG is too large; 400 if it is not well-formed or has a
     *     DOCTYPE, a stylesheet import or an external reference
     */
    public static void requireSafe(String svg) {
        if (svg == null) {
            return;
        }
        if (svg.length() > MAX_CHARS) {
            throw tooLarge("is longer than " + MAX_CHARS + " characters");
        }
        if (svg.toLowerCase(Locale.ROOT).contains("<!doctype")) {
            throw refused("SVG DOCTYPE declarations are not allowed");
        }
        int root = svg.indexOf("<svg");
        if (root < 0) {
            throw refused("The export needs an SVG document");
        }
        Checker checker = new Checker();
        try {
            // Without namespaces, because charts leave out the declaration of xlink.
            SAXParserFactory factory = SecureXml.secureSaxParserFactory();
            factory.setNamespaceAware(false);
            factory.newSAXParser().parse(new InputSource(new StringReader(svg.strip())), checker);
        } catch (SvgExportException e) {
            throw e;
        } catch (Exception e) {
            throw refused("The SVG is not well-formed XML");
        }
        checker.requireBoundedDrawing();
    }

    private static SvgExportException refused(String why) {
        return new SvgExportException(400, why);
    }

    private static SvgExportException tooLarge(String what) {
        return new SvgExportException(413, "The SVG " + what);
    }

    private static final class Node {
        final List<Node> children = new ArrayList<>();
        final List<String> uses = new ArrayList<>();
        long cost; // 0: not counted yet
    }

    private static final class Checker extends DefaultHandler {
        private final List<Node> open = new ArrayList<>();
        private final List<StringBuilder> styles = new ArrayList<>();
        private final Map<String, Node> byId = new HashMap<>();
        private Node root;
        private int elements;

        @Override
        public void startElement(String uri, String localName, String name, Attributes attributes) {
            if (++elements > MAX_ELEMENTS) {
                throw tooLarge("has more than " + MAX_ELEMENTS + " elements");
            }
            if (open.size() >= MAX_DEPTH) {
                throw tooLarge("is nested more than " + MAX_DEPTH + " levels deep");
            }
            Node node = new Node();
            if (root == null) {
                root = node;
            } else {
                open.get(open.size() - 1).children.add(node);
            }
            open.add(node);
            styles.add(local(name).equalsIgnoreCase("style") ? new StringBuilder() : null);
            for (int i = 0; i < attributes.getLength(); i++) {
                attribute(node, attributes.getQName(i), attributes.getValue(i));
            }
        }

        private void attribute(Node node, String name, String value) {
            String local = local(name).toLowerCase(Locale.ROOT);
            if (name.equalsIgnoreCase("xml:base")) {
                throw refused("xml:base is not allowed in exported SVG");
            } else if (local.equals("href")) {
                reference(node, value);
            } else if (name.equals("id")) {
                byId.putIfAbsent(value, node);
            } else {
                css(node, value);
            }
        }

        private void css(Node node, String text) {
            String decoded = decode(text);
            // Once as written and once without comments, which may also stand inside a name.
            for (String css : List.of(decoded, CSS_COMMENT.matcher(decoded).replaceAll(""))) {
                if (CSS_IMPORT.matcher(css).find()) {
                    throw refused("CSS @import is not allowed in exported SVG");
                }
                Matcher url = CSS_URL.matcher(css);
                while (url.find()) {
                    reference(node, url.group(1));
                }
            }
        }

        private static String decode(String css) {
            return css.indexOf('\\') < 0
                    ? css
                    : CSS_ESCAPE.matcher(css).replaceAll(m -> {
                        if (m.group(1) == null) {
                            return Matcher.quoteReplacement(m.group(2));
                        }
                        int c = Integer.parseInt(m.group(1), 16);
                        return Matcher.quoteReplacement(Character.isValidCodePoint(c) ? Character.toString(c) : "?");
                    });
        }

        private static void reference(Node node, String value) {
            String target = value.trim();
            if (target.startsWith("#")) {
                node.uses.add(target.substring(1));
            } else if (!target.isEmpty() && !RASTER.matcher(target).matches()) {
                throw refused("External references are not allowed in exported SVG");
            }
        }

        @Override
        public void characters(char[] text, int start, int length) {
            StringBuilder style = styles.isEmpty() ? null : styles.get(styles.size() - 1);
            if (style != null) {
                style.append(text, start, length);
            }
        }

        @Override
        public void endElement(String uri, String localName, String name) {
            Node node = open.remove(open.size() - 1);
            StringBuilder style = styles.remove(styles.size() - 1);
            if (style != null) {
                css(node, style.toString());
            }
        }

        @Override
        public void processingInstruction(String target, String data) {
            if (target.equalsIgnoreCase("xml-stylesheet")) {
                throw refused("xml-stylesheet processing instructions are not allowed in exported SVG");
            }
        }

        @Override
        public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("external entity");
        }

        private static String local(String name) {
            return name.substring(name.indexOf(':') + 1);
        }

        private void requireBoundedDrawing() {
            if (root != null) {
                cost(root, new HashSet<>());
            }
        }

        /** How many elements are drawn for {@code node}, with everything it refers to. */
        private long cost(Node node, Set<Node> path) {
            if (node.cost > 0) {
                return node.cost;
            }
            if (!path.add(node)) {
                throw refused("The SVG refers to itself");
            }
            if (path.size() > MAX_DEPTH * 2) {
                throw tooLarge("has too long a chain of references");
            }
            long sum = 1;
            for (Node child : node.children) {
                sum += cost(child, path);
            }
            for (String id : node.uses) {
                Node used = byId.get(id);
                sum += used == null ? 0 : cost(used, path);
            }
            if (sum > MAX_ELEMENTS) {
                throw tooLarge("draws more than " + MAX_ELEMENTS + " elements");
            }
            path.remove(node);
            return node.cost = sum;
        }
    }
}
