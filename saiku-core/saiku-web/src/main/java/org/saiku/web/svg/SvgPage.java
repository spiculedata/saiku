/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.svg;

import com.lowagie.text.Document;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfWriter;
import java.awt.Graphics2D;
import java.awt.print.PageFormat;
import java.awt.print.Paper;
import java.io.StringReader;
import java.util.regex.Pattern;
import org.apache.batik.transcoder.SVGAbstractTranscoder;
import org.apache.batik.transcoder.TranscoderException;
import org.apache.batik.transcoder.TranscoderInput;
import org.apache.batik.transcoder.print.PrintTranscoder;

/** Draws a user's SVG on a page of its own in a PDF, within the limits of the chart export (saiku#2792). */
final class SvgPage {

    private static final Pattern ROOT_WITH_NAMESPACE = Pattern.compile("^<svg\\b[^>]*\\sxmlns\\s*=");

    private SvgPage() {}

    static void add(String svg, Document document, PdfWriter writer) throws TranscoderException {
        SvgSecurity.requireSafe(svg);
        String root = svg.substring(svg.indexOf("<svg"));
        String source = ROOT_WITH_NAMESPACE.matcher(root).find()
                ? root
                : "<svg xmlns='http://www.w3.org/2000/svg'" + root.substring("<svg".length());
        document.newPage();
        float width = document.getPageSize().getWidth() - 20;
        float height = document.getPageSize().getHeight() - 20;
        BatikConverter.runBounded(() -> {
            PrintTranscoder transcoder = new PrintTranscoder();
            transcoder.addTranscodingHint(SVGAbstractTranscoder.KEY_EXECUTE_ONLOAD, Boolean.FALSE);
            transcoder.transcode(new TranscoderInput(new StringReader(source)), null);
            Paper paper = new Paper();
            paper.setSize(width, height);
            paper.setImageableArea(5, 5, width, height);
            PageFormat page = new PageFormat();
            page.setPaper(paper);

            PdfContentByte content = writer.getDirectContent();
            content.saveState();
            content.concatCTM(1.0f, 0, 0, 1.0f, 36, 0);
            Graphics2D graphics = content.createGraphics(width, height);
            transcoder.print(graphics, page, 0);
            graphics.dispose();
            content.restoreState();
            return null;
        });
    }
}
