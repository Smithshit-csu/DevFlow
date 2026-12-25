package com.clicoding.skill;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技能仓库的测试。
 *
 * <p>用双参数 {@code scan(userDir, projectDir)} 而不是 {@code scan(workspaceRoot)} ——
 * 后者会读机器上真实的 {@code ~/.clicoding/skills}，测试结果就随环境漂移了。
 * 测试要的是确定性：两层目录都在临时目录里造。
 */
class SkillStoreTest {

    @TempDir
    Path userDir;

    @TempDir
    Path projectDir;

    private void writeSkill(Path dir, String fileName, String content) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(fileName), content);
    }

    private static String skill(String name, String description, String body) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n" + body + "\n";
    }

    // ------------------------------------------------------------------
    // frontmatter 解析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("正常技能：name/description 进元数据，正文原样保留")
    void parsesFrontmatterAndBody() throws Exception {
        writeSkill(userDir, "commit.md",
                skill("commit-style", "需要写提交信息时用", "提交信息格式是 Conventional Commits。"));

        SkillStore store = SkillStore.scan(userDir, projectDir);

        assertEquals(1, store.size());
        Skill s = store.find("commit-style").orElseThrow();
        assertEquals("commit-style", s.name());
        assertEquals("需要写提交信息时用", s.description());
        assertEquals("提交信息格式是 Conventional Commits。", s.body());
        assertEquals("/commit-style", s.commandName());
    }

    @Test
    @DisplayName("键大小写不敏感、值两侧空白去掉、值里允许再有冒号")
    void parsesLeniently() throws Exception {
        writeSkill(userDir, "a.md",
                "---\nNAME:  my-skill\nDescription: 见 https://example.com/x\n---\n正文");

        Skill s = SkillStore.scan(userDir, projectDir).find("my-skill").orElseThrow();
        assertEquals("见 https://example.com/x", s.description());
        assertEquals("正文", s.body());
    }

    @Test
    @DisplayName("文件名不是名字 —— 身份在 frontmatter 里")
    void nameComesFromFrontmatterNotFileName() throws Exception {
        writeSkill(userDir, "随便叫.md", skill("real-name", "描述", "正文"));

        assertTrue(SkillStore.scan(userDir, projectDir).find("real-name").isPresent());
        assertTrue(SkillStore.scan(userDir, projectDir).find("随便叫").isEmpty());
    }

    // ------------------------------------------------------------------
    // 坏文件降级
    // ------------------------------------------------------------------

    @Test
    @DisplayName("缺 frontmatter / 缺字段 / 正文为空 → 跳过并记录问题，不影响其余")
    void skipsBrokenFilesButKeepsGoing() throws Exception {
        writeSkill(userDir, "good.md", skill("good", "好技能", "正文"));
        writeSkill(userDir, "no-fm.md", "直接就是正文");
        writeSkill(userDir, "no-desc.md", skill("x", "", "正文"));
        writeSkill(userDir, "no-body.md", "---\nname: y\ndescription: d\n---\n");

        SkillStore store = SkillStore.scan(userDir, projectDir);

        assertEquals(1, store.size(), "只有好的那条活下来");
        assertEquals(3, store.problems().size(), "三条坏的都要报 —— 静默吞错是最难查的");
        for (String problem : store.problems()) {
            assertTrue(problem.contains("跳过") || problem.contains("已跳过"), problem);
        }
    }

    @Test
    @DisplayName("frontmatter 未闭合也算坏文件")
    void rejectsUnclosedFrontmatter() throws Exception {
        writeSkill(userDir, "bad.md", "---\nname: x\ndescription: d\n正文没有闭合标记");

        SkillStore store = SkillStore.scan(userDir, projectDir);

        assertEquals(0, store.size());
        assertTrue(store.problems().get(0).contains("闭合"), store.problems().get(0));
    }

    // ------------------------------------------------------------------
    // 两层覆盖
    // ------------------------------------------------------------------

    @Test
    @DisplayName("同名时项目级覆盖用户级，且把『改了没生效』的悬案说破")
    void projectLevelOverridesUserLevel() throws Exception {
        writeSkill(userDir, "style.md", skill("style", "用户级描述", "用户级正文"));
        writeSkill(projectDir, "style.md", skill("style", "项目级描述", "项目级正文"));

        SkillStore store = SkillStore.scan(userDir, projectDir);

        assertEquals(1, store.size(), "同名只留一条");
        Skill s = store.find("style").orElseThrow();
        assertEquals("项目级正文", s.body(), "生效的必须是项目级");
        // 覆盖是预期行为，但要让用户知道最终生效的是哪份
        assertEquals(1, store.problems().size());
        assertTrue(store.problems().get(0).contains("覆盖"), store.problems().get(0));
    }

    @Test
    @DisplayName("不同名的两层技能共存，按名字排序（输出稳定 → prompt 缓存友好）")
    void mergesLayersAndSortsByName() throws Exception {
        writeSkill(userDir, "b.md", skill("beta", "b", "正文b"));
        writeSkill(userDir, "a.md", skill("alpha", "a", "正文a"));
        writeSkill(projectDir, "g.md", skill("gamma", "g", "正文g"));

        SkillStore store = SkillStore.scan(userDir, projectDir);

        assertEquals(3, store.size());
        assertEquals("alpha", store.all().get(0).name());
        assertEquals("beta", store.all().get(1).name());
        assertEquals("gamma", store.all().get(2).name());
        assertTrue(store.problems().isEmpty());
    }

    @Test
    @DisplayName("两层目录都不存在是常态（还没有技能），不是错误")
    void missingDirectoriesAreSilent() {
        SkillStore store = SkillStore.scan(userDir.resolve("nope"), projectDir.resolve("nope"));

        assertEquals(0, store.size());
        assertTrue(store.problems().isEmpty());
    }

    // ------------------------------------------------------------------
    // find
    // ------------------------------------------------------------------

    @Test
    @DisplayName("find 大小写不敏感、容忍前导斜杠")
    void findIsForgiving() throws Exception {
        writeSkill(userDir, "x.md", skill("commit-style", "d", "b"));

        SkillStore store = SkillStore.scan(userDir, projectDir);
        assertTrue(store.find("commit-style").isPresent());
        assertTrue(store.find("COMMIT-STYLE").isPresent());
        assertTrue(store.find("/commit-style").isPresent());
        assertTrue(store.find("  commit-style  ").isPresent());
        assertTrue(store.find("nope").isEmpty());
        assertTrue(store.find(null).isEmpty());
    }

    @Test
    @DisplayName("isUserLevel 按来源目录区分展示层级")
    void distinguishesLevelBySource() throws Exception {
        writeSkill(userDir, "u.md", skill("user-skill", "d", "b"));
        writeSkill(projectDir, "p.md", skill("project-skill", "d", "b"));

        SkillStore store = SkillStore.scan(userDir, projectDir);
        assertTrue(store.isUserLevel(store.find("user-skill").orElseThrow()));
        assertTrue(!store.isUserLevel(store.find("project-skill").orElseThrow()));
    }
}
