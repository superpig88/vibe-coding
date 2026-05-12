import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class CircuitPdfOcr {
    private static final int DEFAULT_DPI = 200;
    private static final int OCR_MAX_DIMENSION = 9_800;
    private static final int CHUNK_DIMENSION = 8_400;
    private static final int CHUNK_OVERLAP = 420;
    private static final Charset TOOL_CHARSET = Charset.defaultCharset();

    private static final Pattern PDFINFO_PAGES = Pattern.compile("^Pages:\\s+(\\d+)\\s*$");
    private static final Pattern PDFINFO_SIZE = Pattern.compile("^Page\\s+(\\d+)\\s+size:\\s+([\\d.]+)\\s+x\\s+([\\d.]+)\\s+pts.*$");
    private static final Pattern PDFINFO_ROT = Pattern.compile("^Page\\s+(\\d+)\\s+rot:\\s+(\\d+)\\s*$");
    private static final Pattern PAGE_RANGE = Pattern.compile("^(\\d+)(?:-(\\d+))?$");

    private static final List<String> COMPONENT_ENDINGS = List.of(
            "尿素管路加热继电器",
            "空调压缩机继电器",
            "辅助功率继电器",
            "后雾灯继电器",
            "近光继电器",
            "远光继电器",
            "尾灯继电器",
            "雾灯继电器",
            "喇叭继电器",
            "刮水继电器",
            "暖风继电器",
            "备用继电器",
            "传感器",
            "继电器",
            "电磁阀",
            "控制器",
            "插接器",
            "熔断器盒",
            "保险丝盒",
            "熔断器",
            "保险丝",
            "压缩机",
            "喇叭",
            "开关",
            "模块",
            "电机",
            "水泵",
            "油泵",
            "气泵",
            "泵",
            "灯",
            "阀",
            "盒",
            "总成"
    );

    private static final List<String> STOP_WORDS = List.of(
            "要求", "符合", "材料", "颜色", "标记", "代码", "日期", "零件号", "公司", "制造厂",
            "版本", "表面", "热处理", "标准化", "生产准备", "审核", "批准", "校对", "方法",
            "图纸", "文档", "供应", "样品", "三维", "电压降", "负载", "最大", "见表",
            "备注", "说明", "尺寸", "比例", "重量", "共", "张", "第", "页", "商用车", "开发院",
            "线号", "长度", "长废", "其中", "所有", "波纹管", "连接", "涟接", "测量",
            "孔位", "盲堵", "护套", "相应", "默认为", "提到", "剩余", "分布", "出线端",
            "匹配", "后防护", "特征编号", "观测方向"
    );

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        Path pdf = config.pdf != null ? config.pdf.toAbsolutePath().normalize() : findDefaultPdf(cwd);
        Path out = config.out != null ? config.out.toAbsolutePath().normalize() : cwd.resolve("output").resolve("components.txt");
        Path script = cwd.resolve("win_ocr.ps1");

        if (!Files.isRegularFile(pdf)) {
            throw new IllegalArgumentException("PDF not found: " + pdf);
        }
        if (!Files.isRegularFile(script)) {
            throw new IllegalArgumentException("OCR helper script not found: " + script);
        }
        if (config.dpi < 120) {
            System.out.println("Warning: DPI lower than 150 usually hurts small-text OCR accuracy.");
        }

        PdfDocumentInfo info = readPdfInfo(pdf);
        List<Integer> pages = config.pages.isEmpty()
                ? allPages(info.pages)
                : config.pages.stream().filter(p -> p >= 1 && p <= info.pages).sorted().distinct().collect(Collectors.toList());

        if (pages.isEmpty()) {
            throw new IllegalArgumentException("No valid pages selected.");
        }

        Files.createDirectories(out.getParent());
        Path workDir = Files.createDirectories(cwd.resolve("output").resolve("ocr_work"));

        System.out.println("PDF: " + pdf.getFileName());
        System.out.println("Pages in PDF: " + info.pages + ", selected: " + pages);
        System.out.println("DPI: " + config.dpi);

        LinkedHashSet<String> rawLines = new LinkedHashSet<>();
        LinkedHashSet<String> components = new LinkedHashSet<>();
        int renderedBlocks = 0;
        int ocrCalls = 0;

        for (int pageNumber : pages) {
            PageInfo page = info.page(pageNumber);
            if (page == null) {
                System.out.println("Skipping page " + pageNumber + ": metadata missing.");
                continue;
            }

            List<Crop> crops = makeCrops(page, config.dpi);
            List<Integer> rotations = rotationsFor(page, crops);
            System.out.println("Page " + pageNumber + ": " + page.renderWidth(config.dpi) + "x" + page.renderHeight(config.dpi)
                    + " px, chunks=" + crops.size() + ", rotations=" + rotations);

            int cropIndex = 0;
            for (Crop crop : crops) {
                Path image = renderCrop(pdf, pageNumber, crop, config.dpi, workDir, cropIndex++);
                renderedBlocks++;
                for (int rotation : rotations) {
                    Path imageForOcr = image;
                    if (rotation != 0) {
                        imageForOcr = rotateImage(image, rotation, workDir);
                    }
                    List<String> lines = runOcr(script, imageForOcr);
                    ocrCalls++;
                    for (String line : lines) {
                        String normalized = normalizeOcrText(line);
                        if (normalized.isBlank()) {
                            continue;
                        }
                        rawLines.add(normalized);
                        components.addAll(extractComponentNames(normalized));
                    }
                    if (rotation != 0) {
                        safeDelete(imageForOcr);
                    }
                }
                safeDelete(image);
            }
        }

        List<String> sortedComponents = components.stream()
                .filter(s -> s.length() >= 2)
                .sorted(componentComparator())
                .collect(Collectors.toList());

        Files.write(out, sortedComponents, StandardCharsets.UTF_8);
        Files.write(out.getParent().resolve("ocr_raw_lines.txt"), rawLines, StandardCharsets.UTF_8);

        System.out.println("Rendered blocks: " + renderedBlocks);
        System.out.println("OCR calls: " + ocrCalls);
        System.out.println("Raw OCR lines: " + rawLines.size());
        System.out.println("Component names: " + sortedComponents.size());
        System.out.println("Output: " + out);

        evaluateIfBaselineExists(cwd, sortedComponents);
    }

    private static Path findDefaultPdf(Path cwd) throws IOException {
        try (Stream<Path> files = Files.list(cwd)) {
            List<Path> pdfs = files
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf"))
                    .sorted()
                    .collect(Collectors.toList());
            if (pdfs.isEmpty()) {
                throw new IllegalArgumentException("No PDF file found in " + cwd);
            }
            if (pdfs.size() > 1) {
                throw new IllegalArgumentException("More than one PDF found. Use --pdf <path> to choose one: " + pdfs);
            }
            return pdfs.get(0);
        }
    }

    private static PdfDocumentInfo readPdfInfo(Path pdf) throws Exception {
        List<String> lines = runCommand(List.of("pdfinfo", "-f", "1", "-l", "999", "-box", pdf.toString()), TOOL_CHARSET).stdoutLines;
        PdfDocumentInfo info = new PdfDocumentInfo();
        for (String line : lines) {
            Matcher pagesMatcher = PDFINFO_PAGES.matcher(line);
            Matcher sizeMatcher = PDFINFO_SIZE.matcher(line);
            Matcher rotMatcher = PDFINFO_ROT.matcher(line);
            if (pagesMatcher.matches()) {
                info.pages = Integer.parseInt(pagesMatcher.group(1));
            } else if (sizeMatcher.matches()) {
                int page = Integer.parseInt(sizeMatcher.group(1));
                PageInfo pageInfo = info.pagesByNumber.computeIfAbsent(page, PageInfo::new);
                pageInfo.widthPts = Double.parseDouble(sizeMatcher.group(2));
                pageInfo.heightPts = Double.parseDouble(sizeMatcher.group(3));
            } else if (rotMatcher.matches()) {
                int page = Integer.parseInt(rotMatcher.group(1));
                PageInfo pageInfo = info.pagesByNumber.computeIfAbsent(page, PageInfo::new);
                pageInfo.rotation = Integer.parseInt(rotMatcher.group(2));
            }
        }
        if (info.pages <= 0) {
            throw new IllegalStateException("Could not read page count from pdfinfo.");
        }
        return info;
    }

    private static List<Integer> allPages(int pageCount) {
        List<Integer> pages = new ArrayList<>();
        for (int i = 1; i <= pageCount; i++) {
            pages.add(i);
        }
        return pages;
    }

    private static List<Crop> makeCrops(PageInfo page, int dpi) {
        int width = page.renderWidth(dpi);
        int height = page.renderHeight(dpi);
        if (width <= OCR_MAX_DIMENSION && height <= OCR_MAX_DIMENSION) {
            return List.of(new Crop(0, 0, width, height));
        }

        List<Integer> xs = startsFor(width);
        List<Integer> ys = startsFor(height);
        List<Crop> crops = new ArrayList<>();
        for (int y : ys) {
            for (int x : xs) {
                crops.add(new Crop(x, y, Math.min(CHUNK_DIMENSION, width - x), Math.min(CHUNK_DIMENSION, height - y)));
            }
        }
        return crops;
    }

    private static List<Integer> startsFor(int dimension) {
        if (dimension <= OCR_MAX_DIMENSION) {
            return List.of(0);
        }
        List<Integer> starts = new ArrayList<>();
        int start = 0;
        while (start < dimension) {
            starts.add(start);
            int end = Math.min(dimension, start + CHUNK_DIMENSION);
            if (end >= dimension) {
                break;
            }
            start = Math.max(0, end - CHUNK_OVERLAP);
        }
        return starts;
    }

    private static List<Integer> rotationsFor(PageInfo page, List<Crop> crops) {
        boolean longOrRotated = page.rotation != 0 || crops.size() > 1;
        if (longOrRotated) {
            return List.of(0, 90, 270);
        }
        return List.of(0, 90);
    }

    private static Path renderCrop(Path pdf, int pageNumber, Crop crop, int dpi, Path workDir, int cropIndex) throws Exception {
        String prefix = workDir.resolve("page_" + pageNumber + "_crop_" + cropIndex).toString();
        List<String> command = new ArrayList<>(List.of(
                "pdftocairo", "-png", "-singlefile", "-r", String.valueOf(dpi),
                "-f", String.valueOf(pageNumber), "-l", String.valueOf(pageNumber)
        ));
        if (crop.x != 0 || crop.y != 0 || crop.width > 0 || crop.height > 0) {
            command.add("-x");
            command.add(String.valueOf(crop.x));
            command.add("-y");
            command.add(String.valueOf(crop.y));
            command.add("-W");
            command.add(String.valueOf(crop.width));
            command.add("-H");
            command.add(String.valueOf(crop.height));
        }
        command.add(pdf.toString());
        command.add(prefix);
        runCommand(command, TOOL_CHARSET);
        Path image = Paths.get(prefix + ".png");
        if (!Files.isRegularFile(image) || Files.size(image) == 0) {
            throw new IOException("Failed to render image: " + image);
        }
        return image;
    }

    private static Path rotateImage(Path source, int degrees, Path workDir) throws IOException {
        BufferedImage input = ImageIO.read(source.toFile());
        if (input == null) {
            throw new IOException("Unable to read image: " + source);
        }

        int normalized = ((degrees % 360) + 360) % 360;
        int width = input.getWidth();
        int height = input.getHeight();
        int outWidth = normalized == 90 || normalized == 270 ? height : width;
        int outHeight = normalized == 90 || normalized == 270 ? width : height;
        BufferedImage output = new BufferedImage(outWidth, outHeight, BufferedImage.TYPE_INT_RGB);

        Graphics2D g = output.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, outWidth, outHeight);
            if (normalized == 90) {
                g.translate(outWidth, 0);
                g.rotate(Math.toRadians(90));
            } else if (normalized == 180) {
                g.translate(outWidth, outHeight);
                g.rotate(Math.toRadians(180));
            } else if (normalized == 270) {
                g.translate(0, outHeight);
                g.rotate(Math.toRadians(270));
            }
            g.drawImage(input, 0, 0, null);
        } finally {
            g.dispose();
        }

        String base = source.getFileName().toString().replaceFirst("\\.png$", "");
        Path rotated = workDir.resolve(base + "_rot" + normalized + ".png");
        ImageIO.write(output, "png", rotated.toFile());
        return rotated;
    }

    private static List<String> runOcr(Path script, Path image) throws Exception {
        return runCommand(List.of(
                "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                "-File", script.toString(),
                "-ImagePath", image.toString()
        ), StandardCharsets.UTF_8).stdoutLines;
    }

    private static CommandResult runCommand(List<String> command, Charset stdoutCharset) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command);
        Process process = builder.start();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread outThread = pump(process.getInputStream(), stdout);
        Thread errThread = pump(process.getErrorStream(), stderr);
        int exit = process.waitFor();
        outThread.join();
        errThread.join();

        String out = stdout.toString(stdoutCharset);
        String err = stderr.toString(stdoutCharset);
        if (exit != 0) {
            throw new IOException("Command failed (" + exit + "): " + String.join(" ", command) + System.lineSeparator() + err);
        }
        return new CommandResult(out.lines().collect(Collectors.toList()), err);
    }

    private static Thread pump(InputStream input, ByteArrayOutputStream output) {
        Thread thread = new Thread(() -> {
            try (InputStream in = input) {
                in.transferTo(output);
            } catch (IOException ignored) {
                // The parent process handles command failure reporting.
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String normalizeOcrText(String text) {
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC);
        s = s.replace('\u00a0', ' ');
        s = s.replaceAll("\\s+", " ").trim();
        s = s.replaceAll("(?<=[\\p{IsHan}])\\s+(?=[\\p{IsHan}])", "");
        s = s.replaceAll("(?<=[A-Za-z0-9])\\s+(?=[A-Za-z0-9])", "");
        s = s.replaceAll("组\\s*电\\s*器|维\\s*电\\s*器|继\\s*申\\s*器|继\\s*甩\\s*器|组\\s*申\\s*器|维\\s*申\\s*器|继\\s*屯\\s*器|继\\s*田\\s*器", "继电器");
        s = s.replace("感嚣", "感器").replace("傅感器", "传感器").replace("侍感器", "传感器");
        s = s.replace("压缩机", "压缩机").replace("厑缩机", "压缩机").replace("庄缩机", "压缩机");
        s = s.replace("熔断嚣", "熔断器").replace("断嚣", "断器");
        s = s.replace("开尖", "开关").replace("升关", "开关").replace("阀门", "阀");
        s = s.replace("嗽叭", "喇叭").replace("插接亻", "插接器");
        s = s.replace("驾驶断器盒", "驾驶室熔断器盒").replace("驾驶室断器盒", "驾驶室熔断器盒");
        s = s.replace("A日S", "ABS").replace("E日S", "EBS").replace("日S", "ABS").replace("訓BS", "ABS");
        return s;
    }

    private static List<String> extractComponentNames(String normalizedLine) {
        String compact = normalizedLine.replaceAll("\\s+", "");
        compact = normalizeCompactText(compact);
        if (compact.length() < 2 || looksLikePureCode(compact)) {
            return List.of();
        }

        List<KeywordMatch> matches = new ArrayList<>();
        for (String ending : COMPONENT_ENDINGS) {
            int from = 0;
            while (from < compact.length()) {
                int index = compact.indexOf(ending, from);
                if (index < 0) {
                    break;
                }
                matches.add(new KeywordMatch(index, index + ending.length(), ending));
                from = index + Math.max(1, ending.length());
            }
        }
        matches.sort(Comparator.comparingInt((KeywordMatch m) -> m.end)
                .thenComparing((KeywordMatch m) -> -m.ending.length()));
        matches = removeContainedMatches(matches);

        LinkedHashSet<String> names = new LinkedHashSet<>();
        int previousEnd = 0;
        for (KeywordMatch match : matches) {
            int start = Math.max(previousEnd, nearestBoundary(compact, match.start) + 1);
            String candidate = compact.substring(start, match.end);
            candidate = cleanCandidate(candidate);
            if (isGoodCandidate(candidate)) {
                names.add(candidate);
            }
            previousEnd = Math.max(previousEnd, match.end);
        }

        return new ArrayList<>(names);
    }

    private static String normalizeCompactText(String compact) {
        String s = compact;
        s = s.replaceAll("组电器|维电器|继申器|继甩器|组申器|维申器|继屯器|继田器", "继电器");
        s = s.replace("能传感器继电器", "智能传感器继电器");
        s = s.replace("尿素管路加热组电器", "尿素管路加热继电器");
        s = s.replace("空调厑缩机继电器", "空调压缩机继电器");
        s = s.replace("空调庄缩机继电器", "空调压缩机继电器");
        s = s.replace("叹叭继电器", "喇叭继电器").replace("嗽叭继电器", "喇叭继电器");
        s = s.replace("一屑备用继电器", "备用继电器").replace("一层备用继电器", "备用继电器");
        s = s.replace("融断器", "熔断器");
        s = s.replace("升关", "开关").replace("驾驶断器盒", "驾驶室熔断器盒").replace("驾驶室断器盒", "驾驶室熔断器盒");
        s = s.replace("A日S", "ABS").replace("E日S", "EBS").replace("日S", "ABS").replace("訓BS", "ABS");
        s = s.replace("BS控制器", "ABS控制器").replace("A控制器", "ABS控制器");
        s = s.replace("能传感器", "智能传感器").replace("智智能传感器", "智能传感器");
        s = s.replace("产压传感器", "气压传感器").replace("搭气压传感器", "气压传感器");
        s = s.replace("前排温传感器", "前排气温度传感器").replace("前排气度传感器", "前排气温度传感器");
        s = s.replace("加速产传感器", "加速踏板传感器").replace("加速废传感器", "加速踏板传感器");
        s = s.replace("后A传感器", "后ABS传感器").replace("前A传感器", "前ABS传感器");
        s = s.replace("反电磁阀", "反吹电磁阀");
        s = s.replace("光控制开关", "灯光控制开关").replace("光旋钮开关", "灯光旋钮开关").replace("光调整开关", "灯光调整开关");
        s = s.replace("灯光蕊翎开关", "灯光旋钮开关").replace("光蕊翎开关", "灯光旋钮开关");
        s = s.replace("危警报开关", "危险警报开关").replace("喇转挟开关", "喇叭转换开关").replace("喇贝转换开关", "喇叭转换开关");
        s = s.replace("喇开关", "喇叭开关");
        s = s.replace("多态开关", "多状态开关").replace("多功能方白盘开关", "多功能方向盘开关");
        s = s.replace("身控制器", "车身控制器").replace("制动信口传输模块", "制动信号传输模块");
        s = s.replace("刮林电机", "刮水电机").replace("氵由", "油");
        s = s.replace("船片式熔断器", "片式熔断器").replace("仪表柩", "仪表板").replace("地盘", "底盘");
        s = s.replace("车车身控制器", "车身控制器");
        s = s.replace("单腔油目一无电一油泵", "单腔油箱一无电动油泵");
        return s;
    }

    private static List<KeywordMatch> removeContainedMatches(List<KeywordMatch> matches) {
        List<KeywordMatch> filtered = new ArrayList<>();
        for (KeywordMatch match : matches) {
            boolean containedInLongerMatch = false;
            for (KeywordMatch other : matches) {
                if (other == match) {
                    continue;
                }
                boolean contains = other.start <= match.start && other.end >= match.end;
                boolean meaningfullyLonger = (other.end - other.start) > (match.end - match.start);
                if (contains && meaningfullyLonger) {
                    containedInLongerMatch = true;
                    break;
                }
            }
            if (!containedInLongerMatch) {
                filtered.add(match);
            }
        }
        return filtered;
    }

    private static int nearestBoundary(String text, int beforeIndex) {
        int boundary = -1;
        for (int i = beforeIndex - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (isBoundary(c)) {
                return i;
            }
            if (i < beforeIndex - 24) {
                boundary = i;
                break;
            }
        }
        return boundary;
    }

    private static boolean isBoundary(char c) {
        return "，,。.;；:：/\\|[]{}()（）<>《》【】、=-_+*~!！?？".indexOf(c) >= 0;
    }

    private static String cleanCandidate(String candidate) {
        String s = candidate;
        s = s.replaceAll("^[A-Za-z]{1,4}\\d{1,4}[A-Za-z]?+", "");
        s = s.replaceAll("^\\d{1,4}[A-Za-z]?+", "");
        s = s.replaceAll("^[一丨丿冫刂月门口囗匚\\[\\]()（）\\-—_、。·.:：;；,，+]+", "");
        s = s.replaceAll("^(号|位|置|线|图|本|式样|主|副|左|右)+", "");
        s = s.replaceAll("(式样图|原理图|位置图|布置图|示意图)$", "");
        s = s.replaceAll("(一月|一丿|丿|刂|月)\\d*$", "");
        s = s.replaceAll("[A-Za-z0-9_\\-]+$", "");
        if (!s.startsWith("ABS") && !s.startsWith("EBS")) {
            s = s.replaceAll("^[A-Za-z0-9_\\-]+", "");
        }
        if (!s.startsWith("ABS") && !s.startsWith("EBS")) {
            s = s.replaceAll("^[^\\p{IsHan}]+", "");
        }
        s = s.replace("智智能传感器", "智能传感器");
        s = s.replace("车车身控制器", "车身控制器").replace("船片式熔断器", "片式熔断器");
        if ((s.contains("点烟器") || s.contains("点器")) && s.contains("照明灯")) {
            s = "点烟器照明灯";
        }
        if (s.startsWith("光控制开关")) {
            s = "灯" + s;
        }
        if (s.startsWith("光") && s.endsWith("开关")) {
            s = "灯" + s;
        }
        if (s.startsWith("腔油一有电动油泵")) {
            s = "单腔油箱一有电动油泵";
        }
        if (s.startsWith("表板电线束")) {
            s = "仪" + s;
        }
        if (s.startsWith("灯灯光")) {
            s = s.substring(1);
        }
        return s.trim();
    }

    private static boolean isGoodCandidate(String candidate) {
        if (candidate == null || candidate.length() < 2 || candidate.length() > 20) {
            return false;
        }
        if (!candidate.matches(".*\\p{IsHan}.*")) {
            return false;
        }
        if (candidate.matches(".*(\\d{6,}|GB|JB|QC|CA\\d+|\\d+V|\\d+A|\\d+mm).*")) {
            return false;
        }
        if (STOP_WORDS.stream().anyMatch(candidate::contains)) {
            return false;
        }
        if (candidate.contains("轩") || candidate.contains("翡") || candidate.contains("蛆")) {
            return false;
        }
        if (candidate.contains("凵") || (candidate.contains("钥") && !candidate.contains("点火"))) {
            return false;
        }
        if (candidate.matches("^[左右上下前后]?灯$") || candidate.equals("盒") || candidate.equals("泵") || candidate.equals("阀")) {
            return false;
        }
        if (Set.of("远灯", "近灯", "器盒").contains(candidate)) {
            return false;
        }
        if (Set.of("成插接器", "接插接器").contains(candidate)) {
            return false;
        }
        if (Set.of("束对接插接器").contains(candidate)) {
            return false;
        }
        if (candidate.endsWith("阀") && candidate.length() <= 2) {
            return false;
        }
        if (candidate.endsWith("盒")
                && !(candidate.contains("熔断器") || candidate.contains("保险丝") || candidate.contains("接线") || candidate.contains("继电器"))) {
            return false;
        }
        if (Set.of("继电器", "传感器", "开关", "模块", "控制器", "电机", "总成", "压缩机", "喇叭").contains(candidate)) {
            return false;
        }
        return COMPONENT_ENDINGS.stream().anyMatch(candidate::endsWith);
    }

    private static boolean looksLikePureCode(String text) {
        return text.matches("^[A-Za-z0-9_\\-./]+$") || text.matches("^\\d{4,}$");
    }

    private static Comparator<String> componentComparator() {
        return Comparator
                .comparingInt((String s) -> groupOrder(s))
                .thenComparingInt(String::length)
                .thenComparing(Comparator.naturalOrder());
    }

    private static int groupOrder(String name) {
        if (name.endsWith("继电器")) return 1;
        if (name.endsWith("传感器")) return 2;
        if (name.endsWith("开关")) return 3;
        if (name.endsWith("阀")) return 4;
        if (name.endsWith("灯")) return 5;
        if (name.endsWith("盒")) return 6;
        return 9;
    }

    private static void evaluateIfBaselineExists(Path cwd, List<String> components) throws IOException {
        List<Path> candidates = List.of(
                cwd.resolve("baseline_components.txt"),
                cwd.resolve("expected_components.txt"),
                cwd.resolve("output").resolve("baseline_components.txt")
        );
        Path baseline = candidates.stream().filter(Files::isRegularFile).findFirst().orElse(null);
        if (baseline == null) {
            return;
        }

        Set<String> expected = Files.readAllLines(baseline, StandardCharsets.UTF_8).stream()
                .map(CircuitPdfOcr::normalizeOcrText)
                .map(s -> s.replaceAll("\\s+", ""))
                .filter(s -> !s.isBlank())
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> actual = components.stream().collect(Collectors.toCollection(TreeSet::new));
        Set<String> hits = new HashSet<>(expected);
        hits.retainAll(actual);

        double recall = expected.isEmpty() ? 0.0 : hits.size() * 100.0 / expected.size();
        double precision = actual.isEmpty() ? 0.0 : hits.size() * 100.0 / actual.size();
        System.out.printf(Locale.ROOT, "Baseline: %s%n", baseline);
        System.out.printf(Locale.ROOT, "Recall: %.1f%% (%d/%d)%n", recall, hits.size(), expected.size());
        System.out.printf(Locale.ROOT, "Precision vs baseline: %.1f%% (%d/%d)%n", precision, hits.size(), actual.size());
    }

    private static void safeDelete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Temporary OCR files can be removed manually if Windows keeps a handle briefly.
        }
    }

    private record CommandResult(List<String> stdoutLines, String stderr) {
    }

    private record Crop(int x, int y, int width, int height) {
    }

    private record KeywordMatch(int start, int end, String ending) {
    }

    private static final class PdfDocumentInfo {
        int pages;
        final Map<Integer, PageInfo> pagesByNumber = new HashMap<>();

        PageInfo page(int number) {
            return pagesByNumber.get(number);
        }
    }

    private static final class PageInfo {
        final int number;
        double widthPts;
        double heightPts;
        int rotation;

        PageInfo(int number) {
            this.number = number;
        }

        int renderWidth(int dpi) {
            double width = widthPts * dpi / 72.0;
            double height = heightPts * dpi / 72.0;
            return (rotation == 90 || rotation == 270) ? (int) Math.ceil(height) : (int) Math.ceil(width);
        }

        int renderHeight(int dpi) {
            double width = widthPts * dpi / 72.0;
            double height = heightPts * dpi / 72.0;
            return (rotation == 90 || rotation == 270) ? (int) Math.ceil(width) : (int) Math.ceil(height);
        }
    }

    private static final class Config {
        Path pdf;
        Path out;
        int dpi = DEFAULT_DPI;
        List<Integer> pages = new ArrayList<>();

        static Config parse(String[] args) {
            Config config = new Config();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--pdf" -> config.pdf = Paths.get(requiredValue(args, ++i, arg));
                    case "--out" -> config.out = Paths.get(requiredValue(args, ++i, arg));
                    case "--dpi" -> config.dpi = Integer.parseInt(requiredValue(args, ++i, arg));
                    case "--pages" -> config.pages = parsePages(requiredValue(args, ++i, arg));
                    case "-h", "--help" -> {
                        printHelpAndExit();
                    }
                    default -> throw new IllegalArgumentException("Unknown argument: " + arg);
                }
            }
            return config;
        }

        private static String requiredValue(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException("Missing value for " + option);
            }
            return args[index];
        }

        private static List<Integer> parsePages(String pagesSpec) {
            LinkedHashSet<Integer> pages = new LinkedHashSet<>();
            for (String part : pagesSpec.split(",")) {
                String trimmed = part.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                Matcher matcher = PAGE_RANGE.matcher(trimmed);
                if (!matcher.matches()) {
                    throw new IllegalArgumentException("Invalid page range: " + trimmed);
                }
                int start = Integer.parseInt(matcher.group(1));
                int end = matcher.group(2) == null ? start : Integer.parseInt(matcher.group(2));
                if (end < start) {
                    throw new IllegalArgumentException("Invalid descending page range: " + trimmed);
                }
                for (int page = start; page <= end; page++) {
                    pages.add(page);
                }
            }
            return new ArrayList<>(pages);
        }

        private static void printHelpAndExit() {
            System.out.println("Usage: javac -encoding UTF-8 CircuitPdfOcr.java");
            System.out.println("       java CircuitPdfOcr [--pdf file.pdf] [--out output/components.txt] [--dpi 200] [--pages 2,10-12]");
            System.exit(0);
        }
    }
}
