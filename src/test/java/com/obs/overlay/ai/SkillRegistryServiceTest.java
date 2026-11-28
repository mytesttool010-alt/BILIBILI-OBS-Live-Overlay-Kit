package com.obs.overlay.ai;

import com.obs.overlay.ai.model.AiModels.SkillDefinition;
import com.obs.overlay.ai.skills.SkillRegistryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class SkillRegistryServiceTest {

    @Test
    @DisplayName("自动扫描项目根目录 skills/ 下的 3 个预置技能并完整解析 YAML Frontmatter")
    void loadsThreePrebuiltSkillsFromWorkspace() {
        SkillRegistryService registry = new SkillRegistryService(Path.of("skills"));
        List<SkillDefinition> skills = registry.getAll();

        assertEquals(3, skills.size(), "应扫描到 3 个预置技能");
        Set<String> ids = skills.stream().map(SkillDefinition::id).collect(Collectors.toSet());
        assertEquals(Set.of("obs-theme-stylist", "pk-host-director", "danmaku-moderator"), ids);

        SkillDefinition stylist = skills.stream()
                .filter(s -> "obs-theme-stylist".equals(s.id()))
                .findFirst()
                .orElseThrow();
        assertEquals("obs-theme-stylist", stylist.name());
        assertFalse(stylist.description().isBlank());
        assertTrue(stylist.triggers().contains("极简模式"));
        assertTrue(stylist.recommendedTools().contains("overlay_update_visual"));
        assertTrue(stylist.instructions().contains("OBS 直播视觉造型师指南"));
    }

    @Test
    @DisplayName("按 disabledSkillIds 精准过滤并渲染 Dynamic Skills 提示词段落")
    void filtersSkillsAndBuildsPromptSection() {
        SkillRegistryService registry = new SkillRegistryService(Path.of("skills"));

        // 不禁用任何技能时包含全部 3 个技能
        String allSkills = registry.buildSystemPromptSection(null, false);
        assertTrue(allSkills.contains("## 已挂载动态扩展技能（Dynamic Skills）"));
        assertTrue(allSkills.contains("obs-theme-stylist"));
        assertTrue(allSkills.contains("pk-host-director"));
        assertTrue(allSkills.contains("danmaku-moderator"));

        // 禁用 obs-theme-stylist
        String withoutStylist = registry.buildSystemPromptSection(List.of("obs-theme-stylist"), false);
        assertFalse(withoutStylist.contains("obs-theme-stylist"));
        assertTrue(withoutStylist.contains("pk-host-director"));
        assertTrue(withoutStylist.contains("danmaku-moderator"));

        // 全部禁用时返回空字符串
        String none = registry.buildSystemPromptSection(
                List.of("obs-theme-stylist", "pk-host-director", "danmaku-moderator"), false);
        assertEquals("", none);
    }

    @Test
    @DisplayName("运行时修改或新增 SKILL.md 后调用 rescan() 实时热重载生效")
    void rescanHotReloadsAddedAndModifiedSkills(@TempDir Path tempDir) throws Exception {
        Path firstSkillDir = Files.createDirectories(tempDir.resolve("alpha-skill"));
        Files.writeString(firstSkillDir.resolve("SKILL.md"), """
                ---
                name: alpha-skill
                description: 初始描述 v1
                triggers:
                  - 测试触发一
                recommendedTools:
                  - obs_get_all_status
                ---
                # Alpha v1
                执行第一步操作。
                """, StandardCharsets.UTF_8);

        SkillRegistryService registry = new SkillRegistryService(tempDir);
        assertEquals(1, registry.getAll().size());
        assertEquals("初始描述 v1", registry.getAll().get(0).description());

        // 运行时修改旧技能并新增第二个技能
        Files.writeString(firstSkillDir.resolve("SKILL.md"), """
                ---
                name: alpha-skill
                description: 热更新描述 v2
                triggers:
                  - 测试触发一
                  - 测试触发二
                recommendedTools:
                  - obs_get_all_status
                  - timer_control
                ---
                # Alpha v2
                已热更新的新指令。
                """, StandardCharsets.UTF_8);

        Path secondSkillDir = Files.createDirectories(tempDir.resolve("beta-director"));
        Files.writeString(secondSkillDir.resolve("SKILL.md"), """
                ---
                name: beta-director
                description: 新增热加载导演技能
                triggers:
                  - 切换舞台
                recommendedTools:
                  - overlay_update_visual
                ---
                # Beta 导演
                立即调整舞台填充模式。
                """, StandardCharsets.UTF_8);

        List<SkillDefinition> rescanned = registry.rescan();
        assertEquals(2, rescanned.size());

        SkillDefinition alpha = rescanned.stream().filter(s -> "alpha-skill".equals(s.id())).findFirst().orElseThrow();
        assertEquals("热更新描述 v2", alpha.description());
        assertEquals(2, alpha.triggers().size());
        assertTrue(alpha.instructions().contains("已热更新的新指令"));

        SkillDefinition beta = rescanned.stream().filter(s -> "beta-director".equals(s.id())).findFirst().orElseThrow();
        assertEquals("新增热加载导演技能", beta.description());
        assertEquals(List.of("overlay_update_visual"), beta.recommendedTools());
    }
}
