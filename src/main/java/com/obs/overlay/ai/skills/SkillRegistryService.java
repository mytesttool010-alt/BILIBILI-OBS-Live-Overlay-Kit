package com.obs.overlay.ai.skills;

import com.obs.overlay.ai.config.AiEnvLoader;
import com.obs.overlay.ai.model.AiModels.SkillDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 动态热加载 Skills 注册表。
 *
 * <p>自动扫描 {@code skills/<skill-name>/SKILL.md}（兼容回退扫描 {@code ai-assistant/skills/<skill-name>/SKILL.md}），
 * 使用 SnakeYAML 解析 YAML Frontmatter（name / description / triggers / recommendedTools）与 Markdown 指令正文，
 * 支持按需启用/禁用与运行时 {@link #rescan()} 实时热重载。
 */
@Service
public class SkillRegistryService {

    private static final Logger log = LoggerFactory.getLogger(SkillRegistryService.class);
    private static final Pattern FRONTMATTER_PATTERN = Pattern.compile("^---\\n([\\s\\S]*?)\\n---\\n?([\\s\\S]*)$");

    private final Path explicitSkillsDir;
    private volatile Snapshot snapshot = new Snapshot(Path.of("skills"), List.of(), List.of(), null);

    public record ParsedSkillDocument(
            String name,
            String description,
            List<String> triggers,
            List<String> recommendedTools,
            String instructions
    ) {
    }

    private record Snapshot(
            Path resolvedDir,
            List<SkillDefinition> skills,
            List<String> errors,
            String lastScannedAt
    ) {
    }

    @Autowired
    public SkillRegistryService(AiEnvLoader envLoader) {
        String configured = envLoader == null ? "" : envLoader.getConfiguredSkillsDir();
        this.explicitSkillsDir = (configured != null && !configured.isBlank())
                ? Path.of(configured).toAbsolutePath().normalize()
                : null;
        rescan();
    }

    public SkillRegistryService(Path explicitSkillsDir) {
        this.explicitSkillsDir = explicitSkillsDir == null ? null : explicitSkillsDir.toAbsolutePath().normalize();
        rescan();
    }

    /**
     * 立即重新扫描磁盘上的 {@code SKILL.md} 文件实现热加载。
     */
    public synchronized List<SkillDefinition> rescan() {
        Path targetDir = resolveSkillsDirectory();
        String scannedAt = Instant.now().toString();
        List<SkillDefinition> found = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        if (targetDir == null || !Files.isDirectory(targetDir)) {
            errors.add("Skills directory does not exist: " + (targetDir == null ? "skills" : targetDir));
            this.snapshot = new Snapshot(targetDir, List.of(), List.copyOf(errors), scannedAt);
            return List.of();
        }

        try (Stream<Path> children = Files.list(targetDir)) {
            List<Path> dirs = children.filter(Files::isDirectory).sorted().toList();
            for (Path dir : dirs) {
                Path skillFile = dir.resolve("SKILL.md");
                if (!Files.isRegularFile(skillFile)) {
                    continue;
                }
                String skillId = dir.getFileName().toString();
                try {
                    String raw = Files.readString(skillFile, StandardCharsets.UTF_8);
                    ParsedSkillDocument parsed = parseSkillMarkdown(raw, skillId);
                    found.add(new SkillDefinition(
                            skillId,
                            parsed.name(),
                            parsed.description(),
                            List.copyOf(parsed.triggers()),
                            List.copyOf(parsed.recommendedTools()),
                            parsed.instructions(),
                            skillFile.toAbsolutePath().normalize().toString(),
                            scannedAt
                    ));
                } catch (Exception ex) {
                    String err = "Failed to parse " + skillFile + ": " + ex.getMessage();
                    errors.add(err);
                    log.warn("[SkillRegistry] {}", err);
                }
            }
        } catch (IOException ex) {
            String err = "Failed to scan skills directory " + targetDir + ": " + ex.getMessage();
            errors.add(err);
            log.warn("[SkillRegistry] {}", err);
        }

        found.sort(Comparator.comparing(SkillDefinition::id));
        this.snapshot = new Snapshot(targetDir, List.copyOf(found), List.copyOf(errors), scannedAt);
        log.info("[SkillRegistry] Loaded {} skills from {}", found.size(), targetDir);
        return this.snapshot.skills();
    }

    public List<SkillDefinition> getAll() {
        return snapshot.skills();
    }

    public Map<String, Object> getMetadata() {
        Snapshot current = this.snapshot;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("skillsDir", current.resolvedDir() == null ? "" : current.resolvedDir().toString());
        meta.put("lastScannedAt", current.lastScannedAt());
        meta.put("errors", current.errors());
        meta.put("count", current.skills().size());
        return meta;
    }

    public List<SkillDefinition> getActiveSkills(Collection<String> enabledSkillIds, Collection<String> disabledSkillIds) {
        List<SkillDefinition> all = getAll();
        if (enabledSkillIds != null) {
            Set<String> allowed = new HashSet<>(enabledSkillIds);
            return all.stream()
                    .filter(s -> allowed.contains(s.id()) || allowed.contains(s.name()))
                    .toList();
        }
        if (disabledSkillIds != null && !disabledSkillIds.isEmpty()) {
            Set<String> blocked = new HashSet<>(disabledSkillIds);
            return all.stream()
                    .filter(s -> !blocked.contains(s.id()) && !blocked.contains(s.name()))
                    .toList();
        }
        return all;
    }

    public String buildSystemPromptSection(Collection<String> enabledSkillIds,
                                           Collection<String> disabledSkillIds,
                                           boolean freshScan) {
        if (freshScan) {
            rescan();
        }
        List<SkillDefinition> active = getActiveSkills(enabledSkillIds, disabledSkillIds);
        if (active.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## 已挂载动态扩展技能（Dynamic Skills）\n");
        sb.append("以下技能从 `skills/*/SKILL.md` 动态加载，请在识别到匹配意图时优先遵循其中编排流程：\n\n");

        for (SkillDefinition skill : active) {
            String triggers = skill.triggers().isEmpty() ? "按语义匹配" : String.join("、", skill.triggers());
            String tools = skill.recommendedTools().isEmpty() ? "全部可用工具" : String.join(", ", skill.recommendedTools());
            sb.append("### Skill: ").append(skill.name()).append(" (id: ").append(skill.id()).append(")\n");
            sb.append("- 说明：").append(skill.description().isEmpty() ? "无" : skill.description()).append("\n");
            sb.append("- 典型触发词：").append(triggers).append("\n");
            sb.append("- 推荐工具：").append(tools).append("\n\n");
            sb.append(skill.instructions()).append("\n\n");
        }
        return sb.toString().trim();
    }

    public static ParsedSkillDocument parseSkillMarkdown(String rawContent, String fallbackId) {
        String normalized = (rawContent == null ? "" : rawContent)
                .replace("\uFEFF", "")
                .replace("\r\n", "\n");
        Matcher matcher = FRONTMATTER_PATTERN.matcher(normalized);
        if (!matcher.matches()) {
            return new ParsedSkillDocument(fallbackId, "", List.of(), List.of(), normalized.trim());
        }

        String rawYaml = matcher.group(1);
        String body = matcher.group(2).trim();

        Yaml yaml = new Yaml();
        Object loadedObj = yaml.load(rawYaml);
        Map<?, ?> frontmatter = (loadedObj instanceof Map<?, ?> map) ? map : Map.of();

        String name = stringOrDefault(frontmatter.get("name"), fallbackId);
        String description = stringOrDefault(frontmatter.get("description"), "");
        List<String> triggers = toStringList(frontmatter.get("triggers"));
        List<String> recommendedTools = toStringList(frontmatter.get("recommendedTools"));

        return new ParsedSkillDocument(name, description, triggers, recommendedTools, body);
    }

    private Path resolveSkillsDirectory() {
        if (explicitSkillsDir != null) {
            return explicitSkillsDir;
        }
        Path rootSkills = Path.of("skills").toAbsolutePath().normalize();
        if (Files.isDirectory(rootSkills)) {
            return rootSkills;
        }
        Path legacySkills = Path.of("ai-assistant", "skills").toAbsolutePath().normalize();
        if (Files.isDirectory(legacySkills)) {
            return legacySkills;
        }
        return rootSkills;
    }

    private static String stringOrDefault(Object val, String fallback) {
        if (val == null) {
            return fallback;
        }
        String text = val.toString().trim();
        return text.isEmpty() ? fallback : text;
    }

    private static List<String> toStringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null) {
                    String s = item.toString().trim();
                    if (!s.isEmpty()) {
                        result.add(s);
                    }
                }
            }
        } else if (value instanceof String str && !str.isBlank()) {
            for (String token : str.split("[,，\\n]")) {
                String s = token.trim();
                if (!s.isEmpty()) {
                    result.add(s);
                }
            }
        }
        return result;
    }
}
