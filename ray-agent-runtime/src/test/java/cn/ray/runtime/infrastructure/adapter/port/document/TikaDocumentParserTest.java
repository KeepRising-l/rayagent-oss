package cn.ray.runtime.infrastructure.adapter.port.document;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class TikaDocumentParserTest {

    private final TikaDocumentParser parser = new TikaDocumentParser();

    @Test
    void parsesPlainTextPreservingParagraphs() {
        String raw = "第一段内容\n\n\n\n第二段内容";
        String parsed = parser.parse(new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)), "notes.md");
        assertEquals("第一段内容\n\n第二段内容", parsed);
    }

    @Test
    void normalizesOcrTextSpacesAndRadicalSplits() {
        String raw = "消 息 补 偿 与 异 步 亻壬 务 ， 使 用 Spring B00t 与 线 程 氵也 。";
        String cleaned = TikaDocumentParser.normalizeOcrText(raw);
        assertEquals("消息补偿与异步任务，使用 Spring Boot 与线程池。", cleaned);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void extractsTextFromImageOnlyPdfViaOcrFallback() throws Exception {
        BufferedImage img = new BufferedImage(1200, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 1200, 300);
        g.setColor(Color.BLACK);
        g.setFont(new Font("SansSerif", Font.BOLD, 48));
        g.drawString("RayAgent Resume OCR Test 2026", 60, 160);
        g.dispose();

        ByteArrayOutputStream pdfOut = new ByteArrayOutputStream();
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDImageXObject pdImage = LosslessFactory.createFromImage(doc, img);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(pdImage, 40, 500, 500, 125);
            }
            doc.save(pdfOut);
        }

        String extracted = parser.parse(new ByteArrayInputStream(pdfOut.toByteArray()), "scan.pdf");
        assertFalse(extracted.isBlank(), "Image-only PDF should extract non-empty text via OCR fallback");
        assertTrue(extracted.contains("RayAgent") || extracted.contains("Resume"),
                "Unexpected OCR text: " + extracted);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void extractsResumeFromLocalOutlinedPdfIfPresent() throws Exception {
        Path resumePath = Path.of("D:/DS/data/kb-sources/07ba0406-45aa-4986-a136-7d962ce058ec");
        if (!Files.exists(resumePath)) {
            return;
        }
        try (var in = Files.newInputStream(resumePath)) {
            String extracted = parser.parse(in, "11.12简历.pdf");
            assertTrue(extracted.length() > 300, "Expected full resume text, got length=" + extracted.length());
            assertTrue(extracted.contains("李凯瑞"), "Should contain candidate name");
            assertTrue(extracted.contains("RayAgent"), "Should contain project name");
        }
    }
}
