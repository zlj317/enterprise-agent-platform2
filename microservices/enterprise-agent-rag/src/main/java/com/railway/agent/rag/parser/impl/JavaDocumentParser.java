package com.railway.agent.rag.parser.impl;

import com.railway.agent.rag.parser.DocumentParser;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Java 文档解析实现；覆盖 PDF、Word、Excel、PowerPoint 和常见文本格式。 */
@Component
public class JavaDocumentParser implements DocumentParser {
    /** 支持解析的扩展名总集合。 */
    private static final Set<String> SUPPORTED = Set.of("PDF", "DOCX", "XLSX", "XLS", "PPTX", "TXT", "MD", "CSV", "JSON", "XML", "HTML", "LOG");
    /** 单文档提取正文上限，超过时拒绝继续索引以保护堆内存。 */
    private static final int MAX_TEXT_LENGTH = 20_000_000;

    /** 根据大写扩展名判断是否可解析。 */
    @Override
    public boolean supports(String extension) {
        return extension != null && SUPPORTED.contains(extension.trim().toUpperCase(Locale.ROOT));
    }

    /** 按文件类型分派到对应解析器，所有输入流都由调用方统一关闭。 */
    @Override
    public List<ParsedPage> parse(InputStream input, String extension) throws Exception {
        String type = extension == null ? "" : extension.trim().toUpperCase(Locale.ROOT);
        if (!supports(type)) {
            throw new IllegalArgumentException("Unsupported document type: " + type);
        }
        return switch (type) {
            case "PDF" -> parsePdf(input);
            case "DOCX" -> parseWord(input);
            case "XLSX", "XLS" -> parseWorkbook(input);
            case "PPTX" -> parseSlides(input);
            default -> List.of(new ParsedPage(1, "正文", clean(readText(input))));
        };
    }

    /** PDFBox 按页提取，引用可以保留真实页码。 */
    private List<ParsedPage> parsePdf(InputStream input) throws Exception {
        try (PDDocument document = Loader.loadPDF(input.readAllBytes())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            List<ParsedPage> pages = new ArrayList<>();
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = clean(stripper.getText(document));
                if (!text.isBlank()) {
                    pages.add(new ParsedPage(page, "第 " + page + " 页", text));
                }
            }
            return pages;
        }
    }

    /** POI 按段落和表格提取 Word 正文，页号使用近似来源页。 */
    private List<ParsedPage> parseWord(InputStream input) throws Exception {
        try (XWPFDocument document = new XWPFDocument(input)) {
            StringBuilder text = new StringBuilder();
            document.getParagraphs().forEach(paragraph -> text.append(paragraph.getText()).append('\n'));
            document.getTables().forEach(table -> table.getRows().forEach(row -> {
                row.getTableCells().forEach(cell -> text.append(cell.getText()).append('\t'));
                text.append('\n');
            }));
            String content = clean(text.toString());
            return content.isBlank() ? List.of() : List.of(new ParsedPage(1, "Word 正文", content));
        }
    }

    /** WorkbookFactory 同时支持 XLSX 和旧版 XLS，并按工作表保留章节。 */
    private List<ParsedPage> parseWorkbook(InputStream input) throws Exception {
        List<ParsedPage> pages = new ArrayList<>();
        try (Workbook workbook = WorkbookFactory.create(input)) {
            int page = 1;
            for (var sheet : workbook) {
                StringBuilder text = new StringBuilder();
                sheet.forEach(row -> {
                    row.forEach(cell -> text.append(cell.toString()).append('\t'));
                    text.append('\n');
                });
                String content = clean(text.toString());
                if (!content.isBlank()) {
                    pages.add(new ParsedPage(page++, sheet.getSheetName(), content));
                }
            }
        }
        return pages;
    }

    /** 提取 PowerPoint 文本形状，不把图片或嵌入对象伪装成已识别正文。 */
    private List<ParsedPage> parseSlides(InputStream input) throws Exception {
        List<ParsedPage> pages = new ArrayList<>();
        try (XMLSlideShow presentation = new XMLSlideShow(input)) {
            int page = 1;
            for (XSLFSlide slide : presentation.getSlides()) {
                StringBuilder text = new StringBuilder();
                slide.getShapes().forEach(shape -> {
                    if (shape instanceof XSLFTextShape textShape) {
                        text.append(textShape.getText()).append('\n');
                    }
                });
                String content = clean(text.toString());
                if (!content.isBlank()) {
                    pages.add(new ParsedPage(page, "Slide " + page, content));
                }
                page++;
            }
        }
        return pages;
    }

    /** 以 UTF-8 读取文本文件，兼容带 BOM 的 Windows 文本。 */
    private String readText(InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        input.transferTo(output);
        byte[] bytes = output.toByteArray();
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        return text;
    }

    /** 规范化空白并拒绝空正文或超大正文。 */
    private String clean(String text) {
        String cleaned = text.replace('\r', '\n').replaceAll("[\\t ]+", " ")
                .replaceAll("\\n{3,}", "\n\n").trim();
        if (cleaned.length() > MAX_TEXT_LENGTH) {
            throw new IllegalArgumentException("Extracted document text is too large");
        }
        return cleaned;
    }
}
