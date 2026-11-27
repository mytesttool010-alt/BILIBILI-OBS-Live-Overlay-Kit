package com.obs.overlay.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * PK 动画素材（Lottie JSON / GIF / PNG 序列帧）自动扫描服务。
 *
 * <p>扫描顺序与 {@code WebConfig} 的 {@code /assets/**} 热加载优先级保持一致：
 * <ol>
 *   <li>{@code ./assets/pk}</li>
 *   <li>{@code ./src/main/resources/static/assets/pk}</li>
 *   <li>{@code ./target/classes/static/assets/pk}</li>
 * </ol>
 *
 * <p>支持自动识别：
 * <ul>
 *   <li>Lottie 矢量文件：{@code state-1.json}～{@code state-5.json} 及任意 {@code .json} 文件。</li>
 *   <li>分状态序列帧目录：{@code assets/pk/state-1/*.png}～{@code state-5/*.png}（按数字自然排序）。</li>
 *   <li>根目录散落序列帧与 GIF：如 {@code state1_00000.png} 或 {@code 合成 1_00000.png}，自动按前缀分组并自然排序、逐段 URL 编码。</li>
 * </ul>
 */
@Service
public class PkAssetScannerService {

    private static final Logger log = LoggerFactory.getLogger(PkAssetScannerService.class);

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(".png", ".jpg", ".jpeg", ".webp", ".gif");
    private static final Set<String> SEQUENCE_EXTENSIONS = Set.of(".png", ".jpg", ".jpeg", ".webp");
    private static final Pattern STATE_NUMBER_PATTERN = Pattern.compile("^(?:state[-_ ]?|s)?([1-5])$", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATE_PREFIX_PATTERN = Pattern.compile("^(?:state[-_ ]?|s)([1-5])(?:$|[-_ ].*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAILING_FRAME_NUM_PATTERN = Pattern.compile("^(.*?)(?:[-_ ]*)(\\d+)$");
    private static final Pattern NATURAL_TOKEN_PATTERN = Pattern.compile("(\\d+|\\D+)");

    private final List<Path> candidateRoots;

    @Autowired
    public PkAssetScannerService() {
        this(List.of(
                Path.of("assets", "pk"),
                Path.of("src", "main", "resources", "static", "assets", "pk"),
                Path.of("target", "classes", "static", "assets", "pk")
        ));
    }

    public PkAssetScannerService(List<Path> candidateRoots) {
        this.candidateRoots = candidateRoots == null ? List.of() : List.copyOf(candidateRoots);
    }

    /** 实时扫描 PK 素材目录并返回 Lottie 列表、序列帧分组、推荐状态映射与诊断告警。 */
    public Map<String, Object> scan() {
        List<Path> activeRoots = resolveExistingRoots();

        // 按优先级去重：相对路径（统一用 '/'）先扫描到的目录胜出
        Map<String, Path> rootFilesByRel = new LinkedHashMap<>();
        Map<String, Map<String, Path>> subDirFiles = new LinkedHashMap<>();

        for (Path root : activeRoots) {
            scanSingleRoot(root, rootFilesByRel, subDirFiles);
        }

        List<Map<String, Object>> lottieFiles = new ArrayList<>();
        Map<String, String> suggestedLottieUrls = new LinkedHashMap<>();
        List<String> strayJsFiles = new ArrayList<>();

        List<Map<String, Object>> frameGroups = new ArrayList<>();
        Map<String, Object> suggestedFrameSources = new LinkedHashMap<>();

        // 1. 扫描根目录文件（JSON / GIF / 散落 PNG 序列帧 / 非标准 JS 提示）
        List<String> rootImageNames = new ArrayList<>();
        List<String> sortedRootNames = new ArrayList<>(rootFilesByRel.keySet());
        sortedRootNames.sort(PkAssetScannerService::compareNatural);

        for (String fileName : sortedRootNames) {
            String lower = fileName.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".json")) {
                String url = buildAssetUrl(fileName);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", fileName);
                item.put("relativePath", fileName);
                item.put("url", url);
                lottieFiles.add(item);

                Integer stateNum = extractStateNumber(stripExtension(fileName));
                if (stateNum != null) {
                    suggestedLottieUrls.putIfAbsent(String.valueOf(stateNum), url);
                }
            } else if (lower.endsWith(".js")) {
                strayJsFiles.add(fileName);
            } else if (hasExtension(lower, IMAGE_EXTENSIONS)) {
                rootImageNames.add(fileName);
            }
        }

        // 2. 扫描一级子目录（支持 state-1/*.png ~ state-5/*.png 以及自定义目录与 lottie 子目录）
        List<String> sortedSubDirs = new ArrayList<>(subDirFiles.keySet());
        sortedSubDirs.sort(PkAssetScannerService::compareNatural);

        for (String dirName : sortedSubDirs) {
            Map<String, Path> entries = subDirFiles.get(dirName);
            List<String> entryNames = new ArrayList<>(entries.keySet());
            entryNames.sort(PkAssetScannerService::compareNatural);

            List<String> dirFrames = new ArrayList<>();
            for (String entryName : entryNames) {
                String lower = entryName.toLowerCase(Locale.ROOT);
                String relPath = dirName + "/" + entryName;
                if (lower.endsWith(".json")) {
                    String url = buildAssetUrl(dirName, entryName);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", relPath);
                    item.put("relativePath", relPath);
                    item.put("url", url);
                    lottieFiles.add(item);

                    Integer stateNum = extractStateNumber(stripExtension(entryName));
                    if (stateNum == null) {
                        stateNum = extractStateNumber(dirName);
                    }
                    if (stateNum != null) {
                        suggestedLottieUrls.putIfAbsent(String.valueOf(stateNum), url);
                    }
                } else if (hasExtension(lower, IMAGE_EXTENSIONS)) {
                    dirFrames.add(buildAssetUrl(dirName, entryName));
                }
            }

            if (!dirFrames.isEmpty()) {
                Map<String, Object> group = buildFrameGroup(
                        "dir:" + dirName,
                        dirName + "/ (" + dirFrames.size() + " 帧)",
                        "directory",
                        dirFrames
                );
                frameGroups.add(group);

                Integer stateNum = extractStateNumber(dirName);
                if (stateNum != null) {
                    suggestedFrameSources.put(String.valueOf(stateNum), dirFrames);
                }
            }
        }

        // 3. 扫描根目录散落图片：区分单张 GIF 与 PNG/JPG/WebP 序列帧自动分组
        Map<String, List<String>> rootSequenceBuckets = new LinkedHashMap<>();
        for (String imageName : rootImageNames) {
            String lower = imageName.toLowerCase(Locale.ROOT);
            String stem = stripExtension(imageName);
            if (lower.endsWith(".gif")) {
                String url = buildAssetUrl(imageName);
                Map<String, Object> group = buildFrameGroup(
                        "gif:" + imageName,
                        imageName + " (GIF)",
                        "gif",
                        List.of(url)
                );
                frameGroups.add(group);

                Integer stateNum = extractStateNumber(stem);
                if (stateNum != null) {
                    suggestedFrameSources.putIfAbsent(String.valueOf(stateNum), url);
                }
            } else if (hasExtension(lower, SEQUENCE_EXTENSIONS)) {
                String prefix = extractSequencePrefix(stem);
                rootSequenceBuckets.computeIfAbsent(prefix, ignored -> new ArrayList<>()).add(imageName);
            }
        }

        List<List<String>> unmappedRootSequences = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : rootSequenceBuckets.entrySet()) {
            String prefix = entry.getKey();
            List<String> files = entry.getValue();
            files.sort(PkAssetScannerService::compareNatural);

            List<String> urls = new ArrayList<>(files.size());
            for (String fileName : files) {
                urls.add(buildAssetUrl(fileName));
            }
            String displayName = prefix.isEmpty() ? "根目录序列" : prefix;
            Map<String, Object> group = buildFrameGroup(
                    "seq:" + displayName,
                    displayName + " (" + urls.size() + " 帧)",
                    "sequence",
                    urls
            );
            frameGroups.add(group);

            Integer stateNum = extractStateNumber(prefix);
            if (stateNum == null) {
                stateNum = extractStatePrefixNumber(prefix);
            }
            if (stateNum != null) {
                suggestedFrameSources.putIfAbsent(String.valueOf(stateNum), urls);
            } else {
                unmappedRootSequences.add(urls);
            }
        }

        // 若未按 state-1~5 分组，但根目录检测到了统一的一组散落序列帧（如 合成 1_00000.png），
        // 自动填充为全部未指定状态的默认推荐，开箱即用
        if (suggestedFrameSources.isEmpty() && unmappedRootSequences.size() == 1) {
            List<String> defaultSeq = unmappedRootSequences.get(0);
            for (int s = 1; s <= 5; s++) {
                suggestedFrameSources.put(String.valueOf(s), defaultSeq);
            }
        } else if (suggestedFrameSources.isEmpty() && frameGroups.size() == 1) {
            @SuppressWarnings("unchecked")
            List<String> singleFrames = (List<String>) frameGroups.get(0).get("frames");
            Object sourceVal = singleFrames.size() == 1 ? singleFrames.get(0) : singleFrames;
            for (int s = 1; s <= 5; s++) {
                suggestedFrameSources.put(String.valueOf(s), sourceVal);
            }
        }

        // 若 Lottie 目录中只有若干非标准命名的 .json，提示但不强行乱配；若仅 1 个 .json 则仍留给用户或作为备选
        List<String> warnings = new ArrayList<>();
        if (activeRoots.isEmpty()) {
            warnings.add("未找到 assets/pk/ 目录，可在项目根目录新建 assets/pk/ 或放到 src/main/resources/static/assets/pk/");
        }
        if (lottieFiles.isEmpty() && !strayJsFiles.isEmpty()) {
            warnings.add("在 assets/pk/ 中检测到 .js 文件（" + String.join(", ", strayJsFiles.subList(0, Math.min(3, strayJsFiles.size())))
                    + "），但未找到标准 Lottie .json 文件；Lottie 矢量模式需要导出为 .json 格式");
        }
        if (lottieFiles.isEmpty() && frameGroups.isEmpty()) {
            warnings.add("assets/pk/ 目录下尚未检测到可用的 .json、.gif 或 PNG 序列帧素材");
        }

        List<String> scannedDirs = new ArrayList<>(activeRoots.size());
        for (Path root : activeRoots) {
            scannedDirs.add(root.toString());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scannedDirs", scannedDirs);
        result.put("lottieFiles", lottieFiles);
        result.put("frameGroups", frameGroups);
        result.put("suggestedLottieUrls", suggestedLottieUrls);
        result.put("suggestedFrameSources", suggestedFrameSources);
        result.put("warnings", warnings);
        return result;
    }

    private List<Path> resolveExistingRoots() {
        Set<Path> unique = new LinkedHashSet<>();
        for (Path candidate : candidateRoots) {
            if (candidate == null) {
                continue;
            }
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isDirectory(normalized)) {
                unique.add(normalized);
            }
        }
        return new ArrayList<>(unique);
    }

    private void scanSingleRoot(Path root,
                                Map<String, Path> rootFilesByRel,
                                Map<String, Map<String, Path>> subDirFiles) {
        try (Stream<Path> children = Files.list(root)) {
            children.forEach(path -> {
                String name = path.getFileName().toString();
                if (name.startsWith(".")) {
                    return;
                }
                if (Files.isRegularFile(path)) {
                    rootFilesByRel.putIfAbsent(name, path);
                } else if (Files.isDirectory(path)) {
                    Map<String, Path> subMap = subDirFiles.computeIfAbsent(name, ignored -> new LinkedHashMap<>());
                    try (Stream<Path> subEntries = Files.list(path)) {
                        subEntries.filter(Files::isRegularFile).forEach(file -> {
                            String fileName = file.getFileName().toString();
                            if (!fileName.startsWith(".")) {
                                subMap.putIfAbsent(fileName, file);
                            }
                        });
                    } catch (IOException exception) {
                        log.debug("[PkAssetScanner] Failed to list subdirectory {}: {}", path, exception.getMessage());
                    }
                }
            });
        } catch (IOException exception) {
            log.warn("[PkAssetScanner] Failed to scan directory {}: {}", root, exception.getMessage());
        }
    }

    private static Map<String, Object> buildFrameGroup(String id, String label, String kind, List<String> frames) {
        Map<String, Object> group = new LinkedHashMap<>();
        group.put("id", id);
        group.put("label", label);
        group.put("kind", kind);
        group.put("count", frames.size());
        group.put("previewUrl", frames.isEmpty() ? "" : frames.get(0));
        group.put("frames", frames);
        return group;
    }

    /** 对路径每一段做 UTF-8 百分号编码（空格编码为 %20，兼容中文与空格文件名）。 */
    public static String buildAssetUrl(String... relativeSegments) {
        StringBuilder url = new StringBuilder("/assets/pk");
        for (String segment : relativeSegments) {
            if (segment == null || segment.isEmpty()) {
                continue;
            }
            url.append('/').append(UriUtils.encodePathSegment(segment, StandardCharsets.UTF_8));
        }
        return url.toString();
    }

    /** 按嵌入数字做自然排序（如 frame_2.png < frame_10.png，合成 1_00001.png < 合成 1_00010.png）。 */
    public static int compareNatural(String a, String b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;

        List<String> tokensA = tokenizeNatural(a);
        List<String> tokensB = tokenizeNatural(b);
        int limit = Math.min(tokensA.size(), tokensB.size());

        for (int i = 0; i < limit; i++) {
            String ta = tokensA.get(i);
            String tb = tokensB.get(i);
            boolean numA = isDigits(ta);
            boolean numB = isDigits(tb);
            int cmp;
            if (numA && numB) {
                cmp = compareNumericStrings(ta, tb);
            } else {
                cmp = ta.compareToIgnoreCase(tb);
            }
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(tokensA.size(), tokensB.size());
    }

    private static List<String> tokenizeNatural(String value) {
        List<String> tokens = new ArrayList<>();
        Matcher matcher = NATURAL_TOKEN_PATTERN.matcher(value);
        while (matcher.find()) {
            tokens.add(matcher.group(1));
        }
        return tokens;
    }

    private static boolean isDigits(String token) {
        for (int i = 0; i < token.length(); i++) {
            if (!Character.isDigit(token.charAt(i))) {
                return false;
            }
        }
        return !token.isEmpty();
    }

    private static int compareNumericStrings(String a, String b) {
        String trimmedA = stripLeadingZeros(a);
        String trimmedB = stripLeadingZeros(b);
        if (trimmedA.length() != trimmedB.length()) {
            return Integer.compare(trimmedA.length(), trimmedB.length());
        }
        int cmp = trimmedA.compareTo(trimmedB);
        return cmp != 0 ? cmp : Integer.compare(a.length(), b.length());
    }

    private static String stripLeadingZeros(String digits) {
        int i = 0;
        while (i < digits.length() - 1 && digits.charAt(i) == '0') {
            i++;
        }
        return digits.substring(i);
    }

    private static String extractSequencePrefix(String stem) {
        Matcher matcher = TRAILING_FRAME_NUM_PATTERN.matcher(stem);
        if (matcher.matches()) {
            return matcher.group(1).trim();
        }
        return stem.trim();
    }

    private static Integer extractStateNumber(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = STATE_NUMBER_PATTERN.matcher(text.trim());
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : null;
    }

    private static Integer extractStatePrefixNumber(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = STATE_PREFIX_PATTERN.matcher(text.trim());
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : null;
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static boolean hasExtension(String lowerFileName, Set<String> extensions) {
        for (String ext : extensions) {
            if (lowerFileName.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }
}
