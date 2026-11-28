package com.obs.overlay.ai.tools;

import com.obs.overlay.ai.model.AiModels.ToolRiskLevel;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 完整注册 14 个 OBS 业务工具（纯 Java 版本，替代原 TypeScript {@code tools/index.ts}）。
 *
 * <p>每个工具包含：
 * <ul>
 *   <li>LangChain4j {@link ToolSpecification} JSON Schema 定义；</li>
 *   <li>严格参数校验与规范化；</li>
 *   <li>动态高/低风险等级评估（{@link ToolRiskLevel#LOW} / {@link ToolRiskLevel#HIGH}）；</li>
 *   <li>中文影响描述与审计日志脱敏（严禁落库明文 Cookie 等凭证）。</li>
 * </ul>
 */
@Component
public class ObsToolRegistry {

    private static final Set<String> VALID_OVERLAY_STYLES = Set.of("default", "minimal");
    private static final Set<String> VALID_DANMAKU_THEMES = Set.of("neon", "transparent", "minimal", "pixel");
    private static final Set<String> VALID_DANMAKU_MODES = Set.of("wall", "scroll");
    private static final Set<String> VALID_PK_ANIM_MODES = Set.of("css", "lottie", "frames");
    private static final Set<String> VALID_PK_STATS_MODES = Set.of("bar", "text");
    private static final Set<String> VALID_PK_STAGE_FITS = Set.of("cover", "contain");
    private static final Set<String> VALID_PK_COUNTING_MODES = Set.of("WINDOW", "CUMULATIVE");
    private static final Set<String> VALID_PLATFORMS = Set.of("bilibili", "douyu", "mock");
    private static final Set<String> VALID_MUSIC_MODES = Set.of("MODE_A", "MODE_B");

    private final Map<String, ObsToolDefinition> toolMap;
    private final List<ObsToolDefinition> toolList;
    private final List<ToolSpecification> toolSpecifications;

    public ObsToolRegistry() {
        List<ObsToolDefinition> defs = List.of(
                buildObsGetAllStatusTool(),
                buildObsScanPkAssetsTool(),
                buildOverlayUpdateVisualTool(),
                buildTimerControlTool(),
                buildPkConfigureTool(),
                buildPkSimulateStateTool(),
                buildPkResetOrStopTool(),
                buildDanmakuManageBlockedWordsTool(),
                buildDanmakuConfigureFiltersAndLinkageTool(),
                buildDanmakuConnectionTool(),
                buildDanmakuSendMockTool(),
                buildMusicConfigureTool(),
                buildPresetSaveCurrentTool(),
                buildPresetApplyTool()
        );
        Map<String, ObsToolDefinition> map = new LinkedHashMap<>();
        List<ToolSpecification> specs = new ArrayList<>(defs.size());
        for (ObsToolDefinition def : defs) {
            map.put(def.name(), def);
            specs.add(def.specification());
        }
        this.toolMap = Collections.unmodifiableMap(map);
        this.toolList = List.copyOf(defs);
        this.toolSpecifications = List.copyOf(specs);
    }

    public List<ObsToolDefinition> getAllTools() {
        return toolList;
    }

    public List<ToolSpecification> getToolSpecifications() {
        return toolSpecifications;
    }

    public Optional<ObsToolDefinition> findTool(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(toolMap.get(name.trim()));
    }

    public ObsToolDefinition.InspectedToolCall inspect(String toolName, Map<String, Object> rawArgs) {
        ObsToolDefinition tool = findTool(toolName)
                .orElseThrow(() -> new IllegalArgumentException("未知的 OBS 工具：" + toolName));
        Map<String, Object> safeRaw = rawArgs == null ? Map.of() : rawArgs;
        Map<String, Object> parsed = tool.validateAndNormalize(safeRaw);
        ToolRiskLevel risk = tool.resolveRiskLevel(parsed);
        String impact = tool.describeImpact(parsed);
        String summary = tool.summarizeArgs(parsed);
        Map<String, Object> auditArgs = tool.sanitizeArgsForAudit(parsed);
        return new ObsToolDefinition.InspectedToolCall(tool, parsed, risk, impact, summary, auditArgs);
    }

    // ==================== 1. obs_get_all_status ====================

    private ObsToolDefinition buildObsGetAllStatusTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("obs_get_all_status")
                .description("查询 OBS 直播套件全部或指定模块的实时运行状态（视觉样式、计时器、互动 PK、弹幕引擎、网易云音乐）。")
                .parameters(JsonObjectSchema.builder()
                        .addEnumProperty("module", List.of("all", "overlay", "timer", "pk", "danmaku", "music"),
                                "要查询的模块，默认 all 返回全部 5 个模块。")
                        .build())
                .build();

        return new AbstractObsTool("obs_get_all_status", "查询 OBS 实时状态", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                String module = str(rawArgs.get("module"), "all").toLowerCase(Locale.ROOT);
                if (!Set.of("all", "overlay", "timer", "pk", "danmaku", "music").contains(module)) {
                    throw new IllegalArgumentException("module 必须为 all/overlay/timer/pk/danmaku/music");
                }
                return Map.of("module", module);
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                return "只读查询 OBS 实时状态（模块：" + args.get("module") + "）";
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return "module=" + args.get("module");
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                String module = args.get("module").toString();
                Object data = switch (module) {
                    case "overlay" -> ctx.gateway().getOverlayStatus(ctx.obsBackendUrl());
                    case "timer" -> ctx.gateway().getTimerStatus(ctx.obsBackendUrl());
                    case "pk" -> ctx.gateway().getPkStatus(ctx.obsBackendUrl());
                    case "danmaku" -> ctx.gateway().getDanmakuStatus(ctx.obsBackendUrl());
                    case "music" -> ctx.gateway().getMusicStatus(ctx.obsBackendUrl());
                    default -> ctx.gateway().getAllStatus(ctx.obsBackendUrl());
                };
                return new ToolExecutionResult("已获取 OBS " + ("all".equals(module) ? "全部模块" : module + " 模块") + "实时状态", data);
            }
        };
    }

    // ==================== 2. obs_scan_pk_assets ====================

    private ObsToolDefinition buildObsScanPkAssetsTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("obs_scan_pk_assets")
                .description("自动扫描本地 assets/pk/ 目录，发现可用的 Lottie JSON、GIF 与 PNG 序列帧素材及推荐的 5 档映射。")
                .parameters(JsonObjectSchema.builder().build())
                .build();

        return new AbstractObsTool("obs_scan_pk_assets", "扫描本地 PK 动画素材", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                return Map.of();
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                return "只读扫描本地 assets/pk/ 动画素材目录";
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return "扫描 assets/pk/";
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                Map<String, Object> res = ctx.gateway().scanPkAssets(ctx.obsBackendUrl());
                int lottieCount = res.get("lottieFiles") instanceof Collection<?> c ? c.size() : 0;
                int frameCount = res.get("frameGroups") instanceof Collection<?> c ? c.size()
                        : (res.get("frameSources") instanceof Collection<?> c2 ? c2.size() : 0);
                return new ToolExecutionResult(
                        "已扫描本地 PK 素材：发现 " + lottieCount + " 个 Lottie 文件、" + frameCount + " 组序列帧/动图素材",
                        res
                );
            }
        };
    }

    // ==================== 3. overlay_update_visual ====================

    private ObsToolDefinition buildOverlayUpdateVisualTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("overlay_update_visual")
                .description("实时修改 OBS 浏览器源的视觉样式：全局极简/标准风格、弹幕主题与排版模式、PK 动画模式(CSS/Lottie/序列帧)、帧率、PK 纯文本/进度条统计、舞台填充模式、倒计时结束提示音、Lottie/序列帧路径以及 PK 投票播报配置。")
                .parameters(JsonObjectSchema.builder()
                        .addEnumProperty("overlayStyle", List.of("default", "minimal"), "全局输出风格：default（标准）或 minimal（极简纯排版）。")
                        .addBooleanProperty("minimalMode", "快捷开关：true 等价于 overlayStyle='minimal'，false 等价于 'default'。")
                        .addEnumProperty("danmakuTheme", List.of("neon", "transparent", "minimal", "pixel"), "弹幕视觉主题：neon / transparent / minimal / pixel。")
                        .addEnumProperty("danmakuMode", List.of("wall", "scroll"), "弹幕布局模式：wall（聊天流）或 scroll（滚动横屏弹幕）。")
                        .addEnumProperty("pkAnimMode", List.of("css", "lottie", "frames"), "PK 五档动画适配器模式：css / lottie / frames。")
                        .addIntegerProperty("pkFps", "PK 序列帧动画帧率（1~60）。")
                        .addEnumProperty("pkStatsDisplayMode", List.of("bar", "text"), "PK 数据统计展示：bar（双色进度条）或 text（极简纯文本）。")
                        .addEnumProperty("pkStageFit", List.of("cover", "contain"), "PK 五档画面铺满比例模式：cover 或 contain。")
                        .addBooleanProperty("timerSound", "倒计时归零提示音开关。")
                        .addProperty("pkLottieUrls", JsonObjectSchema.builder()
                                .description("键为 '1'~'5'、值为 Lottie JSON 路径的映射对象。")
                                .additionalProperties(true).build())
                        .addProperty("pkFrameSources", JsonObjectSchema.builder()
                                .description("键为 '1'~'5'、值为 GIF 路径或 PNG 序列帧路径数组的映射对象。")
                                .additionalProperties(true).build())
                        .addProperty("pkVoteConfig", JsonObjectSchema.builder()
                                .description("PK 投票播报气泡配置（enabled/preset/template/customText/textA/textB/position/maxItems/durationMs）。")
                                .additionalProperties(true).build())
                        .build())
                .build();

        return new AbstractObsTool("overlay_update_visual", "更新 OBS 视觉与主题配置", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                Map<String, Object> out = new LinkedHashMap<>();

                String overlayStyle = strOrNull(rawArgs.get("overlayStyle"));
                Boolean minimalMode = boolOrNull(rawArgs.get("minimalMode"));
                if (overlayStyle != null) {
                    overlayStyle = overlayStyle.toLowerCase(Locale.ROOT);
                    if (!VALID_OVERLAY_STYLES.contains(overlayStyle)) {
                        throw new IllegalArgumentException("overlayStyle 必须为 default 或 minimal");
                    }
                    out.put("overlayStyle", overlayStyle);
                } else if (minimalMode != null) {
                    out.put("overlayStyle", minimalMode ? "minimal" : "default");
                }

                String danmakuTheme = strOrNull(rawArgs.get("danmakuTheme"));
                if (danmakuTheme != null) {
                    danmakuTheme = danmakuTheme.toLowerCase(Locale.ROOT);
                    if (!VALID_DANMAKU_THEMES.contains(danmakuTheme)) {
                        throw new IllegalArgumentException("danmakuTheme 必须为 neon/transparent/minimal/pixel");
                    }
                    out.put("danmakuTheme", danmakuTheme);
                }

                String danmakuMode = strOrNull(rawArgs.get("danmakuMode"));
                if (danmakuMode != null) {
                    danmakuMode = danmakuMode.toLowerCase(Locale.ROOT);
                    if ("stream".equals(danmakuMode)) {
                        danmakuMode = "scroll";
                    }
                    if (!VALID_DANMAKU_MODES.contains(danmakuMode)) {
                        throw new IllegalArgumentException("danmakuMode 必须为 wall 或 scroll");
                    }
                    out.put("danmakuMode", danmakuMode);
                }

                String pkAnimMode = strOrNull(rawArgs.get("pkAnimMode"));
                if (pkAnimMode != null) {
                    pkAnimMode = pkAnimMode.toLowerCase(Locale.ROOT);
                    if ("frame".equals(pkAnimMode)) {
                        pkAnimMode = "frames";
                    }
                    if (!VALID_PK_ANIM_MODES.contains(pkAnimMode)) {
                        throw new IllegalArgumentException("pkAnimMode 必须为 css/lottie/frames");
                    }
                    out.put("pkAnimMode", pkAnimMode);
                }

                Integer pkFps = intOrNull(rawArgs.get("pkFps"));
                if (pkFps != null) {
                    if (pkFps < 1 || pkFps > 60) {
                        throw new IllegalArgumentException("pkFps 必须在 1 到 60 之间");
                    }
                    out.put("pkFps", pkFps);
                }

                String pkStatsMode = strOrNull(rawArgs.get("pkStatsDisplayMode"));
                if (pkStatsMode != null) {
                    pkStatsMode = pkStatsMode.toLowerCase(Locale.ROOT);
                    if (!VALID_PK_STATS_MODES.contains(pkStatsMode)) {
                        throw new IllegalArgumentException("pkStatsDisplayMode 必须为 bar 或 text");
                    }
                    out.put("pkStatsDisplayMode", pkStatsMode);
                }

                String pkStageFit = strOrNull(rawArgs.get("pkStageFit"));
                if (pkStageFit != null) {
                    pkStageFit = pkStageFit.toLowerCase(Locale.ROOT);
                    if (!VALID_PK_STAGE_FITS.contains(pkStageFit)) {
                        throw new IllegalArgumentException("pkStageFit 必须为 cover 或 contain");
                    }
                    out.put("pkStageFit", pkStageFit);
                }

                Boolean timerSound = boolOrNull(rawArgs.get("timerSound"));
                if (timerSound != null) {
                    out.put("timerSound", timerSound);
                }

                if (rawArgs.get("pkLottieUrls") instanceof Map<?, ?> map && !map.isEmpty()) {
                    out.put("pkLottieUrls", copyStringKeyMap(map));
                }
                if (rawArgs.get("pkFrameSources") instanceof Map<?, ?> map && !map.isEmpty()) {
                    out.put("pkFrameSources", copyStringKeyMap(map));
                }
                if (rawArgs.get("pkVoteConfig") instanceof Map<?, ?> map && !map.isEmpty()) {
                    out.put("pkVoteConfig", copyStringKeyMap(map));
                }

                if (out.isEmpty()) {
                    throw new IllegalArgumentException("overlay_update_visual 至少需要提供一个视觉配置参数");
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                return "实时更新 OBS 画面视觉配置：" + String.join("、", args.keySet());
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                Map<String, Object> res = ctx.gateway().updateOverlayConfig(ctx.obsBackendUrl(), args);
                return new ToolExecutionResult("已更新 OBS 视觉样式并实时广播到浏览器源（" + compactMapSummary(args) + "）", res);
            }
        };
    }

    // ==================== 4. timer_control ====================

    private ObsToolDefinition buildTimerControlTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("timer_control")
                .description("控制直播计时器与数字时钟：启动(start)、暂停(pause)、设置时长(time)、增减秒数(adjust)、配置时钟格式与时区(clock，仅使用 format 如 HH:mm:ss / HH:mm / hh:mm a 与 timeZone)为低风险；重置(reset)与切换正/倒计时模式(mode)为高风险。")
                .parameters(JsonObjectSchema.builder()
                        .addEnumProperty("action", List.of("start", "pause", "reset", "time", "adjust", "mode", "clock"),
                                "计时器操作类型。")
                        .addIntegerProperty("seconds", "当 action='time' 时设置的目标秒数（非负整数）。")
                        .addIntegerProperty("minutes", "可选辅助参数：当 action='time' 时按分钟指定目标时长（自动换算为秒并与 seconds 相加）。")
                        .addIntegerProperty("delta", "当 action='adjust' 时增减的秒数（正数加时，负数减时，不可为 0）。")
                        .addEnumProperty("mode", List.of("COUNTDOWN", "COUNTUP"), "当 action='mode' 时的计时模式。")
                        .addStringProperty("format", "当 action='clock' 时的 Java DateTimeFormatter 时钟格式，例如 HH:mm:ss、HH:mm、hh:mm:ss a、hh:mm a、yyyy-MM-dd HH:mm:ss。")
                        .addStringProperty("timeZone", "当 action='clock' 时的 IANA 时区 ID，例如 Asia/Shanghai、Asia/Tokyo、UTC。")
                        .required("action")
                        .build())
                .build();

        return new AbstractObsTool("timer_control", "控制直播计时器与数字时钟", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                String rawAction = str(rawArgs.get("action"), "").toLowerCase(Locale.ROOT);
                String action = switch (rawAction) {
                    case "set_time" -> "time";
                    case "set_mode" -> "mode";
                    case "configure_clock" -> "clock";
                    default -> rawAction;
                };
                if (!Set.of("start", "pause", "reset", "time", "adjust", "mode", "clock").contains(action)) {
                    throw new IllegalArgumentException("timer_control 的 action 必须为 start/pause/reset/time/adjust/mode/clock");
                }

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("action", action);

                switch (action) {
                    case "time" -> {
                        Long secs = longOrNull(rawArgs.get("seconds"));
                        Long mins = longOrNull(rawArgs.get("minutes"));
                        if (secs == null && mins == null) {
                            throw new IllegalArgumentException("action='time' 时必须提供 seconds 或 minutes");
                        }
                        long total = (mins == null ? 0L : mins * 60L) + (secs == null ? 0L : secs);
                        if (total < 0 || total > 86400 * 7L) {
                            throw new IllegalArgumentException("目标时长 seconds 必须大于等于 0 且不超过 7 天");
                        }
                        out.put("seconds", total);
                    }
                    case "adjust" -> {
                        Long delta = longOrNull(rawArgs.get("delta"));
                        if (delta == null || delta == 0L) {
                            throw new IllegalArgumentException("action='adjust' 时必须提供非 0 的 delta 秒数");
                        }
                        if (Math.abs(delta) > 86400L) {
                            throw new IllegalArgumentException("单次调时 delta 不能超过 86400 秒");
                        }
                        out.put("delta", delta);
                    }
                    case "mode" -> {
                        String mode = str(rawArgs.get("mode"), "").toUpperCase(Locale.ROOT);
                        if (!Set.of("COUNTDOWN", "COUNTUP").contains(mode)) {
                            throw new IllegalArgumentException("action='mode' 时 mode 必须为 COUNTDOWN 或 COUNTUP");
                        }
                        out.put("mode", mode);
                    }
                    case "clock" -> {
                        String format = strOrNull(rawArgs.get("format"));
                        String timeZone = strOrNull(rawArgs.get("timeZone"));
                        if (format == null && timeZone == null) {
                            throw new IllegalArgumentException("action='clock' 时至少需提供 format 或 timeZone 之一");
                        }
                        if (format != null) out.put("format", format);
                        if (timeZone != null) out.put("timeZone", timeZone);
                    }
                    default -> {
                        // start / pause / reset require no extra parameters
                    }
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                String action = args.get("action").toString();
                return ("reset".equals(action) || "mode".equals(action))
                        ? ToolRiskLevel.HIGH
                        : ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                String action = args.get("action").toString();
                return switch (action) {
                    case "start" -> "启动当前直播计时器";
                    case "pause" -> "暂停当前直播计时器";
                    case "reset" -> "【高风险】重置当前直播计时器（清空已走时间/恢复初始值）";
                    case "time" -> "将计时器目标时长设为 " + args.get("seconds") + " 秒";
                    case "adjust" -> {
                        long d = ((Number) args.get("delta")).longValue();
                        yield "动态调整计时器 " + (d > 0 ? "+" + d : d) + " 秒";
                    }
                    case "mode" -> "【高风险】切换计时器模式为 " + args.get("mode") + "（将中断当前计时状态）";
                    case "clock" -> "更新数字时钟格式/时区（" + compactMapSummary(args) + "）";
                    default -> "执行计时器操作：" + action;
                };
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                String action = args.get("action").toString();
                Map<String, Object> res = switch (action) {
                    case "start" -> ctx.gateway().startTimer(ctx.obsBackendUrl());
                    case "pause" -> ctx.gateway().pauseTimer(ctx.obsBackendUrl());
                    case "reset" -> ctx.gateway().resetTimer(ctx.obsBackendUrl());
                    case "time" -> ctx.gateway().setTimerTime(ctx.obsBackendUrl(), ((Number) args.get("seconds")).longValue());
                    case "adjust" -> ctx.gateway().adjustTimer(ctx.obsBackendUrl(), ((Number) args.get("delta")).longValue());
                    case "mode" -> ctx.gateway().setTimerMode(ctx.obsBackendUrl(), args.get("mode").toString());
                    case "clock" -> ctx.gateway().configureClock(
                            ctx.obsBackendUrl(),
                            strOrNull(args.get("timeZone")),
                            strOrNull(args.get("format"))
                    );
                    default -> throw new IllegalArgumentException("未知 action: " + action);
                };
                String summary = switch (action) {
                    case "start" -> "计时器已启动";
                    case "pause" -> "计时器已暂停";
                    case "reset" -> "计时器已重置";
                    case "time" -> "计时器时长已设为 " + args.get("seconds") + " 秒";
                    case "adjust" -> {
                        long d = ((Number) args.get("delta")).longValue();
                        yield "计时器已调整 " + (d > 0 ? "+" + d : d) + " 秒";
                    }
                    case "mode" -> "计时器模式已切换为 " + args.get("mode");
                    case "clock" -> "数字时钟配置已更新（format=" + res.get("clockFormat") + ", timeZone=" + res.get("timeZone") + "）";
                    default -> "计时器操作已完成";
                };
                return new ToolExecutionResult(summary, res);
            }
        };
    }

    // ==================== 5. pk_configure ====================

    private ObsToolDefinition buildPkConfigureTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("pk_configure")
                .description("配置直播互动 PK 引擎规则：双方关键词 keywordA / keywordB、滑动窗口秒数、大胜与平局票差阈值、统计模式（WINDOW / CUMULATIVE）。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("keywordA", "阵营 A 投票关键词（1~32 字符）。")
                        .addStringProperty("keywordB", "阵营 B 投票关键词（1~32 字符）。")
                        .addIntegerProperty("windowSeconds", "滑动窗口统计秒数（1~3600）。")
                        .addIntegerProperty("thresholdHigh", "大胜状态（State 1 / State 5）所需票差阈值（>=1）。")
                        .addIntegerProperty("thresholdLow", "平局容忍票差阈值（>=0 且小于 thresholdHigh）。")
                        .addEnumProperty("mode", List.of("WINDOW", "CUMULATIVE"), "统计模式：WINDOW（滑动窗口）或 CUMULATIVE（全场累计）。")
                        .build())
                .build();

        return new AbstractObsTool("pk_configure", "配置互动 PK 规则", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                Map<String, Object> out = new LinkedHashMap<>();

                String kA = strOrNull(rawArgs.get("keywordA"));
                String kB = strOrNull(rawArgs.get("keywordB"));
                if (kA != null) {
                    if (kA.length() > 32) throw new IllegalArgumentException("keywordA 长度不能超过 32 字符");
                    out.put("keywordA", kA);
                }
                if (kB != null) {
                    if (kB.length() > 32) throw new IllegalArgumentException("keywordB 长度不能超过 32 字符");
                    out.put("keywordB", kB);
                }

                Long win = longOrNull(rawArgs.get("windowSeconds"));
                if (win != null) {
                    if (win < 1 || win > 3600) throw new IllegalArgumentException("windowSeconds 必须在 1~3600 之间");
                    out.put("windowSeconds", win);
                }

                Integer high = intOrNull(rawArgs.get("thresholdHigh"));
                Integer low = intOrNull(rawArgs.get("thresholdLow"));
                if (high != null) {
                    if (high < 1 || high > 100000) throw new IllegalArgumentException("thresholdHigh 必须 >= 1");
                    out.put("thresholdHigh", high);
                }
                if (low != null) {
                    if (low < 0 || low > 100000) throw new IllegalArgumentException("thresholdLow 必须 >= 0");
                    out.put("thresholdLow", low);
                }
                if (high != null && low != null && high <= low) {
                    throw new IllegalArgumentException("thresholdHigh 必须大于 thresholdLow");
                }

                String mode = strOrNull(rawArgs.get("mode"));
                if (mode != null) {
                    mode = mode.toUpperCase(Locale.ROOT);
                    if (!VALID_PK_COUNTING_MODES.contains(mode)) {
                        throw new IllegalArgumentException("mode 必须为 WINDOW 或 CUMULATIVE");
                    }
                    out.put("mode", mode);
                }

                if (out.isEmpty()) {
                    throw new IllegalArgumentException("pk_configure 至少需要提供一个配置项");
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                return "更新互动 PK 规则：" + compactMapSummary(args);
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                Map<String, Object> res = ctx.gateway().configurePk(
                        ctx.obsBackendUrl(),
                        strOrNull(args.get("keywordA")),
                        strOrNull(args.get("keywordB")),
                        longOrNull(args.get("windowSeconds")),
                        intOrNull(args.get("thresholdHigh")),
                        intOrNull(args.get("thresholdLow")),
                        strOrNull(args.get("mode"))
                );
                return new ToolExecutionResult(
                        "已更新 PK 规则：" + res.get("keywordA") + " vs " + res.get("keywordB")
                                + "（模式=" + res.get("mode") + "，大胜差=" + res.get("thresholdHigh")
                                + "，平局差=" + res.get("thresholdLow") + "）",
                        res
                );
            }
        };
    }

    // ==================== 6. pk_simulate_state ====================

    private ObsToolDefinition buildPkSimulateStateTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("pk_simulate_state")
                .description("调试预览互动 PK 五档状态（1=A大胜、2=A领先、3=平局、4=B领先、5=B大胜），或向 PK 引擎注入一条模拟投票弹幕。")
                .parameters(JsonObjectSchema.builder()
                        .addIntegerProperty("state", "手动强制切换到指定 PK 状态档位（1~5）。")
                        .addStringProperty("danmakuText", "可选：注入一条测试 PK 投票弹幕内容（例如包含 keywordA 或 keywordB）。")
                        .addStringProperty("username", "测试投票弹幕发送者昵称（默认“AI 联调测试员”）。")
                        .addStringProperty("badgeName", "测试粉丝勋章名称。")
                        .addIntegerProperty("badgeLevel", "测试粉丝勋章等级。")
                        .build())
                .build();

        return new AbstractObsTool("pk_simulate_state", "模拟 PK 状态或测试投票", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                Map<String, Object> out = new LinkedHashMap<>();
                Integer state = intOrNull(rawArgs.get("state"));
                String text = strOrNull(rawArgs.get("danmakuText"));
                if (text == null) {
                    text = strOrNull(rawArgs.get("text"));
                }
                if (state == null && text == null) {
                    throw new IllegalArgumentException("pk_simulate_state 必须提供 state(1~5) 或 danmakuText 之一");
                }
                if (state != null) {
                    if (state < 1 || state > 5) {
                        throw new IllegalArgumentException("PK state 必须是 1 到 5 之间的整数");
                    }
                    out.put("state", state);
                }
                if (text != null) {
                    out.put("danmakuText", text);
                    out.put("username", str(rawArgs.get("username"), "AI 联调测试员"));
                    String badge = strOrNull(rawArgs.get("badgeName"));
                    if (badge != null) out.put("badgeName", badge);
                    Integer lvl = intOrNull(rawArgs.get("badgeLevel"));
                    if (lvl != null) out.put("badgeLevel", Math.max(0, lvl));
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                if (args.containsKey("state")) {
                    return "手动预览 PK State " + args.get("state");
                }
                return "向 PK 引擎注入测试投票弹幕：" + args.get("danmakuText");
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                Map<String, Object> last = Map.of();
                List<String> notes = new ArrayList<>();
                if (args.containsKey("state")) {
                    int s = ((Number) args.get("state")).intValue();
                    last = ctx.gateway().simulatePkState(ctx.obsBackendUrl(), s);
                    notes.add("已切换到 PK State " + s);
                }
                if (args.containsKey("danmakuText")) {
                    last = ctx.gateway().injectPkDanmaku(
                            ctx.obsBackendUrl(),
                            args.get("danmakuText").toString(),
                            str(args.get("username"), "AI 联调测试员"),
                            "ai-sim-" + System.currentTimeMillis(),
                            str(args.get("badgeName"), "房管"),
                            intOrDefault(args.get("badgeLevel"), 10)
                    );
                    notes.add("已注入投票弹幕“" + args.get("danmakuText") + "”");
                }
                return new ToolExecutionResult(String.join("；", notes), last);
            }
        };
    }

    // ==================== 7. pk_reset_or_stop ====================

    private ObsToolDefinition buildPkResetOrStopTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("pk_reset_or_stop")
                .description("【高风险】清零正在进行的 PK 比分（reset）或直接停止并清空 PK 引擎（stop），必须经由主播审批确认后执行。")
                .parameters(JsonObjectSchema.builder()
                        .addEnumProperty("action", List.of("reset", "stop"), "reset（清零当前比分恢复平局）或 stop（停止 PK 引擎并清零）。")
                        .required("action")
                        .build())
                .build();

        return new AbstractObsTool("pk_reset_or_stop", "清零或停止互动 PK", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                String action = str(rawArgs.get("action"), "").toLowerCase(Locale.ROOT);
                if (!Set.of("reset", "stop").contains(action)) {
                    throw new IllegalArgumentException("pk_reset_or_stop 的 action 必须为 reset 或 stop");
                }
                return Map.of("action", action);
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.HIGH;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                String action = args.get("action").toString();
                return "stop".equals(action)
                        ? "【高风险】立即停止互动 PK 引擎并清零当前比分"
                        : "【高风险】立即清零当前互动 PK 全部比分并复位为平局";
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return "action=" + args.get("action");
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                String action = args.get("action").toString();
                Map<String, Object> res = "stop".equals(action)
                        ? ctx.gateway().stopPk(ctx.obsBackendUrl())
                        : ctx.gateway().resetPk(ctx.obsBackendUrl());
                return new ToolExecutionResult(
                        "stop".equals(action) ? "已停止 PK 引擎并清空比分" : "已重置 PK 比分为 0:0（State 3 平局）",
                        res
                );
            }
        };
    }

    // ==================== 8. danmaku_manage_blocked_words ====================

    private ObsToolDefinition buildDanmakuManageBlockedWordsTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("danmaku_manage_blocked_words")
                .description("管理弹幕屏蔽词列表：新增(add)或移除(remove)单个/少量词为低风险；全量替换(replace_all)或清空(clear)全部屏蔽词为高风险。")
                .parameters(JsonObjectSchema.builder()
                        .addEnumProperty("action", List.of("add", "remove", "replace_all", "clear"), "屏蔽词操作类型。")
                        .addStringProperty("word", "单个屏蔽词（适用于 add / remove）。")
                        .addProperty("words", JsonArraySchema.builder()
                                .description("屏蔽词数组（适用于 replace_all，或在 add / remove 时批量操作多个词）。")
                                .items(JsonStringSchema.builder().build())
                                .build())
                        .required("action")
                        .build())
                .build();

        return new AbstractObsTool("danmaku_manage_blocked_words", "管理弹幕屏蔽词", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                String action = str(rawArgs.get("action"), "").toLowerCase(Locale.ROOT);
                if (!Set.of("add", "remove", "replace_all", "clear").contains(action)) {
                    throw new IllegalArgumentException("action 必须为 add/remove/replace_all/clear");
                }
                List<String> words = new ArrayList<>();
                String single = strOrNull(rawArgs.get("word"));
                if (single != null) {
                    words.add(single);
                }
                words.addAll(toStringList(rawArgs.get("words")));
                List<String> deduped = words.stream().map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();

                if (("add".equals(action) || "remove".equals(action)) && deduped.isEmpty()) {
                    throw new IllegalArgumentException("action='" + action + "' 时必须提供非空的 word 或 words");
                }

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("action", action);
                if (!deduped.isEmpty() || "replace_all".equals(action)) {
                    out.put("words", deduped);
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                String action = args.get("action").toString();
                return ("replace_all".equals(action) || "clear".equals(action))
                        ? ToolRiskLevel.HIGH
                        : ToolRiskLevel.LOW;
            }

            @Override
            @SuppressWarnings("unchecked")
            public String describeImpact(Map<String, Object> args) {
                String action = args.get("action").toString();
                List<String> words = (List<String>) args.getOrDefault("words", List.of());
                return switch (action) {
                    case "add" -> "新增弹幕屏蔽词：" + String.join("、", words);
                    case "remove" -> "移除弹幕屏蔽词：" + String.join("、", words);
                    case "replace_all" -> "【高风险】使用新列表整体覆盖全部弹幕屏蔽词（共 " + words.size() + " 项）";
                    case "clear" -> "【高风险】清空全部弹幕屏蔽词列表";
                    default -> "管理屏蔽词：" + action;
                };
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            @SuppressWarnings("unchecked")
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                String action = args.get("action").toString();
                List<String> words = (List<String>) args.getOrDefault("words", List.of());
                Map<String, Object> res = Map.of();
                switch (action) {
                    case "add" -> {
                        for (String w : words) {
                            res = ctx.gateway().addBlockedWord(ctx.obsBackendUrl(), w);
                        }
                        return new ToolExecutionResult("已新增弹幕屏蔽词：" + String.join("、", words), res);
                    }
                    case "remove" -> {
                        for (String w : words) {
                            res = ctx.gateway().removeBlockedWord(ctx.obsBackendUrl(), w);
                        }
                        return new ToolExecutionResult("已移除弹幕屏蔽词：" + String.join("、", words), res);
                    }
                    case "replace_all" -> {
                        res = ctx.gateway().updateDanmakuFilters(ctx.obsBackendUrl(), words, null, null, null, null, null);
                        return new ToolExecutionResult("已全量替换屏蔽词（共 " + words.size() + " 项）", res);
                    }
                    case "clear" -> {
                        res = ctx.gateway().updateDanmakuFilters(ctx.obsBackendUrl(), List.of(), null, null, null, null, null);
                        return new ToolExecutionResult("已清空全部弹幕屏蔽词", res);
                    }
                    default -> throw new IllegalArgumentException("未知 action: " + action);
                }
            }
        };
    }

    // ==================== 9. danmaku_configure_filters_and_linkage ====================

    private ObsToolDefinition buildDanmakuConfigureFiltersAndLinkageTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("danmaku_configure_filters_and_linkage")
                .description("配置弹幕风控过滤（同用户防刷屏窗口/上限、粉丝勋章最低等级门槛）以及跨模块联动（转发至 PK 引擎、礼物加减时秒数、关键词触发计时器规则）。")
                .parameters(JsonObjectSchema.builder()
                        .addBooleanProperty("filterSpam", "是否开启同用户防刷屏节流。")
                        .addIntegerProperty("spamWindowMillis", "防刷屏统计窗口（毫秒，500~60000，例如 3 秒为 3000）。")
                        .addIntegerProperty("spamMaxMessages", "同一用户在窗口期内允许发送的最大条数（1~100）。")
                        .addBooleanProperty("minimumBadgeEnabled", "是否启用粉丝勋章等级门槛过滤。")
                        .addIntegerProperty("minimumBadgeLevel", "最低允许展示的粉丝勋章等级（0~200）。")
                        .addBooleanProperty("pkForwardingEnabled", "是否将通过过滤的弹幕转发至 PK 引擎。")
                        .addBooleanProperty("timerLinkageEnabled", "是否启用礼物/关键词联动自动调整计时器。")
                        .addIntegerProperty("giftTimerDeltaSeconds", "收到礼物时自动调整的计时器秒数（-3600~3600）。")
                        .addProperty("keywordTimerRules", JsonObjectSchema.builder()
                                .description("关键词触发计时器加减时规则，键为关键词，值为秒数整数（例如 {\"加时\": 15, \"减时\": -15}）。")
                                .additionalProperties(true).build())
                        .build())
                .build();

        return new AbstractObsTool("danmaku_configure_filters_and_linkage", "配置弹幕风控与跨模块联动", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                Map<String, Object> out = new LinkedHashMap<>();

                Boolean filterSpam = boolOrNull(rawArgs.get("filterSpam"));
                if (filterSpam != null) out.put("filterSpam", filterSpam);

                Long spamWindow = longOrNull(rawArgs.get("spamWindowMillis"));
                if (spamWindow != null) {
                    if (spamWindow < 500 || spamWindow > 60000) {
                        throw new IllegalArgumentException("spamWindowMillis 必须在 500~60000 之间");
                    }
                    out.put("spamWindowMillis", spamWindow);
                }

                Integer spamMax = intOrNull(rawArgs.get("spamMaxMessages"));
                if (spamMax != null) {
                    if (spamMax < 1 || spamMax > 100) {
                        throw new IllegalArgumentException("spamMaxMessages 必须在 1~100 之间");
                    }
                    out.put("spamMaxMessages", spamMax);
                }

                Boolean minBadgeEn = boolOrNull(rawArgs.get("minimumBadgeEnabled"));
                if (minBadgeEn != null) out.put("minimumBadgeEnabled", minBadgeEn);

                Integer minBadgeLvl = intOrNull(rawArgs.get("minimumBadgeLevel"));
                if (minBadgeLvl != null) {
                    if (minBadgeLvl < 0 || minBadgeLvl > 200) {
                        throw new IllegalArgumentException("minimumBadgeLevel 必须在 0~200 之间");
                    }
                    out.put("minimumBadgeLevel", minBadgeLvl);
                }

                Boolean pkForward = boolOrNull(rawArgs.get("pkForwardingEnabled"));
                if (pkForward != null) out.put("pkForwardingEnabled", pkForward);

                Boolean timerLink = boolOrNull(rawArgs.get("timerLinkageEnabled"));
                if (timerLink != null) out.put("timerLinkageEnabled", timerLink);

                Integer giftDelta = intOrNull(rawArgs.get("giftTimerDeltaSeconds"));
                if (giftDelta != null) {
                    if (giftDelta < -3600 || giftDelta > 3600) {
                        throw new IllegalArgumentException("giftTimerDeltaSeconds 必须在 -3600~3600 之间");
                    }
                    out.put("giftTimerDeltaSeconds", giftDelta);
                }

                if (rawArgs.get("keywordTimerRules") instanceof Map<?, ?> map) {
                    Map<String, Integer> rules = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        if (e.getKey() == null) continue;
                        String k = e.getKey().toString().trim();
                        Integer v = intOrNull(e.getValue());
                        if (!k.isEmpty() && v != null) {
                            rules.put(k, v);
                        }
                    }
                    out.put("keywordTimerRules", rules);
                }

                if (out.isEmpty()) {
                    throw new IllegalArgumentException("danmaku_configure_filters_and_linkage 至少需要提供一个参数");
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                return "更新弹幕风控与跨模块联动配置：" + compactMapSummary(args);
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            @SuppressWarnings("unchecked")
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                Map<String, Object> res = Map.of();
                boolean hasFilter = args.containsKey("filterSpam")
                        || args.containsKey("spamWindowMillis")
                        || args.containsKey("spamMaxMessages")
                        || args.containsKey("minimumBadgeEnabled")
                        || args.containsKey("minimumBadgeLevel");
                if (hasFilter) {
                    res = ctx.gateway().updateDanmakuFilters(
                            ctx.obsBackendUrl(),
                            null,
                            boolOrNull(args.get("filterSpam")),
                            longOrNull(args.get("spamWindowMillis")),
                            intOrNull(args.get("spamMaxMessages")),
                            boolOrNull(args.get("minimumBadgeEnabled")),
                            intOrNull(args.get("minimumBadgeLevel"))
                    );
                }

                boolean hasLinkage = args.containsKey("pkForwardingEnabled")
                        || args.containsKey("timerLinkageEnabled")
                        || args.containsKey("giftTimerDeltaSeconds")
                        || args.containsKey("keywordTimerRules");
                if (hasLinkage) {
                    res = ctx.gateway().updateDanmakuLinkage(
                            ctx.obsBackendUrl(),
                            boolOrNull(args.get("pkForwardingEnabled")),
                            boolOrNull(args.get("timerLinkageEnabled")),
                            intOrNull(args.get("giftTimerDeltaSeconds")),
                            (Map<String, Integer>) args.get("keywordTimerRules")
                    );
                }
                return new ToolExecutionResult("已更新弹幕过滤与联动策略（" + compactMapSummary(args) + "）", res);
            }
        };
    }

    // ==================== 10. danmaku_connection ====================

    private ObsToolDefinition buildDanmakuConnectionTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("danmaku_connection")
                .description("【高风险】连接、切换或断开直播间弹幕流（B站/斗鱼），必须经由主播审批确认。Cookie 仅透传给后端且绝不落库明文。")
                .parameters(JsonObjectSchema.builder()
                        .addEnumProperty("action", List.of("connect", "disconnect"), "connect（连接或切换房间）或 disconnect（断开连接）。")
                        .addEnumProperty("platform", List.of("bilibili", "douyu", "mock"), "直播平台：bilibili、douyu 或 mock。")
                        .addStringProperty("roomId", "目标直播间房间号（支持短号，后端自动解析）。")
                        .addStringProperty("cookie", "可选：B 站浏览器 Cookie（含 buvid3 / SESSDATA），绝不会记录到日志。")
                        .required("action")
                        .build())
                .build();

        return new AbstractObsTool("danmaku_connection", "连接或断开直播间弹幕", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                String action = str(rawArgs.get("action"), "").toLowerCase(Locale.ROOT);
                if (!Set.of("connect", "disconnect").contains(action)) {
                    throw new IllegalArgumentException("danmaku_connection 的 action 必须为 connect 或 disconnect");
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("action", action);

                if ("connect".equals(action)) {
                    String platform = strOrNull(rawArgs.get("platform"));
                    if (platform != null) {
                        platform = platform.toLowerCase(Locale.ROOT);
                        if (!VALID_PLATFORMS.contains(platform)) {
                            throw new IllegalArgumentException("platform 必须为 bilibili、douyu 或 mock");
                        }
                        out.put("platform", platform);
                    }
                    String roomId = strOrNull(rawArgs.get("roomId"));
                    if (roomId != null) {
                        if (!roomId.matches("^[0-9A-Za-z_-]{1,32}$")) {
                            throw new IllegalArgumentException("roomId 格式不合法：" + roomId);
                        }
                        out.put("roomId", roomId);
                    }
                    String cookie = strOrNull(rawArgs.get("cookie"));
                    if (cookie != null) {
                        out.put("cookie", cookie);
                    }
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.HIGH;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                if ("disconnect".equals(args.get("action"))) {
                    return "【高风险】立即断开当前直播间弹幕流连接";
                }
                String platform = str(args.get("platform"), "当前平台");
                String roomId = str(args.get("roomId"), "当前房间");
                boolean hasCookie = args.containsKey("cookie");
                return "【高风险】连接/切换直播间弹幕流（平台：" + platform + "，房间号：" + roomId
                        + (hasCookie ? "，附带已脱敏 Cookie 凭证" : "") + "）";
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(sanitizeArgsForAudit(args));
            }

            @Override
            public Map<String, Object> sanitizeArgsForAudit(Map<String, Object> normalizedArgs) {
                Map<String, Object> safe = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : normalizedArgs.entrySet()) {
                    if ("cookie".equalsIgnoreCase(e.getKey())) {
                        safe.put("cookieProvided", true);
                    } else {
                        safe.put(e.getKey(), e.getValue());
                    }
                }
                return safe;
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                if ("disconnect".equals(args.get("action"))) {
                    Map<String, Object> res = ctx.gateway().disconnectDanmaku(ctx.obsBackendUrl());
                    return new ToolExecutionResult("已断开直播间弹幕连接", res);
                }
                Map<String, Object> res = ctx.gateway().connectDanmaku(
                        ctx.obsBackendUrl(),
                        strOrNull(args.get("platform")),
                        strOrNull(args.get("roomId")),
                        strOrNull(args.get("cookie"))
                );
                return new ToolExecutionResult(
                        "已发起直播间弹幕连接（平台=" + res.get("platform") + "，房间=" + res.get("roomId") + "）",
                        res
                );
            }
        };
    }

    // ==================== 11. danmaku_send_mock ====================

    private ObsToolDefinition buildDanmakuSendMockTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("danmaku_send_mock")
                .description("发送单条模拟测试弹幕/礼物弹幕（支持随机或自定义文案、昵称、粉丝牌），或开关本地自动弹幕压测流。")
                .parameters(JsonObjectSchema.builder()
                        .addBooleanProperty("random", "为 true 时发送随机生成的模拟弹幕。")
                        .addStringProperty("content", "自定义弹幕正文。")
                        .addStringProperty("username", "自定义发送者昵称。")
                        .addStringProperty("badgeName", "粉丝勋章名称。")
                        .addIntegerProperty("badgeLevel", "粉丝勋章等级（0~200）。")
                        .addBooleanProperty("isGift", "是否为礼物弹幕。")
                        .addBooleanProperty("streamEnabled", "可选：true 开启自动模拟弹幕流，false 停止自动模拟弹幕流。")
                        .addIntegerProperty("intervalMillis", "自动弹幕流发送间隔（毫秒，300~30000）。")
                        .build())
                .build();

        return new AbstractObsTool("danmaku_send_mock", "发送模拟弹幕或控制压测流", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                Map<String, Object> out = new LinkedHashMap<>();
                Boolean streamEnabled = boolOrNull(rawArgs.get("streamEnabled"));
                if (streamEnabled != null) {
                    out.put("streamEnabled", streamEnabled);
                    Long interval = longOrNull(rawArgs.get("intervalMillis"));
                    if (interval != null) {
                        if (interval < 300 || interval > 30000) {
                            throw new IllegalArgumentException("intervalMillis 必须在 300~30000 之间");
                        }
                        out.put("intervalMillis", interval);
                    }
                }
                Boolean random = boolOrNull(rawArgs.get("random"));
                String content = strOrNull(rawArgs.get("content"));
                String username = strOrNull(rawArgs.get("username"));
                if (random != null) out.put("random", random);
                if (content != null) out.put("content", content);
                if (username != null) out.put("username", username);
                String badgeName = strOrNull(rawArgs.get("badgeName"));
                if (badgeName != null) out.put("badgeName", badgeName);
                Integer badgeLevel = intOrNull(rawArgs.get("badgeLevel"));
                if (badgeLevel != null) out.put("badgeLevel", Math.max(0, Math.min(200, badgeLevel)));
                Boolean isGift = boolOrNull(rawArgs.get("isGift"));
                if (isGift != null) out.put("isGift", isGift);

                if (out.isEmpty()) {
                    out.put("random", true);
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                if (args.containsKey("streamEnabled")) {
                    return Boolean.TRUE.equals(args.get("streamEnabled"))
                            ? "开启本地模拟弹幕流"
                            : "停止本地模拟弹幕流";
                }
                return "发送一条模拟弹幕至 OBS 预览画面";
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                Map<String, Object> res = Map.of();
                List<String> notes = new ArrayList<>();
                if (args.containsKey("streamEnabled")) {
                    boolean enabled = Boolean.TRUE.equals(args.get("streamEnabled"));
                    res = ctx.gateway().toggleMockStream(ctx.obsBackendUrl(), enabled, longOrNull(args.get("intervalMillis")));
                    notes.add(enabled ? "已开启自动模拟弹幕流" : "已停止自动模拟弹幕流");
                }
                boolean sendSingle = !args.containsKey("streamEnabled")
                        || args.containsKey("content")
                        || Boolean.TRUE.equals(args.get("random"));
                if (sendSingle) {
                    res = ctx.gateway().sendMockDanmaku(ctx.obsBackendUrl(), args);
                    notes.add(Boolean.TRUE.equals(args.get("isGift")) ? "已发送模拟礼物弹幕" : "已发送模拟弹幕");
                }
                return new ToolExecutionResult(String.join("；", notes), res);
            }
        };
    }

    // ==================== 12. music_configure ====================

    private ObsToolDefinition buildMusicConfigureTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("music_configure")
                .description("配置网易云音乐监听模块：切换模式（MODE_A 窗口标题监听 / MODE_B 本地接口轮询）、开关歌词显示、修改本地 API 地址或轮询间隔、立即轮询、清理缓存或推送测试歌曲。")
                .parameters(JsonObjectSchema.builder()
                        .addEnumProperty("listenerMode", List.of("MODE_A", "MODE_B"), "音乐监听模式：MODE_A（Windows 窗口标题监听）或 MODE_B（本地 API 轮询）。")
                        .addStringProperty("localApiUrl", "模式 B 下的本地歌曲 API 地址（http/https）。")
                        .addBooleanProperty("lyricsEnabled", "是否显示实时歌词。")
                        .addIntegerProperty("pollIntervalMillis", "轮询间隔（毫秒，500~60000）。")
                        .addBooleanProperty("clearCache", "为 true 时清空歌曲封面与歌词缓存。")
                        .addBooleanProperty("pollNow", "为 true 时立即触发一次歌曲状态拉取。")
                        .addProperty("testTrack", JsonObjectSchema.builder()
                                .description("推送模拟测试歌曲对象（songName/artist/album/coverUrl/duration/progress/isPlaying/lyric）。")
                                .additionalProperties(true).build())
                        .build())
                .build();

        return new AbstractObsTool("music_configure", "配置网易云音乐挂件", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                Map<String, Object> out = new LinkedHashMap<>();
                String mode = strOrNull(rawArgs.get("listenerMode"));
                if (mode != null) {
                    mode = switch (mode.toUpperCase(Locale.ROOT)) {
                        case "A", "MODE_A", "WINDOW" -> "MODE_A";
                        case "B", "MODE_B", "LOCAL_API", "API", "HTTP" -> "MODE_B";
                        default -> mode.toUpperCase(Locale.ROOT);
                    };
                    if (!VALID_MUSIC_MODES.contains(mode)) {
                        throw new IllegalArgumentException("listenerMode 必须为 MODE_A 或 MODE_B");
                    }
                    out.put("listenerMode", mode);
                }
                String apiUrl = strOrNull(rawArgs.get("localApiUrl"));
                if (apiUrl != null) {
                    out.put("localApiUrl", apiUrl);
                }
                Boolean lyrics = boolOrNull(rawArgs.get("lyricsEnabled"));
                if (lyrics != null) out.put("lyricsEnabled", lyrics);

                Long pollMs = longOrNull(rawArgs.get("pollIntervalMillis"));
                if (pollMs != null) {
                    if (pollMs < 500 || pollMs > 60000) {
                        throw new IllegalArgumentException("pollIntervalMillis 必须在 500~60000 之间");
                    }
                    out.put("pollIntervalMillis", pollMs);
                }
                if (Boolean.TRUE.equals(boolOrNull(rawArgs.get("clearCache")))) {
                    out.put("clearCache", true);
                }
                if (Boolean.TRUE.equals(boolOrNull(rawArgs.get("pollNow")))) {
                    out.put("pollNow", true);
                }
                if (rawArgs.get("testTrack") instanceof Map<?, ?> map && !map.isEmpty()) {
                    out.put("testTrack", copyStringKeyMap(map));
                }
                if (out.isEmpty()) {
                    throw new IllegalArgumentException("music_configure 至少需要提供一个配置或操作参数");
                }
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                return "更新网易云音乐监听配置：" + compactMapSummary(args);
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            @SuppressWarnings("unchecked")
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                Map<String, Object> res = Map.of();
                List<String> notes = new ArrayList<>();

                boolean hasConfig = args.containsKey("listenerMode")
                        || args.containsKey("localApiUrl")
                        || args.containsKey("lyricsEnabled")
                        || args.containsKey("pollIntervalMillis");
                if (hasConfig) {
                    res = ctx.gateway().configureMusic(
                            ctx.obsBackendUrl(),
                            strOrNull(args.get("listenerMode")),
                            strOrNull(args.get("localApiUrl")),
                            boolOrNull(args.get("lyricsEnabled")),
                            longOrNull(args.get("pollIntervalMillis"))
                    );
                    notes.add("音乐监听参数已更新");
                }
                if (Boolean.TRUE.equals(args.get("clearCache"))) {
                    res = ctx.gateway().clearMusicCache(ctx.obsBackendUrl());
                    notes.add("已清空歌曲缓存");
                }
                if (Boolean.TRUE.equals(args.get("pollNow"))) {
                    res = ctx.gateway().pollMusicNow(ctx.obsBackendUrl());
                    notes.add("已立即轮询当前歌曲");
                }
                if (args.get("testTrack") instanceof Map<?, ?> track) {
                    res = ctx.gateway().pushTestTrack(ctx.obsBackendUrl(), (Map<String, Object>) track);
                    notes.add("已推送测试歌曲");
                }
                return new ToolExecutionResult(String.join("；", notes), res);
            }
        };
    }

    // ==================== 13. preset_save_current ====================

    private ObsToolDefinition buildPresetSaveCurrentTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("preset_save_current")
                .description("抓取当前 OBS 全模块配置快照（自动剔除 B 站 Cookie 等敏感信息）并保存/覆盖到当前登录用户的 Supabase 云端预设库。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("presetName", "预设名称（1~80 字符，如“极简游戏模式”、“周末PK派对”）。")
                        .addStringProperty("description", "可选：预设简介说明（不超过 300 字符）。")
                        .required("presetName")
                        .build())
                .build();

        return new AbstractObsTool("preset_save_current", "保存当前 OBS 配置为云端预设", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                String name = strOrNull(rawArgs.get("presetName"));
                if (name == null || name.length() > 80) {
                    throw new IllegalArgumentException("presetName 不能为空且长度不能超过 80 字符");
                }
                String desc = str(rawArgs.get("description"), "");
                if (desc.length() > 300) {
                    throw new IllegalArgumentException("description 长度不能超过 300 字符");
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("presetName", name);
                if (!desc.isEmpty()) out.put("description", desc);
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.LOW;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                return "将当前 OBS 配置保存为云端预设「" + args.get("presetName") + "」（自动脱敏，不含 Cookie）";
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                if (ctx.supabaseClient() == null || ctx.accessToken() == null || ctx.accessToken().isBlank()) {
                    throw new IllegalStateException("未检测到已登录的 Supabase 会话，无法保存云端预设。");
                }
                Map<String, Object> snapshot = ctx.gateway().captureSanitizedSnapshot(ctx.obsBackendUrl());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("user_id", ctx.userId());
                row.put("preset_name", args.get("presetName"));
                row.put("description", str(args.get("description"), ""));
                row.put("config_snapshot", snapshot);
                Map<String, Object> saved = ctx.supabaseClient().upsertPreset(ctx.accessToken(), row);
                return new ToolExecutionResult("已将当前 OBS 脱敏配置保存为云端预设「" + args.get("presetName") + "」", saved);
            }
        };
    }

    // ==================== 14. preset_apply ====================

    private ObsToolDefinition buildPresetApplyTool() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("preset_apply")
                .description("【高风险】从当前用户的 Supabase 云端预设库读取指定预设并批量覆盖 OBS 多个模块的当前配置，必须经由主播审批确认后执行。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("presetId", "云端预设 ID（UUID，与 presetName 至少填一项）。")
                        .addStringProperty("presetName", "云端预设名称（与 presetId 至少填一项）。")
                        .build())
                .build();

        return new AbstractObsTool("preset_apply", "一键应用云端场景预设", spec) {
            @Override
            public Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs) {
                String id = strOrNull(rawArgs.get("presetId"));
                String name = strOrNull(rawArgs.get("presetName"));
                if (id == null && name == null) {
                    throw new IllegalArgumentException("preset_apply 必须提供 presetId 或 presetName 之一");
                }
                Map<String, Object> out = new LinkedHashMap<>();
                if (id != null) out.put("presetId", id);
                if (name != null) out.put("presetName", name);
                return out;
            }

            @Override
            public ToolRiskLevel resolveRiskLevel(Map<String, Object> args) {
                return ToolRiskLevel.HIGH;
            }

            @Override
            public String describeImpact(Map<String, Object> args) {
                String label = args.containsKey("presetName")
                        ? "「" + args.get("presetName") + "」"
                        : "ID=" + args.get("presetId");
                return "【高风险】应用云端预设 " + label + "，将批量覆盖 OBS 视觉、计时器、PK、弹幕过滤及音乐配置";
            }

            @Override
            public String summarizeArgs(Map<String, Object> args) {
                return compactMapSummary(args);
            }

            @Override
            @SuppressWarnings("unchecked")
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext ctx) {
                if (ctx.supabaseClient() == null || ctx.accessToken() == null || ctx.accessToken().isBlank()) {
                    throw new IllegalStateException("未检测到已登录的 Supabase 会话，无法读取云端预设。");
                }
                Optional<Map<String, Object>> found = args.containsKey("presetId")
                        ? ctx.supabaseClient().findPresetById(ctx.accessToken(), ctx.userId(), args.get("presetId").toString())
                        : ctx.supabaseClient().findPresetByName(ctx.accessToken(), ctx.userId(), args.get("presetName").toString());

                Map<String, Object> preset = found.orElseThrow(() ->
                        new IllegalArgumentException("未找到指定的云端预设：" + compactMapSummary(args)));

                Map<String, Object> snapshot = preset.get("config_snapshot") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
                Map<String, Object> applied = ctx.gateway().applySnapshot(ctx.obsBackendUrl(), snapshot);
                Map<String, Object> resultData = new LinkedHashMap<>();
                resultData.put("presetId", preset.get("id"));
                resultData.put("presetName", preset.get("preset_name"));
                resultData.putAll(applied);
                return new ToolExecutionResult(
                        "已应用云端预设「" + preset.get("preset_name") + "」，生效模块：" + applied.get("appliedSections"),
                        resultData
                );
            }
        };
    }

    // ==================== Base Class & Helpers ====================

    private abstract static class AbstractObsTool implements ObsToolDefinition {
        private final String name;
        private final String label;
        private final ToolSpecification specification;

        protected AbstractObsTool(String name, String label, ToolSpecification specification) {
            this.name = name;
            this.label = label;
            this.specification = specification;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String label() {
            return label;
        }

        @Override
        public ToolSpecification specification() {
            return specification;
        }
    }

    private static String str(Object v, String fallback) {
        if (v == null) return fallback;
        String s = v.toString().trim();
        return s.isEmpty() ? fallback : s;
    }

    private static String strOrNull(Object v) {
        if (v == null) return null;
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static Integer intOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(v.toString().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("参数必须是整数：" + v);
        }
    }

    private static int intOrDefault(Object v, int fallback) {
        Integer n = intOrNull(v);
        return n == null ? fallback : n;
    }

    private static Long longOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(v.toString().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("参数必须是整数：" + v);
        }
    }

    private static Boolean boolOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        String s = v.toString().trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s)) return true;
        if ("false".equals(s)) return false;
        throw new IllegalArgumentException("参数必须是布尔值 true/false：" + v);
    }

    private static List<String> toStringList(Object value) {
        List<String> list = new ArrayList<>();
        if (value instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null) {
                    String s = item.toString().trim();
                    if (!s.isEmpty()) list.add(s);
                }
            }
        }
        return list;
    }

    private static Map<String, Object> copyStringKeyMap(Map<?, ?> source) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : source.entrySet()) {
            if (e.getKey() != null) {
                out.put(e.getKey().toString(), e.getValue());
            }
        }
        return out;
    }

    private static String compactMapSummary(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return "无参数";
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Object> e : args.entrySet()) {
            String val = String.valueOf(e.getValue());
            if (val.length() > 48) {
                val = val.substring(0, 45) + "...";
            }
            parts.add(e.getKey() + "=" + val);
        }
        return String.join(", ", parts);
    }
}
