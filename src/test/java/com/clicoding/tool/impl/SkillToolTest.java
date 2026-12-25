package com.clicoding.tool.impl;

import com.clicoding.skill.SkillStore;
import com.clicoding.tool.ToolResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * skill 工具的测试 —— 模型侧的技能加载路径。
 *
 * <p>人触发（{@code /skill-name}）走的是命令对象，模型触发走的是这里：
 * 拿到名字、返回正文、名字不对时把可用清单交回去。
 */
class SkillToolTest {

    @TempDir
    Path userDir;

    @TempDir
    Path projectDir;

    /** 按 name/description/body 三元组建技能（都写进项目级目录；两层覆盖另有 SkillStoreTest 测） */
    private SkillTool toolWith(String... skills) throws Exception {
        Files.createDirectories(projectDir);
        for (int i = 0; i < skills.length; i += 3) {
            Files.writeString(projectDir.resolve("skill" + i + ".md"),
                    "---\nname: " + skills[i]
                            + "\ndescription: " + skills[i + 1]
                            + "\n---\n" + skills[i + 2] + "\n");
        }
        return new SkillTool(SkillStore.scan(userDir, projectDir));
    }

    @Test
    @DisplayName("按名字加载：返回的是技能正文，原样不动")
    void returnsBody() throws Exception {
        SkillTool tool = toolWith("commit-style", "写提交信息时用", "格式：Conventional Commits");

        ToolResult result = tool.execute(Map.of("name", "commit-style"));

        assertTrue(result.success(), result.content());
        assertEquals("格式：Conventional Commits", result.content());
    }

    @Test
    @DisplayName("名字大小写不敏感、容忍前导斜杠 —— 模型抄命令名过来很常见")
    void acceptsLooseName() throws Exception {
        SkillTool tool = toolWith("commit-style", "d", "body");

        assertTrue(tool.execute(Map.of("name", "/COMMIT-STYLE")).success());
    }

    @Test
    @DisplayName("未知技能：报错并列出可用清单 —— 让模型看着清单改，而不是瞎试")
    void unknownSkillListsAvailable() throws Exception {
        SkillTool tool = toolWith("commit-style", "d", "b", "code-style", "d2", "b2");

        ToolResult result = tool.execute(Map.of("name", "nope"));

        assertFalse(result.success());
        assertTrue(result.content().contains("nope"), result.content());
        assertTrue(result.content().contains("commit-style"), result.content());
        assertTrue(result.content().contains("code-style"), result.content());
    }

    @Test
    @DisplayName("缺 name 参数也报错，并同样带上清单")
    void missingNameIsError() throws Exception {
        SkillTool tool = toolWith("commit-style", "d", "b");

        ToolResult result = tool.execute(Map.of());

        assertFalse(result.success());
        assertTrue(result.content().contains("name"), result.content());
        assertTrue(result.content().contains("commit-style"), result.content());
    }

    @Test
    @DisplayName("一个技能都没有时，清单显示（无）而不是空字符串")
    void emptyStoreIsExplicit() throws Exception {
        SkillTool tool = new SkillTool(SkillStore.scan(userDir.resolve("none"),
                projectDir.resolve("none")));

        ToolResult result = tool.execute(Map.of("name", "x"));

        assertFalse(result.success());
        assertTrue(result.content().contains("（无）"), result.content());
    }

    @Test
    @DisplayName("description 动态列技能清单 —— 模型靠它决定要不要加载")
    void descriptionListsSkills() throws Exception {
        SkillTool tool = toolWith("commit-style", "写提交信息时用", "b");

        String description = tool.description();

        assertTrue(description.contains("commit-style"), description);
        assertTrue(description.contains("写提交信息时用"), description);
    }

    @Test
    @DisplayName("空技能表时 description 明说没有，而不是留一段悬空的『可用技能：』")
    void descriptionSaysNoneWhenEmpty() throws Exception {
        SkillTool tool = new SkillTool(SkillStore.scan(userDir.resolve("none"),
                projectDir.resolve("none")));

        assertTrue(tool.description().contains("没有可用技能"), tool.description());
    }

    @Test
    @DisplayName("只读、无副作用 —— 可以进 ToolRunner 的并发批")
    void isReadOnlyAndStateless() throws Exception {
        SkillTool tool = toolWith("s", "d", "b");

        assertTrue(tool.isReadOnly());
        assertTrue(tool.isReadOnly(Map.of("name", "s")));
        // 两次调用结果一致（无状态）—— 并发安全的前提
        assertEquals(tool.execute(Map.of("name", "s")).content(),
                tool.execute(Map.of("name", "s")).content());
    }

    @Test
    @DisplayName("工具名是 skill，参数 schema 声明 name 必填")
    void nameAndSchema() throws Exception {
        SkillTool tool = toolWith("s", "d", "b");

        assertEquals("skill", tool.name());
        Map<String, Object> schema = tool.parameterSchema();
        assertTrue(schema.toString().contains("name"), schema.toString());
    }
}
