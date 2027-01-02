/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.svg;

import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * saiku#1165 — SVG export must reject anything that would make Batik fetch an
 * external resource (SSRF / local-file-read) or expand external entities (XXE).
 */
public class SvgSecurityTest {

    private static void rejected(String svg) {
        try {
            SvgSecurity.requireSafe(svg);
            fail("expected rejection for: " + svg);
        } catch (IllegalArgumentException | SvgExportException expected) {
            // good
        }
    }

    @Test
    public void rejectsDoctype() {
        rejected("<?xml version=\"1.0\"?><!DOCTYPE svg [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><svg/>");
    }

    @Test
    public void rejectsHttpImageHref() {
        rejected(
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><image xlink:href=\"http://169.254.169.254/latest/meta-data/\"/></svg>");
    }

    @Test
    public void rejectsFileHref() {
        rejected("<svg><image href=\"file:///etc/passwd\"/></svg>");
    }

    @Test
    public void rejectsHttpsAndCssUrl() {
        rejected("<svg><image href=\"https://evil.example.com/x.png\"/></svg>");
        rejected("<svg><rect style=\"fill:url('http://evil/x')\"/></svg>");
    }

    @Test
    public void rejectsBareAbsolutePathHref() {
        rejected("<svg><image href=\"/etc/passwd\"/></svg>");
    }

    @Test
    public void rejectsCssImportInEveryQuotingForm() {
        rejected("<svg><style>@import \"http://evil/x.css\";</style></svg>");
        rejected("<svg><style>@import 'http://evil/x.css';</style></svg>");
        rejected("<svg><style>@import \"file:///etc/passwd\";</style></svg>");
        rejected("<svg><style>@IMPORT   \"//evil/x.css\";</style></svg>");
        rejected("<svg><style>@import url(http://evil/x.css);</style></svg>");
    }

    @Test
    public void rejectsXmlStylesheetProcessingInstruction() {
        rejected("<?xml-stylesheet href=\"http://evil/x.css\" type=\"text/css\"?><svg/>");
        rejected("<?xml-stylesheet type=\"text/css\" href=\"#local\"?><svg/>");
    }

    @Test
    public void allowsInlineStyleWithoutImport() {
        SvgSecurity.requireSafe("<svg><style>.a{fill:red}</style><path class=\"a\" d=\"M0 0\"/></svg>");
    }

    @Test
    public void allowsSelfContainedSvg() {
        // No refs at all — the normal ECharts chart export.
        SvgSecurity.requireSafe("<svg xmlns=\"http://www.w3.org/2000/svg\"><path d=\"M0 0 L10 10\"/></svg>");
        // Inline data: image and same-document fragment refs are safe.
        SvgSecurity.requireSafe("<svg><image href=\"data:image/png;base64,AAAA\"/><use xlink:href=\"#g1\"/></svg>");
        // null is a no-op (blank-svg paths skip transcoding anyway).
        SvgSecurity.requireSafe(null);
    }

    /** saiku#2792: Batik sees the decoded text, so the check has to. */
    @Test
    public void rejectsEncodedSpellings() {
        rejected("<svg><style>@&#105;mport \"http://host/x.css\";</style></svg>");
        rejected("<svg><style>@\\69 mport \"http://host/x.css\";</style></svg>");
        rejected("<svg><style>.a{fill:u&#114;l(http://host/x)}</style></svg>");
        rejected("<svg><rect style=\"fill:u\\72l(http://host/x)\"/></svg>");
        rejected("<svg><rect fill=\"&#117;rl(http://host/x)\"/></svg>");
        rejected("<svg><style><![CDATA[@import 'http://host/x.css';]]></style></svg>");
        rejected("<svg xmlns:x=\"http://www.w3.org/1999/xlink\"><image x:href=\"http://host/x.png\"/></svg>");
    }

    @Test
    public void rejectsNestedSvgImagesAndXmlBase() {
        rejected("<svg><image xlink:href=\"data:image/svg+xml;base64,PHN2Zy8+\"/></svg>");
        rejected("<svg><image xlink:href=\"data:text/html,x\"/></svg>");
        rejected("<svg xml:base=\"file:///etc/\"><use xlink:href=\"#a\"/></svg>");
        rejected("<svg><g></svg>");
        rejected("no svg at all");
    }

    @Test
    public void rejectsAnSvgThatDrawsTooMuch() {
        for (String use : new String[] {"<use xlink:href=\"#g%d\"/>", "<rect style=\"fill:url(#g%d)\"/>"}) {
            StringBuilder bomb = new StringBuilder("<svg><g id=\"g0\"><rect/></g>");
            for (int i = 1; i <= 30; i++) {
                bomb.append("<g id=\"g").append(i).append("\">");
                bomb.append(String.format(use, i - 1).repeat(2)).append("</g>");
            }
            tooLarge(bomb.append("</svg>").toString());
        }
        rejected("<svg><g id=\"a\"><use xlink:href=\"#a\"/></g></svg>");
        tooLarge("<svg>" + "<g>".repeat(300) + "</g>".repeat(300) + "</svg>");
        tooLarge("<svg>" + "<g/>".repeat(500_000) + "</svg>");
        tooLarge("<svg>" + " ".repeat(20 * 1024 * 1024) + "</svg>");
    }

    private static void tooLarge(String svg) {
        try {
            SvgSecurity.requireSafe(svg);
            fail("expected a refusal");
        } catch (SvgExportException e) {
            org.junit.Assert.assertEquals(413, e.getHttpStatus());
        }
    }

    @Test
    public void allowsGradientsMarkersAndRepeatedUse() {
        SvgSecurity.requireSafe("<?xml version=\"1.0\"?>\n<svg><defs><linearGradient id=\"a\"/><g id=\"b\"/></defs>"
                + "<path fill=\"url(#a)\" marker-end=\"url('#b')\"/>" + "<use href=\"#b\"/>".repeat(1000) + "</svg>");
    }
}
