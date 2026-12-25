package com.clicoding.prompt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 项目指令加载的测试。
 *
 * <p>重点在<b>查找范围</b>和<b>优先级顺序</b> —— 它们决定"哪份规矩说了算"，
 * 而搞错了的症状是"模型遵守了错误的项目规矩"，且完全不会报错。
 */
class ProjectInstructionsTest {

    @TempDir
    Path tempDir;

    private Path workspace() {
        return tempDir.resolve("proj");
    }

    /** 用户级路径指向一个不存在的位置，避免读到开发者的真实配置 */
    private Path noUserFile() {
        return tempDir.resolve("nonexistent-user-CLAUDE.md");
    }

    // ------------------------------------------------------------------
    // 找什么
    // ------------------------------------------------------------------

    @Test
    void loadsProjectLevelInstructions() throws IOException {
        write(workspace(), "这个项目用 Maven 不用 Gradle。");

        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), noUserFile());

        assertFalse(result.isEmpty());
        assertTrue(result.text().contains("Maven"), "实际：" + result.text());
        assertEquals(1, result.sources().size());
        assertEquals("项目级", result.sources().get(0).kind());
    }

    /**
     * <b>从祖先目录也要能找到。</b>
     *
     * <p>因为用户不一定在项目根目录启动 —— 如果只在当前目录找，
     * {@code cd src && clicoding} 就会丢掉项目指令，
     * 而那时他多半正是想让 agent 处理 src 里的东西。
     */
    @Test
    void findsInstructionsInAncestorDirectories() throws IOException {
        write(tempDir, "这是上层目录的规矩。");
        Path deep = workspace().resolve("src").resolve("main");
        Files.createDirectories(deep);

        ProjectInstructions.Result result = ProjectInstructions.load(deep, noUserFile());

        assertTrue(result.text().contains("上层目录的规矩"), "实际：" + result.text());
        assertEquals("上级目录", result.sources().get(0).kind());
    }

    @Test
    void loadsUserLevelInstructionsToo() throws IOException {
        Path userFile = tempDir.resolve("user-CLAUDE.md");
        Files.writeString(userFile, "我更喜欢中文注释。", StandardCharsets.UTF_8);
        write(workspace(), "项目规矩。");

        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), userFile);

        assertEquals(2, result.sources().size());
        assertEquals("用户级", result.sources().get(0).kind());
        assertEquals("项目级", result.sources().get(1).kind());
    }

    /**
     * <b>顺序必须是"通用 → 具体"。</b>
     *
     * <p>因为越靠后的内容在模型眼里出现得越晚，也越"贴近当前场景" ——
     * 当两者冲突时，具体的项目规矩该压过通用的个人偏好。
     */
    @Test
    void ordersFromGeneralToSpecific() throws IOException {
        Path userFile = tempDir.resolve("user-CLAUDE.md");
        Files.writeString(userFile, "【用户级】", StandardCharsets.UTF_8);
        write(tempDir, "【上层】");
        write(workspace(), "【项目级】");

        String text = ProjectInstructions.load(workspace(), userFile).text();

        int user = text.indexOf("【用户级】");
        int upper = text.indexOf("【上层】");
        int project = text.indexOf("【项目级】");

        assertTrue(user < upper, "用户级应当在上层目录之前");
        assertTrue(upper < project, "上层目录应当在项目级之前");
    }

    // ------------------------------------------------------------------
    // 找不到 / 读不出来
    // ------------------------------------------------------------------

    @Test
    void returnsEmptyWhenNothingFound() {
        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), noUserFile());

        assertTrue(result.isEmpty(), "一份都没找到时应当是空的");
        assertTrue(result.sources().isEmpty());
        assertEquals(0, result.chars());
    }

    /** 空文件等于没有 —— 不该因为它存在就往提示词里塞一段空白 */
    @Test
    void ignoresEmptyFiles() throws IOException {
        write(workspace(), "   \n\n  ");

        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), noUserFile());

        assertTrue(result.isEmpty());
    }

    /** 读不出来就跳过 —— 项目指令是锦上添花，不是启动前提 */
    @Test
    void survivesUnreadableFiles() throws IOException {
        // 把一个目录命名成 CLAUDE.md —— 它不是普通文件，读取会失败
        Files.createDirectories(workspace().resolve(ProjectInstructions.FILE_NAME));

        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), noUserFile());

        assertTrue(result.isEmpty(), "读不出来应当静默跳过，而不是抛异常");
    }

    // ------------------------------------------------------------------
    // 大小限制
    // ------------------------------------------------------------------

    /**
     * 单文件超长要截断，<b>而且必须告诉模型它被截断了</b>。
     *
     * <p>只截断不说明的话，模型会以为自己看到了完整的项目规矩 ——
     * 然后理直气壮地违反后半部分里写着的规则。
     */
    @Test
    void truncatesOversizedFilesAndSaysSo() throws IOException {
        write(workspace(), "很长的一段规矩。".repeat(3000));

        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), noUserFile());

        assertTrue(result.sources().get(0).truncated(), "应当标记为已截断");
        assertTrue(result.text().contains("已截断"), "而且要明确告诉模型，实际：" + tail(result.text()));
        assertTrue(result.chars() < 9000, "载入量应当受控，实际 " + result.chars());
    }

    /** 多个文件加起来也要有上限 —— 否则十个文件各 8000 字就爆了 */
    @Test
    void capsTheTotalSize() throws IOException {
        Path userFile = tempDir.resolve("user-CLAUDE.md");
        Files.writeString(userFile, "用户级规矩。".repeat(2000), StandardCharsets.UTF_8);
        write(tempDir, "上层规矩。".repeat(2000));
        write(workspace(), "项目规矩。".repeat(2000));

        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), userFile);

        assertTrue(result.chars() <= 16_100,
                "总量应当被限制在 16000 字符附近，实际 " + result.chars());
    }

    /**
     * <b>【R5-P2-2 回归】预算不够时，最具体的那份必须在场。</b>
     *
     * <p>遍历顺序是"通用 → 具体"。如果按这个顺序吃预算，
     * 那么当上层把预算吃光时，<b>最先被牺牲的恰好是项目级那份</b> ——
     * 而它才是最贴近当前场景、最该保住的。
     *
     * <p>这个错误很隐蔽：总量是对的、每份文件也都没问题，
     * 只是"留下来的"和"该留下来的"不是同一批。
     * <b>"总量对了"不等于"该在的都在"</b> —— 而原来的
     * {@code capsTheTotalSize} 只断言了总量，正好漏掉它。
     *
     * <p>另外还要<b>留下痕迹</b>：被丢掉的必须能被看见，理由和截断一样 ——
     * 信息不完整时，最危险的不是缺失本身，是缺失被当成了完整。
     */
    @Test
    void keepsTheMostSpecificInstructionsWhenBudgetRunsOut() throws IOException {
        Path userFile = tempDir.resolve("user-CLAUDE.md");
        Files.writeString(userFile, "用户级规矩。".repeat(3000), StandardCharsets.UTF_8);
        write(tempDir, "上层规矩。".repeat(3000));
        write(workspace(), "项目级关键规矩：必须跑 mvn test。");

        ProjectInstructions.Result result = ProjectInstructions.load(workspace(), userFile);

        assertTrue(result.text().contains("必须跑 mvn test"),
                "预算耗尽时，项目级那份必须在场 —— 它才是最该保住的。实际载入："
                        + result.describe());
        assertTrue(result.hasSkipped(), "被丢掉的要被记下来，不能静默");
    }

    /**
     * <b>【R5-P3-3 回归】超长路径不能把总量顶破。</b>
     *
     * <p>每层的头部标注里带着<b>绝对路径</b>。此前预留的是固定值 200 字符 ——
     * 深层目录 + 中文路径会让它不够用，于是"总量限制"以另一种形式失效。
     *
     * <p><b>"预算"如果靠估算，那就只是估算，不是限制。</b>
     */
    @Test
    void longPathsDoNotBreakTheTotalLimit() throws IOException {
        // 造一条很深的路径（每层名字都带中文，字符数更可观）
        Path deep = tempDir;
        for (int i = 0; i < 10; i++) {
            deep = deep.resolve("非常长的目录名称片段" + i);
        }
        Files.createDirectories(deep);
        Files.writeString(deep.resolve(ProjectInstructions.FILE_NAME),
                "深层项目规矩。".repeat(2000), StandardCharsets.UTF_8);

        Path userFile = tempDir.resolve("user-CLAUDE.md");
        Files.writeString(userFile, "用户规矩。".repeat(2000), StandardCharsets.UTF_8);

        ProjectInstructions.Result result = ProjectInstructions.load(deep, userFile);

        assertTrue(result.chars() <= 16_100,
                "超长路径下总量也必须真的受控，实际 " + result.chars());
    }

    // ------------------------------------------------------------------

    private static void write(Path dir, String content) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(ProjectInstructions.FILE_NAME), content,
                StandardCharsets.UTF_8);
    }

    private static String tail(String text) {
        return text.length() <= 120 ? text : "…" + text.substring(text.length() - 120);
    }
}
