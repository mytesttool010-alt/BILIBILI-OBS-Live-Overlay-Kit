package com.obs.overlay.service.music;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 标准 LRC 歌词解析器，支持将 {@code [mm:ss.xx]} 时间轴解析为有序行并按播放进度匹配当前歌词。
 */
public final class LrcParser {

    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:\\.(\\d{1,3}))?]");

    private LrcParser() {
    }

    public record LyricLine(double timeSeconds, String text) {
    }

    /** 将 LRC 文本解析为按时间升序排列的歌词行列表。 */
    public static List<LyricLine> parse(String rawLrc) {
        if (rawLrc == null || rawLrc.isBlank()) {
            return List.of();
        }
        List<LyricLine> lines = new ArrayList<>();
        String[] rawLines = rawLrc.split("\\R");
        for (String rawLine : rawLines) {
            Matcher matcher = TIMESTAMP_PATTERN.matcher(rawLine);
            List<Double> timestamps = new ArrayList<>();
            int lastEnd = 0;
            while (matcher.find()) {
                int minutes = Integer.parseInt(matcher.group(1));
                int seconds = Integer.parseInt(matcher.group(2));
                String fractionStr = matcher.group(3);
                double fraction = 0.0;
                if (fractionStr != null && !fractionStr.isEmpty()) {
                    fraction = Integer.parseInt(fractionStr) / Math.pow(10, fractionStr.length());
                }
                timestamps.add(minutes * 60.0 + seconds + fraction);
                lastEnd = matcher.end();
            }
            if (timestamps.isEmpty()) {
                continue;
            }
            String text = rawLine.substring(lastEnd).trim();
            if (text.isEmpty()) {
                continue;
            }
            for (double ts : timestamps) {
                lines.add(new LyricLine(ts, text));
            }
        }
        lines.sort(Comparator.comparingDouble(LyricLine::timeSeconds));
        return List.copyOf(lines);
    }

    /** 根据当前播放秒数查找对应歌词；若传入纯文本（非 LRC）则直接返回原文本。 */
    public static String resolveLineAt(String rawOrPlainLyric, int progressSeconds) {
        if (rawOrPlainLyric == null || rawOrPlainLyric.isBlank()) {
            return "";
        }
        List<LyricLine> parsed = parse(rawOrPlainLyric);
        if (parsed.isEmpty()) {
            return rawOrPlainLyric.trim();
        }
        return resolveLineAt(parsed, progressSeconds);
    }

    /** 从已解析的 LRC 列表中二分/线性查找当前秒数对应的最新歌词行。 */
    public static String resolveLineAt(List<LyricLine> lines, int progressSeconds) {
        if (lines == null || lines.isEmpty()) {
            return "";
        }
        double target = Math.max(0, progressSeconds);
        String matched = lines.get(0).text();
        for (LyricLine line : lines) {
            if (line.timeSeconds() <= target + 0.5) {
                matched = line.text();
            } else {
                break;
            }
        }
        return matched;
    }
}
