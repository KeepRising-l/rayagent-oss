package cn.ray.runtime.infrastructure.adapter.port.document;

import cn.ray.application.kb.port.DocumentParserPort;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Tika 文档解析器 - 实现 DocumentParserPort
 *
 * 支持 PDF、DOCX、HTML 等二进制格式（tika-parsers-standard）；
 * TXT / Markdown 纯文本直接按 UTF-8 读取，更快且不丢换行结构（分块依赖段落）。
 * 对于曲线矢量化（如 Microsoft Print to PDF）或扫描件 PDF，当常规文本流提取为空时，
 * 自动使用 PDFBox 渲染页面并调用本地 OCR（Windows Media OCR / Tesseract）提取文本。
 */
@Component
public class TikaDocumentParser implements DocumentParserPort {

    private static final Logger log = LoggerFactory.getLogger(TikaDocumentParser.class);

    /**
     * 单文档解析文本上限（字符数）。
     * Tika.parseToString 默认仅 10 万字符——超限直接抛异常或静默截断，大文档根本无法入库；
     * 这里显式放宽到 200 万字符，超限时给出对用户可读的错误信息。
     */
    private static final int MAX_TEXT_LENGTH = 2_000_000;

    /** OCR 回退最大渲染页数与渲染分辨率（DPI） */
    private static final int MAX_OCR_PAGES = 20;
    private static final float OCR_RENDER_DPI = 300f;
    private static final int MIN_EFFECTIVE_PDF_CHARS = 15;

    private final AutoDetectParser parser = new AutoDetectParser();

    @Override
    public String parse(InputStream inputStream, String filename) {
        try {
            byte[] rawBytes = inputStream.readAllBytes();
            String text;
            if (isPlainText(filename)) {
                text = new String(rawBytes, StandardCharsets.UTF_8);
            } else {
                // 用显式 ContentHandler 而不是 parseToString：不受其内置 10 万字符上限约束
                BodyContentHandler handler = new BodyContentHandler(MAX_TEXT_LENGTH);
                Metadata metadata = new Metadata();
                if (filename != null) {
                    metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
                }
                ParseContext context = new ParseContext();
                context.set(org.apache.tika.parser.Parser.class, parser);
                parser.parse(new ByteArrayInputStream(rawBytes), handler, metadata, context);
                text = handler.toString();
            }

            String cleaned = text == null ? "" : text.replaceAll("\\n{3,}", "\n\n").trim();

            // 若是 PDF 且常规文本层提取为空（例如 Microsoft Print to PDF 转曲简历或扫描件），自动回退页面渲染 + OCR
            if (isPdf(filename, rawBytes) && countEffectiveChars(cleaned) < MIN_EFFECTIVE_PDF_CHARS) {
                log.info("[DocumentParser] PDF 常规文本层提取不足 ({} chars)，启动页面渲染 OCR 回退: {}",
                        countEffectiveChars(cleaned), filename);
                String ocrText = extractPdfWithOcrFallback(rawBytes, filename);
                if (ocrText != null && !ocrText.isBlank()) {
                    cleaned = ocrText.replaceAll("\\n{3,}", "\n\n").trim();
                    log.info("[DocumentParser] PDF OCR 回退提取成功: file={}, chars={}", filename, cleaned.length());
                }
            }

            return cleaned;
        } catch (TikaException e) {
            // BodyContentHandler 超限的报错形如 "Your document contained more than the maximum number of characters..."
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.contains("maximum number of characters")) {
                throw new RuntimeException(String.format(
                        "文档文本超过解析上限（约 %d 万字符），请拆分后上传", MAX_TEXT_LENGTH / 10_000), e);
            }
            throw new RuntimeException("Failed to parse document: " + filename, e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse document: " + filename, e);
        }
    }

    private int countEffectiveChars(String s) {
        if (s == null || s.isBlank()) {
            return 0;
        }
        return s.replaceAll("\\s+", "").length();
    }

    private boolean isPlainText(String filename) {
        if (filename == null) {
            return false;
        }
        String name = filename.toLowerCase(Locale.ROOT);
        return name.endsWith(".md") || name.endsWith(".markdown")
                || name.endsWith(".txt") || name.endsWith(".text");
    }

    private boolean isPdf(String filename, byte[] rawBytes) {
        if (filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            return true;
        }
        return rawBytes != null && rawBytes.length >= 5
                && rawBytes[0] == '%' && rawBytes[1] == 'P'
                && rawBytes[2] == 'D' && rawBytes[3] == 'F' && rawBytes[4] == '-';
    }

    /**
     * 将无文本层的 PDF（转曲 PDF / 扫描件 PDF）渲染为高清图片并调用本地 OCR 提取文本。
     */
    private String extractPdfWithOcrFallback(byte[] pdfBytes, String filename) {
        Path tempDir = null;
        try (PDDocument document = PDDocument.load(pdfBytes)) {
            int totalPages = document.getNumberOfPages();
            if (totalPages <= 0) {
                return "";
            }
            int pagesToRender = Math.min(totalPages, MAX_OCR_PAGES);
            tempDir = Files.createTempDirectory("ray-pdf-ocr-");
            PDFRenderer renderer = new PDFRenderer(document);

            List<Path> imagePaths = new ArrayList<>(pagesToRender);
            for (int page = 0; page < pagesToRender; page++) {
                BufferedImage image = renderer.renderImageWithDPI(page, OCR_RENDER_DPI, ImageType.RGB);
                Path pngPath = tempDir.resolve(String.format("page_%03d.png", page));
                ImageIO.write(image, "PNG", pngPath.toFile());
                imagePaths.add(pngPath);
            }

            String ocrBody = "";
            if (isWindows()) {
                ocrBody = runWindowsMediaOcr(tempDir);
            }
            if (ocrBody == null || ocrBody.isBlank()) {
                ocrBody = runTesseractOcr(imagePaths);
            }

            String normalizedBody = normalizeOcrText(ocrBody);
            StringBuilder fullText = new StringBuilder();

            PDDocumentInformation info = document.getDocumentInformation();
            String docTitle = info != null && info.getTitle() != null ? info.getTitle().trim() : "";
            if (!docTitle.isEmpty() && !normalizedBody.startsWith(docTitle)) {
                fullText.append(docTitle).append("\n\n");
            }
            if (!normalizedBody.isEmpty()) {
                fullText.append(normalizedBody);
            }
            return fullText.toString().trim();
        } catch (Exception e) {
            log.warn("[DocumentParser] PDF OCR 回退异常: file={}, err={}", filename, e.getMessage());
            return "";
        } finally {
            if (tempDir != null) {
                try (Stream<Path> walk = Files.walk(tempDir)) {
                    walk.sorted(Comparator.reverseOrder())
                            .map(Path::toFile)
                            .forEach(File::delete);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 调用 Windows 内置 Windows.Media.Ocr.OcrEngine 批量识别渲染后的 PNG 页面（无需外置依赖，离线毫秒级响应）。
     */
    private String runWindowsMediaOcr(Path tempDir) {
        try {
            String psScript = String.join("\r\n",
                    "param([string]$DirPath)",
                    "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
                    "Add-Type -AssemblyName System.Runtime.WindowsRuntime",
                    "$null = [Windows.Storage.StorageFile, Windows.Storage, ContentType = WindowsRuntime]",
                    "$null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType = WindowsRuntime]",
                    "$null = [Windows.Foundation.IAsyncOperation`1, Windows.Foundation, ContentType = WindowsRuntime]",
                    "$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Foundation, ContentType = WindowsRuntime]",
                    "$null = [Windows.Globalization.Language, Windows.Globalization, ContentType = WindowsRuntime]",
                    "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
                    "Function Await($WinRtTask, $ResultType) {",
                    "    $asTask = $asTaskGeneric.MakeGenericMethod($ResultType)",
                    "    $netTask = $asTask.Invoke($null, @($WinRtTask))",
                    "    $netTask.Wait(-1) | Out-Null",
                    "    $netTask.Result",
                    "}",
                    "$engine = $null",
                    "if ([Windows.Globalization.Language]::IsWellFormed('zh-Hans-CN')) {",
                    "    $lang = New-Object Windows.Globalization.Language('zh-Hans-CN')",
                    "    $engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($lang)",
                    "}",
                    "if (-not $engine) {",
                    "    $engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()",
                    "}",
                    "if (-not $engine) { exit 1 }",
                    "$files = Get-ChildItem -Path $DirPath -Filter 'page_*.png' | Sort-Object Name",
                    "foreach ($f in $files) {",
                    "    $sf = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($f.FullName)) ([Windows.Storage.StorageFile])",
                    "    $stream = Await ($sf.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])",
                    "    $decoder = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])",
                    "    $bitmap = Await ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])",
                    "    $res = Await ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])",
                    "    $stream.Dispose()",
                    "    foreach ($line in $res.Lines) {",
                    "        Write-Output $line.Text",
                    "    }",
                    "    Write-Output ''",
                    "}"
            );
            Path scriptPath = tempDir.resolve("ocr.ps1");
            Files.writeString(scriptPath, psScript, StandardCharsets.US_ASCII);

            ProcessBuilder pb = new ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-File", scriptPath.toAbsolutePath().toString(),
                    tempDir.toAbsolutePath().toString()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            byte[] outBytes = process.getInputStream().readAllBytes();
            boolean finished = process.waitFor(90, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return "";
            }
            if (process.exitValue() != 0) {
                return "";
            }
            return new String(outBytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.debug("[DocumentParser] Windows Media OCR 调用异常: {}", e.getMessage());
            return "";
        }
    }

    /**
     * 跨平台回退：若系统安装了 tesseract CLI，则按页调用 tesseract 识别。
     */
    private String runTesseractOcr(List<Path> imagePaths) {
        StringBuilder sb = new StringBuilder();
        for (Path img : imagePaths) {
            try {
                ProcessBuilder pb = new ProcessBuilder(
                        "tesseract",
                        img.toAbsolutePath().toString(),
                        "stdout",
                        "-l", "chi_sim+eng"
                );
                pb.redirectErrorStream(false);
                Process process = pb.start();
                byte[] outBytes = process.getInputStream().readAllBytes();
                boolean finished = process.waitFor(30, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    break;
                }
                if (process.exitValue() == 0) {
                    sb.append(new String(outBytes, StandardCharsets.UTF_8)).append("\n\n");
                }
            } catch (Exception e) {
                // 未安装 tesseract 时直接跳过
                break;
            }
        }
        return sb.toString();
    }

    /**
     * 清理 OCR 文本中的中文字符间多余空格及常见偏旁拆分伪影。
     */
    static String normalizeOcrText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        // 合并常见偏旁被拆分的汉字
        text = text.replace("氵肖", "消")
                .replace("亻壬", "任")
                .replace("贝刂", "则")
                .replace("氵匚", "汇")
                .replace("衤卜", "补")
                .replace("钅肖", "销")
                .replace("氵也", "池")
                .replace("顶目经历", "项目经历")
                .replace("Java 与井发", "Java 与并发")
                .replace("Spring B00t", "Spring Boot")
                .replace("Z00keeper", "Zookeeper")
                .replace("CompIetabIeFuture", "CompletableFuture")
                .replace("@qq ℃ om", "@qq.com")
                .replace("@qq ． com", "@qq.com");

        // 去除连续汉字之间、汉字与中文标点之间的多余空格（循环执行两次以覆盖单字间隔）
        for (int i = 0; i < 2; i++) {
            text = text.replaceAll("(?<=[\\u4e00-\\u9fa5]) +(?=[\\u4e00-\\u9fa5])", "");
        }
        text = text.replaceAll("(?<=[\\u4e00-\\u9fa5]) +(?=[，。、：；！？（）《》“”‘’·])", "");
        text = text.replaceAll("(?<=[，。、：；！？（）《》“”‘’·]) +(?=[\\u4e00-\\u9fa5A-Za-z0-9])", "");
        return text.trim();
    }
}

