import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CircuitPdfOcrWeb {
    private static final Charset UTF_8 = StandardCharsets.UTF_8;
    private static final int DEFAULT_PORT = 8080;
    private static final int MAX_UPLOAD_BYTES = 80 * 1024 * 1024;
    private static final Pattern PDFINFO_PAGES = Pattern.compile("^Pages:\\s+(\\d+)\\s*$");
    private static final Pattern PDFINFO_SIZE = Pattern.compile("^Page\\s+(\\d+)\\s+size:\\s+([\\d.]+)\\s+x\\s+([\\d.]+)\\s+pts.*$");
    private static final Pattern PDFINFO_ROT = Pattern.compile("^Page\\s+(\\d+)\\s+rot:\\s+(\\d+)\\s*$");

    private final Path root;
    private final Path webRoot;
    private final Path jobsRoot;
    private final Path uploadsRoot;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, UploadedPdf> uploads = new ConcurrentHashMap<>();

    public CircuitPdfOcrWeb(Path root) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.webRoot = this.root.resolve("web");
        this.jobsRoot = Files.createDirectories(this.root.resolve("output").resolve("jobs"));
        this.uploadsRoot = Files.createDirectories(this.root.resolve("output").resolve("uploads"));
    }

    public static void main(String[] args) throws Exception {
        int port = parsePort(args);
        Path root = Paths.get("").toAbsolutePath().normalize();
        CircuitPdfOcrWeb app = new CircuitPdfOcrWeb(root);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", app::handleStatic);
        server.createContext("/api/inspect", app::handleInspect);
        server.createContext("/api/parse", app::handleParseUploaded);
        server.createContext("/api/upload", app::handleUpload);
        server.createContext("/api/jobs", app::handleJob);
        server.createContext("/api/tests", app::handleTests);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        System.out.println("Circuit PDF OCR Web is running:");
        System.out.println("http://127.0.0.1:" + port + "/");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            app.worker.shutdownNow();
            server.stop(0);
        }));

        new java.util.concurrent.CountDownLatch(1).await();
    }

    private static int parsePort(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for --port");
                }
                return Integer.parseInt(args[++i]);
            }
        }
        return DEFAULT_PORT;
    }

    private void handleStatic(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "Method Not Allowed");
            return;
        }

        String path = exchange.getRequestURI().getPath();
        if (path.equals("/")) {
            path = "/index.html";
        }
        Path file = webRoot.resolve(path.substring(1)).normalize();
        if (!file.startsWith(webRoot) || !Files.isRegularFile(file)) {
            sendText(exchange, 404, "Not Found");
            return;
        }

        String contentType = contentType(file);
        byte[] bytes = Files.readAllBytes(file);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void handleUpload(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("multipart/form-data")) {
            sendJson(exchange, 400, Map.of("error", "请使用 multipart/form-data 上传 PDF"));
            return;
        }

        byte[] requestBytes;
        try {
            requestBytes = readLimited(exchange.getRequestBody(), MAX_UPLOAD_BYTES);
        } catch (IOException e) {
            sendJson(exchange, 413, Map.of("error", e.getMessage()));
            return;
        }
        MultipartFile pdfFile;
        try {
            pdfFile = parsePdfPart(requestBytes, contentType);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
            return;
        }

        String jobId = newJobId();
        Path jobDir = Files.createDirectories(jobsRoot.resolve(jobId));
        Path pdfPath = jobDir.resolve(safePdfName(pdfFile.fileName));
        Files.write(pdfPath, pdfFile.content);

        Job job = new Job(jobId, pdfFile.fileName, jobDir, pdfPath);
        job.kind = "upload";
        job.title = "上传解析";
        job.pagesSpec = queryParam(exchange.getRequestURI(), "pages");
        jobs.put(jobId, job);
        worker.submit(() -> runJob(job));

        sendJson(exchange, 200, Map.of("jobId", jobId, "status", job.status));
    }

    private void handleInspect(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("multipart/form-data")) {
            sendJson(exchange, 400, Map.of("error", "请使用 multipart/form-data 上传 PDF"));
            return;
        }

        byte[] requestBytes;
        try {
            requestBytes = readLimited(exchange.getRequestBody(), MAX_UPLOAD_BYTES);
        } catch (IOException e) {
            sendJson(exchange, 413, Map.of("error", e.getMessage()));
            return;
        }

        MultipartFile pdfFile;
        try {
            pdfFile = parsePdfPart(requestBytes, contentType);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
            return;
        }

        String uploadId = "pdf-" + newJobId();
        Path uploadDir = Files.createDirectories(uploadsRoot.resolve(uploadId));
        Path pdfPath = uploadDir.resolve(safePdfName(pdfFile.fileName));
        Files.write(pdfPath, pdfFile.content);

        PdfSummary summary;
        try {
            summary = inspectPdf(pdfPath);
        } catch (Exception e) {
            sendJson(exchange, 500, Map.of("error", "PDF 页数读取失败: " + e.getMessage()));
            return;
        }

        UploadedPdf uploadedPdf = new UploadedPdf(uploadId, pdfFile.fileName, pdfPath, summary);
        uploads.put(uploadId, uploadedPdf);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("uploadId", uploadId);
        response.put("fileName", pdfFile.fileName);
        response.put("pageCount", summary.pageCount);
        response.put("pages", summary.pages);
        sendJson(exchange, 200, response);
    }

    private void handleParseUploaded(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        String uploadId = queryParam(exchange.getRequestURI(), "uploadId");
        if (uploadId == null || uploadId.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "缺少 uploadId，请先读取 PDF 页数"));
            return;
        }
        UploadedPdf uploadedPdf = uploads.get(uploadId);
        if (uploadedPdf == null || !Files.isRegularFile(uploadedPdf.pdfPath)) {
            sendJson(exchange, 404, Map.of("error", "上传 PDF 不存在或已失效，请重新读取页数"));
            return;
        }

        String pages = normalizePages(queryParam(exchange.getRequestURI(), "pages"), uploadedPdf.summary.pageCount);
        if (pages == null) {
            sendJson(exchange, 400, Map.of("error", "页码格式不正确，请输入例如 2 或 2,5,10-12"));
            return;
        }

        String jobId = newJobId();
        Path jobDir = Files.createDirectories(jobsRoot.resolve(jobId));
        Job job = new Job(jobId, uploadedPdf.fileName, jobDir, uploadedPdf.pdfPath);
        job.kind = "selected-pages";
        job.title = pages.isBlank() ? "全量页解析" : "指定页解析";
        job.pagesSpec = pages;
        jobs.put(jobId, job);
        worker.submit(() -> runJob(job));

        sendJson(exchange, 200, Map.of(
                "jobId", jobId,
                "status", job.status,
                "pages", pages.isBlank() ? "all" : pages
        ));
    }

    private void handleTests(HttpExchange exchange) throws IOException {
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 200, Map.of(
                    "tests", List.of(
                            testDefinition("environment", "环境检查", "检查 Java、Poppler、OCR 脚本和默认 PDF 是否可用。", "约 5 秒"),
                            testDefinition("page2", "样例页识别测试", "解析第 2 页，验证继电器、开关、熔断器盒等典型名称。", "约 20 秒"),
                            testDefinition("long", "长页切块测试", "解析第 10 页，验证超长图纸切块、多方向 OCR 与 ABS/EBS 名称识别。", "约 1-2 分钟"),
                            testDefinition("full", "全量解析测试", "解析整份 PDF，验证完整链路、输出数量和结果下载。", "约 7-9 分钟")
                    )
            ));
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        String mode = queryParam(exchange.getRequestURI(), "mode");
        if (mode == null || mode.isBlank()) {
            mode = "page2";
        }
        TestSpec spec = testSpec(mode);
        if (spec == null) {
            sendJson(exchange, 400, Map.of("error", "未知测试类型: " + mode));
            return;
        }

        String jobId = "test-" + newJobId();
        Path jobDir = Files.createDirectories(jobsRoot.resolve(jobId));
        Job job = new Job(jobId, spec.fileName, jobDir, findDefaultPdf());
        job.kind = "test";
        job.title = spec.title;
        job.testMode = spec.mode;
        job.pagesSpec = spec.pagesSpec;
        job.expectedNames = spec.expectedNames;
        jobs.put(jobId, job);
        if ("environment".equals(spec.mode)) {
            worker.submit(() -> runEnvironmentTest(job));
        } else {
            worker.submit(() -> runJob(job));
        }
        sendJson(exchange, 200, Map.of("jobId", jobId, "status", job.status, "title", job.title));
    }

    private void handleJob(HttpExchange exchange) throws IOException {
        URI uri = exchange.getRequestURI();
        String path = uri.getPath();
        String prefix = "/api/jobs/";
        if (!path.startsWith(prefix)) {
            sendJson(exchange, 404, Map.of("error", "Not Found"));
            return;
        }

        String rest = path.substring(prefix.length());
        boolean download = rest.endsWith("/download");
        String jobId = download ? rest.substring(0, rest.length() - "/download".length()) : rest;
        jobId = URLDecoder.decode(jobId, UTF_8);

        Job job = jobs.get(jobId);
        if (job == null) {
            sendJson(exchange, 404, Map.of("error", "任务不存在"));
            return;
        }

        if (download) {
            handleDownload(exchange, job);
            return;
        }
        sendJson(exchange, 200, jobSnapshot(job));
    }

    private void handleDownload(HttpExchange exchange, Job job) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "Method Not Allowed");
            return;
        }
        if (!Files.isRegularFile(job.resultFile)) {
            sendText(exchange, 404, "Result is not ready.");
            return;
        }

        byte[] bytes = Files.readAllBytes(job.resultFile);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/plain; charset=utf-8");
        headers.set("Content-Disposition", "attachment; filename=\"components-" + job.id + ".txt\"");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Map<String, Object> jobSnapshot(Job job) throws IOException {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("jobId", job.id);
        snapshot.put("kind", job.kind);
        snapshot.put("title", job.title);
        snapshot.put("testMode", job.testMode);
        snapshot.put("fileName", job.fileName);
        snapshot.put("status", job.status);
        snapshot.put("createdAt", job.createdAt);
        snapshot.put("startedAt", job.startedAt);
        snapshot.put("finishedAt", job.finishedAt);
        snapshot.put("message", job.message);
        snapshot.put("exitCode", job.exitCode);
        snapshot.put("componentCount", job.componentCount);
        snapshot.put("pagesSpec", job.pagesSpec);
        snapshot.put("expectedNames", job.expectedNames);
        snapshot.put("matchedExpected", job.matchedExpected);
        snapshot.put("expectedPassRate", job.expectedPassRate);
        snapshot.put("log", job.recentLog());
        if ("done".equals(job.status) && Files.isRegularFile(job.resultFile)) {
            snapshot.put("components", Files.readAllLines(job.resultFile, UTF_8));
            snapshot.put("downloadUrl", "/api/jobs/" + job.id + "/download");
        }
        return snapshot;
    }

    private void runJob(Job job) {
        job.status = "running";
        job.startedAt = now();
        job.message = "正在解析 PDF，A0 图纸 OCR 通常需要几分钟。";

        try {
            Path result = job.dir.resolve("components.txt");
            job.resultFile = result;
            List<String> command = List.of(
                    javaExecutable(),
                    "-Dfile.encoding=UTF-8",
                    "-cp", System.getProperty("java.class.path"),
                    "CircuitPdfOcr",
                    "--pdf", job.pdfPath.toString(),
                    "--out", result.toString()
            );
            if (job.pagesSpec != null && !job.pagesSpec.isBlank()) {
                command = new ArrayList<>(command);
                command.add("--pages");
                command.add(job.pagesSpec);
            }

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(root.toFile());
            Process process = builder.start();
            Thread stdout = streamLines(process.getInputStream(), job, false);
            Thread stderr = streamLines(process.getErrorStream(), job, true);
            int exit = process.waitFor();
            stdout.join();
            stderr.join();
            job.exitCode = exit;

            if (exit != 0) {
                job.status = "failed";
                job.message = "解析失败，请查看日志。";
                return;
            }

            if (Files.isRegularFile(result)) {
                List<String> components = Files.readAllLines(result, UTF_8).stream().filter(s -> !s.isBlank()).toList();
                job.componentCount = components.size();
                evaluateExpectedNames(job, components);
            }
            job.status = "done";
            job.message = "解析完成。";
        } catch (Exception e) {
            job.status = "failed";
            job.message = e.getMessage();
            job.addLog("ERROR: " + e);
        } finally {
            job.finishedAt = now();
        }
    }

    private void runEnvironmentTest(Job job) {
        job.status = "running";
        job.startedAt = now();
        job.message = "正在检查系统运行环境。";
        job.resultFile = job.dir.resolve("components.txt");
        try {
            List<String> report = new ArrayList<>();
            boolean javaOk = Files.isRegularFile(Paths.get(javaExecutable()));
            boolean pdfinfoOk = commandAvailable("pdfinfo");
            boolean pdftocairoOk = commandAvailable("pdftocairo");
            boolean scriptOk = Files.isRegularFile(root.resolve("win_ocr.ps1"));
            boolean defaultPdfOk = Files.isRegularFile(findDefaultPdf());
            report.add(resultLine(javaOk, "Java 运行环境", javaExecutable()));
            report.add(resultLine(pdfinfoOk, "pdfinfo 工具", "用于读取 PDF 页数、尺寸、旋转信息"));
            report.add(resultLine(pdftocairoOk, "pdftocairo 工具", "用于将 PDF 页面渲染为 PNG"));
            report.add(resultLine(scriptOk, "Windows OCR 脚本", root.resolve("win_ocr.ps1").toString()));
            report.add(resultLine(defaultPdfOk, "默认测试 PDF", defaultPdfOk ? findDefaultPdf().getFileName().toString() : "未找到"));

            for (String line : report) {
                job.addLog(line);
            }
            Files.write(job.resultFile, report, UTF_8);
            job.componentCount = report.size();
            job.status = report.stream().allMatch(s -> s.startsWith("通过")) ? "done" : "failed";
            job.message = "done".equals(job.status) ? "环境检查通过。" : "环境检查存在未通过项。";
            job.exitCode = "done".equals(job.status) ? 0 : 1;
        } catch (Exception e) {
            job.status = "failed";
            job.message = e.getMessage();
            job.addLog("ERROR: " + e);
        } finally {
            job.finishedAt = now();
        }
    }

    private static void evaluateExpectedNames(Job job, List<String> components) {
        if (job.expectedNames.isEmpty()) {
            job.matchedExpected = List.of();
            job.expectedPassRate = 0.0;
            return;
        }
        List<String> matched = job.expectedNames.stream().filter(components::contains).toList();
        job.matchedExpected = matched;
        job.expectedPassRate = matched.size() * 100.0 / job.expectedNames.size();
        job.addLog(String.format(Locale.ROOT, "Expected matches: %d/%d (%.1f%%)", matched.size(), job.expectedNames.size(), job.expectedPassRate));
    }

    private PdfSummary inspectPdf(Path pdf) throws Exception {
        List<String> command = List.of("pdfinfo", "-f", "1", "-l", "999", "-box", pdf.toString());
        List<String> lines = runSimpleCommand(command);
        PdfSummary summary = new PdfSummary();
        for (String line : lines) {
            Matcher pagesMatcher = PDFINFO_PAGES.matcher(line);
            Matcher sizeMatcher = PDFINFO_SIZE.matcher(line);
            Matcher rotMatcher = PDFINFO_ROT.matcher(line);
            if (pagesMatcher.matches()) {
                summary.pageCount = Integer.parseInt(pagesMatcher.group(1));
            } else if (sizeMatcher.matches()) {
                int page = Integer.parseInt(sizeMatcher.group(1));
                Map<String, Object> pageInfo = summary.pageMap.computeIfAbsent(page, ignored -> new LinkedHashMap<>());
                pageInfo.put("page", page);
                pageInfo.put("widthPts", sizeMatcher.group(2));
                pageInfo.put("heightPts", sizeMatcher.group(3));
            } else if (rotMatcher.matches()) {
                int page = Integer.parseInt(rotMatcher.group(1));
                Map<String, Object> pageInfo = summary.pageMap.computeIfAbsent(page, ignored -> new LinkedHashMap<>());
                pageInfo.put("page", page);
                pageInfo.put("rotation", Integer.parseInt(rotMatcher.group(2)));
            }
        }
        if (summary.pageCount <= 0) {
            throw new IOException("无法从 pdfinfo 输出中读取页数");
        }
        for (int i = 1; i <= summary.pageCount; i++) {
            Map<String, Object> pageInfo = summary.pageMap.getOrDefault(i, new LinkedHashMap<>());
            pageInfo.putIfAbsent("page", i);
            pageInfo.putIfAbsent("rotation", 0);
            summary.pages.add(pageInfo);
        }
        return summary;
    }

    private List<String> runSimpleCommand(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).directory(root.toFile()).start();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread outThread = copyStream(process.getInputStream(), stdout);
        Thread errThread = copyStream(process.getErrorStream(), stderr);
        int exit = process.waitFor();
        outThread.join();
        errThread.join();
        if (exit != 0) {
            throw new IOException(stderr.toString(Charset.defaultCharset()));
        }
        return stdout.toString(Charset.defaultCharset()).lines().toList();
    }

    private static Thread copyStream(InputStream input, ByteArrayOutputStream output) {
        Thread thread = new Thread(() -> {
            try (InputStream in = input) {
                in.transferTo(output);
            } catch (IOException ignored) {
                // Command failure is handled by exit code and stderr.
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String normalizePages(String pages, int pageCount) {
        if (pages == null || pages.isBlank() || "all".equalsIgnoreCase(pages.trim())) {
            return "";
        }
        String compact = pages.replaceAll("\\s+", "");
        if (!compact.matches("\\d+(-\\d+)?(,\\d+(-\\d+)?)*")) {
            return null;
        }
        for (String part : compact.split(",")) {
            String[] pair = part.split("-");
            int start = Integer.parseInt(pair[0]);
            int end = pair.length == 2 ? Integer.parseInt(pair[1]) : start;
            if (start < 1 || end < start || end > pageCount) {
                return null;
            }
        }
        return compact;
    }

    private Thread streamLines(InputStream input, Job job, boolean error) {
        Thread thread = new Thread(() -> {
            try (BufferedReaderUtf8 reader = new BufferedReaderUtf8(input)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isBlank()) {
                        job.addLog((error ? "ERR " : "") + line);
                        updateProgressFromLine(job, line);
                    }
                }
            } catch (IOException e) {
                job.addLog("日志读取失败: " + e.getMessage());
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private void updateProgressFromLine(Job job, String line) {
        if (line.startsWith("Page ")) {
            job.message = line;
        } else if (line.startsWith("Component names:")) {
            String value = line.substring("Component names:".length()).trim();
            try {
                job.componentCount = Integer.parseInt(value);
            } catch (NumberFormatException ignored) {
                // Keep the last known count.
            }
        } else if (line.startsWith("Output:")) {
            job.message = "正在整理识别结果。";
        }
    }

    private static String javaExecutable() {
        Path javaHome = Paths.get(System.getProperty("java.home"));
        Path java = javaHome.resolve("bin").resolve(isWindows() ? "java.exe" : "java");
        return Files.isRegularFile(java) ? java.toString() : "java";
    }

    private boolean commandAvailable(String command) {
        try {
            Process process = new ProcessBuilder(isWindows() ? "where.exe" : "which", command).start();
            return process.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private Path findDefaultPdf() throws IOException {
        try (var files = Files.list(root)) {
            return files
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf"))
                    .sorted()
                    .findFirst()
                    .orElseThrow(() -> new IOException("当前目录没有可用于测试的 PDF 文件"));
        }
    }

    private static Map<String, Object> testDefinition(String mode, String title, String description, String duration) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("mode", mode);
        item.put("title", title);
        item.put("description", description);
        item.put("duration", duration);
        return item;
    }

    private static TestSpec testSpec(String mode) {
        return switch (mode) {
            case "environment" -> new TestSpec(mode, "环境检查", "项目默认 PDF", "", List.of());
            case "page2" -> new TestSpec(mode, "样例页识别测试", "项目默认 PDF 第 2 页", "2", List.of(
                    "后雾灯继电器", "尿素管路加热继电器", "辅助功率继电器", "暖风继电器",
                    "空调压缩机继电器", "刮水继电器", "近光继电器", "喇叭继电器",
                    "远光继电器", "尾灯继电器", "驾驶室熔断器盒"
            ));
            case "long" -> new TestSpec(mode, "长页切块测试", "项目默认 PDF 第 10 页", "10", List.of(
                    "ABS传感器", "前ABS传感器", "后ABS传感器", "尿素品质传感器",
                    "前排气温度传感器", "后排气温度传感器", "反吹电磁阀",
                    "EBS前轴模块", "EBS驱动桥模块", "制动信号传输模块"
            ));
            case "full" -> new TestSpec(mode, "全量解析测试", "项目默认 PDF 全部页面", "", List.of(
                    "刮水继电器", "尿素管路加热继电器", "ABS传感器", "车身控制器",
                    "EBS前轴模块", "制动信号传输模块", "仪表板电线束与底盘电线束对接插接器"
            ));
            default -> null;
        };
    }

    private static String resultLine(boolean ok, String name, String detail) {
        return (ok ? "通过 - " : "未通过 - ") + name + "：" + detail;
    }

    private static String queryParam(URI uri, String name) {
        String query = uri.getRawQuery();
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            String key = eq >= 0 ? part.substring(0, eq) : part;
            if (URLDecoder.decode(key, UTF_8).equals(name)) {
                String value = eq >= 0 ? part.substring(eq + 1) : "";
                return URLDecoder.decode(value, UTF_8);
            }
        }
        return null;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    }

    private static byte[] readLimited(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("上传文件过大，当前限制为 " + (maxBytes / 1024 / 1024) + " MB");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static MultipartFile parsePdfPart(byte[] requestBytes, String contentType) {
        String boundary = boundaryFrom(contentType);
        byte[] marker = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int position = 0;
        while (true) {
            int partStart = indexOf(requestBytes, marker, position);
            if (partStart < 0) {
                break;
            }
            int headerStart = partStart + marker.length;
            if (headerStart + 2 < requestBytes.length && requestBytes[headerStart] == '-' && requestBytes[headerStart + 1] == '-') {
                break;
            }
            if (headerStart + 2 <= requestBytes.length && requestBytes[headerStart] == '\r' && requestBytes[headerStart + 1] == '\n') {
                headerStart += 2;
            }
            int headerEnd = indexOf(requestBytes, new byte[]{'\r', '\n', '\r', '\n'}, headerStart);
            if (headerEnd < 0) {
                throw new IllegalArgumentException("上传内容格式不完整");
            }

            String headers = new String(requestBytes, headerStart, headerEnd - headerStart, StandardCharsets.ISO_8859_1);
            int bodyStart = headerEnd + 4;
            int next = indexOf(requestBytes, marker, bodyStart);
            if (next < 0) {
                throw new IllegalArgumentException("上传内容缺少结束边界");
            }
            int bodyEnd = next;
            if (bodyEnd >= 2 && requestBytes[bodyEnd - 2] == '\r' && requestBytes[bodyEnd - 1] == '\n') {
                bodyEnd -= 2;
            }

            if (headers.toLowerCase(Locale.ROOT).contains("filename=")) {
                String fileName = extractFileName(headers);
                if (!fileName.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
                    throw new IllegalArgumentException("请上传 PDF 文件");
                }
                byte[] content = new byte[Math.max(0, bodyEnd - bodyStart)];
                System.arraycopy(requestBytes, bodyStart, content, 0, content.length);
                if (content.length == 0) {
                    throw new IllegalArgumentException("上传的 PDF 为空");
                }
                return new MultipartFile(fileName, content);
            }
            position = next + marker.length;
        }
        throw new IllegalArgumentException("没有找到名为 PDF 的上传文件");
    }

    private static String boundaryFrom(String contentType) {
        for (String part : contentType.split(";")) {
            String trimmed = part.trim();
            if (trimmed.toLowerCase(Locale.ROOT).startsWith("boundary=")) {
                String boundary = trimmed.substring("boundary=".length());
                if (boundary.startsWith("\"") && boundary.endsWith("\"") && boundary.length() >= 2) {
                    boundary = boundary.substring(1, boundary.length() - 1);
                }
                if (!boundary.isBlank()) {
                    return boundary;
                }
            }
        }
        throw new IllegalArgumentException("上传请求缺少 multipart boundary");
    }

    private static String extractFileName(String headers) {
        String lower = headers.toLowerCase(Locale.ROOT);
        int at = lower.indexOf("filename=");
        if (at < 0) {
            return "upload.pdf";
        }
        String rest = headers.substring(at + "filename=".length()).trim();
        if (rest.startsWith("\"")) {
            int end = rest.indexOf('"', 1);
            if (end > 1) {
                return decodeMultipartHeaderValue(rest.substring(1, end));
            }
        }
        int semi = rest.indexOf(';');
        return decodeMultipartHeaderValue(semi >= 0 ? rest.substring(0, semi).trim() : rest.trim());
    }

    private static String decodeMultipartHeaderValue(String value) {
        try {
            return new String(value.getBytes(StandardCharsets.ISO_8859_1), UTF_8);
        } catch (RuntimeException e) {
            return value;
        }
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static String safePdfName(String original) {
        String name = original == null || original.isBlank() ? "upload.pdf" : original;
        name = name.replaceAll("[\\\\/:*?\"<>|]+", "_").trim();
        if (!name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            name += ".pdf";
        }
        return name;
    }

    private static String newJobId() {
        String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        return time + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, Map<String, ?> body) throws IOException {
        byte[] bytes = toJson(body).getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String contentType(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".js")) return "application/javascript; charset=utf-8";
        return "application/octet-stream";
    }

    private static String toJson(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String s) {
            return "\"" + escapeJson(s) + "\"";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        if (value instanceof Map<?, ?> map) {
            StringBuilder json = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) json.append(',');
                first = false;
                json.append(toJson(String.valueOf(entry.getKey()))).append(':').append(toJson(entry.getValue()));
            }
            return json.append('}').toString();
        }
        if (value instanceof Iterable<?> iterable) {
            StringBuilder json = new StringBuilder("[");
            boolean first = true;
            for (Object item : iterable) {
                if (!first) json.append(',');
                first = false;
                json.append(toJson(item));
            }
            return json.append(']').toString();
        }
        return toJson(String.valueOf(value));
    }

    private static String escapeJson(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private record MultipartFile(String fileName, byte[] content) {
    }

    private record TestSpec(String mode, String title, String fileName, String pagesSpec, List<String> expectedNames) {
    }

    private record UploadedPdf(String id, String fileName, Path pdfPath, PdfSummary summary) {
    }

    private static final class PdfSummary {
        int pageCount;
        final Map<Integer, Map<String, Object>> pageMap = new LinkedHashMap<>();
        final List<Map<String, Object>> pages = new ArrayList<>();
    }

    private static final class Job {
        final String id;
        final String fileName;
        final Path dir;
        final Path pdfPath;
        volatile Path resultFile;
        volatile String kind = "upload";
        volatile String title = "上传解析";
        volatile String testMode = "";
        volatile String pagesSpec = "";
        volatile String status = "queued";
        volatile String createdAt = now();
        volatile String startedAt = "";
        volatile String finishedAt = "";
        volatile String message = "等待解析。";
        volatile int exitCode = -1;
        volatile int componentCount = 0;
        volatile double expectedPassRate = 0.0;
        volatile List<String> expectedNames = List.of();
        volatile List<String> matchedExpected = List.of();
        final List<String> log = Collections.synchronizedList(new ArrayList<>());

        Job(String id, String fileName, Path dir, Path pdfPath) {
            this.id = id;
            this.fileName = fileName;
            this.dir = dir;
            this.pdfPath = pdfPath;
        }

        void addLog(String line) {
            synchronized (log) {
                log.add(line);
                if (log.size() > 240) {
                    log.remove(0);
                }
            }
        }

        List<String> recentLog() {
            synchronized (log) {
                return new ArrayList<>(log);
            }
        }
    }

    private static final class BufferedReaderUtf8 implements AutoCloseable {
        private final java.io.BufferedReader reader;

        BufferedReaderUtf8(InputStream input) {
            this.reader = new java.io.BufferedReader(new java.io.InputStreamReader(input, UTF_8));
        }

        String readLine() throws IOException {
            return reader.readLine();
        }

        @Override
        public void close() throws IOException {
            reader.close();
        }
    }
}
