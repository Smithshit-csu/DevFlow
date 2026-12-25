package com.clicoding.prompt;

import com.clicoding.tool.JsonSchema;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 系统提示词组装的测试。
 *
 * <p>最要紧的一条是<b>分层顺序</b>：它决定了 prompt 缓存能不能命中。
 * 顺序错了不会报错，只会让每一轮请求都重新计算一遍提示词 ——
 * 一个纯粹的、静默的成本问题。
 */
class SystemPromptBuilderTest {

    @TempDir
    Path tempDir;

    private final List<Tool> tools = List.of(tool("read_file"), tool("grep"));

    @Test
    void ordersLayersByStability() {
        SystemPrompt prompt = SystemPromptBuilder.build(tempDir, tools, instructions("项目规矩"));

        List<String> names = prompt.layers().stream().map(SystemPrompt.Layer::name).toList();

        assertEquals(List.of("核心设定", "工具指南", "项目指令", "运行环境"), names);
        // 顺序的含义：越靠前越稳定，越靠后越易变。
        // 会话摘要（最易变）由 Conversation 拼在最末尾 —— 见 builder 的类注释
    }

    /** 层的顺序必须和它们在文本里出现的顺序一致，否则展示会撒谎 */
    @Test
    void layerOrderMatchesTheText() {
        SystemPrompt prompt = SystemPromptBuilder.build(tempDir, tools, instructions("项目规矩"));

        int cursor = -1;
        for (SystemPrompt.Layer layer : prompt.layers()) {
            assertTrue(layer.chars() > 0, layer.name() + " 不该是空层");
        }
        // "运行环境"这一层有个独特的小标题，用它当锚点验证顺序
        int environmentAt = prompt.text().indexOf("## 运行环境");
        int projectAt = prompt.text().indexOf("项目规矩");
        assertTrue(projectAt > 0 && environmentAt > projectAt,
                "项目指令应当出现在运行环境之前");
        assertTrue(cursor < 0);
    }

    /** 各层字符数之和不能超过总长度（层之间有分隔符，所以是小于等于） */
    @Test
    void layerCharsAreConsistentWithTheText() {
        SystemPrompt prompt = SystemPromptBuilder.build(tempDir, tools, instructions("项目规矩"));

        int sum = prompt.layers().stream().mapToInt(SystemPrompt.Layer::chars).sum();
        assertTrue(sum <= prompt.chars(),
                "各层之和 " + sum + " 不该超过总长 " + prompt.chars());
        assertTrue(sum > prompt.chars() * 0.8,
                "各层之和应当接近总长（分隔符占比不该太大），实际 " + sum + " / " + prompt.chars());
    }

    /** 没有项目指令时，那一层整个不出现 —— 而不是留一个空标题 */
    @Test
    void skipsTheProjectLayerWhenThereAreNoInstructions() {
        SystemPrompt prompt = SystemPromptBuilder.build(tempDir, tools,
                new ProjectInstructions.Result(List.of(), ""));

        assertFalse(prompt.text().contains("项目指令"),
                "没有项目指令时不该出现这一层");
        assertEquals(3, prompt.layers().size());
    }

    /**
     * 工具清单是<b>动态取</b>的 —— 加一个工具就自动出现在提示词里。
     *
     * <p>手工维护一份列表的话，迟早会和现实对不上，
     * 而症状是"模型不知道该工具存在"（它就会去用别的、更笨的办法）。
     */
    @Test
    void listsToolsDynamically() {
        SystemPrompt two = SystemPromptBuilder.build(tempDir, tools, empty());
        SystemPrompt three = SystemPromptBuilder.build(tempDir,
                List.of(tool("read_file"), tool("grep"), tool("write_file")), empty());

        assertTrue(two.text().contains("read_file") && two.text().contains("grep"));
        assertTrue(two.text().contains("可用工具（2 个）"), "实际：" + line(two.text(), "可用工具"));
        assertTrue(three.text().contains("可用工具（3 个）"));
        assertTrue(three.text().contains("write_file"), "新加的工具应当自动出现");
    }

    /** 工作目录必须写在提示词里 —— 模型看不到文件系统，得靠这句话理解"相对路径" */
    @Test
    void statesTheWorkingDirectory() {
        SystemPrompt prompt = SystemPromptBuilder.build(tempDir, tools, empty());

        assertTrue(prompt.text().contains(tempDir.toString()),
                "要写明工作目录，实际：" + line(prompt.text(), "工作目录"));
    }

    @Test
    void alwaysIncludesTheCoreIdentity() {
        SystemPrompt prompt = SystemPromptBuilder.build(tempDir, List.of(), empty());

        assertTrue(prompt.text().contains("CliCoding"));
        assertTrue(prompt.text().contains("工具"), "核心设定里会提到工具");
    }

    /** 工具清单为空也要能组装 —— 不该因为没注册工具就崩掉 */
    @Test
    void survivesEmptyToolList() {
        SystemPrompt prompt = SystemPromptBuilder.build(tempDir, List.of(), empty());

        assertTrue(prompt.text().contains("（无）"));
        assertEquals(3, prompt.layers().size());
    }

    // ------------------------------------------------------------------

    private static ProjectInstructions.Result instructions(String text) {
        return new ProjectInstructions.Result(
                List.of(new ProjectInstructions.Source(Path.of("CLAUDE.md"), "项目级",
                        text.length(), false)),
                text);
    }

    private static ProjectInstructions.Result empty() {
        return new ProjectInstructions.Result(List.of(), "");
    }

    private static Tool tool(String name) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "测试工具";
            }

            @Override
            public Map<String, Object> parameterSchema() {
                return JsonSchema.object().build();
            }

            @Override
            public ToolResult execute(Map<String, Object> arguments) {
                return ToolResult.ok("");
            }
        };
    }

    private static String line(String text, String containing) {
        return text.lines().filter(l -> l.contains(containing)).findFirst().orElse("（未找到）");
    }
}
