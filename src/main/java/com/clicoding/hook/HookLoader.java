package com.clicoding.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * hooks.json 的装载 —— 把"用户写的配置"变成 {@link Hook} 列表。
 *
 * <p><b>两层来源，都加载、按序执行</b>（先用户级、后项目级）：
 * <pre>
 *   ~/.clicoding/hooks.json             ← 个人通用：比如"每次改完文件都发个通知"
 *   &lt;工作区&gt;/.clicoding/hooks.json      ← 跟项目走：比如"改完 .java 必须跑 mvn test-compile"
 * </pre>
 * 和 {@code CLAUDE.md} 的分层加载（Day 12）呼应：<b>通用的在上、具体的在下</b>。
 * 与技能（{@code SkillStore}）不同的是，这里不做"同名覆盖" ——
 * hook 没有名字可以撞，两层是<b>叠加</b>关系而不是覆盖关系。
 *
 * <p><b>失败方向：任何一条坏配置都只跳过那一条，不阻止启动。</b>
 * hooks.json 是"锦上添花"（自动格式化、发通知），不是能不能用的门槛 ——
 * 和 Day 10 的会话目录、Day 12 的 CLAUDE.md 同一条原则：
 * <b>附加能力出问题，降级；核心能力出问题，才失败。</b>
 * 但注意"降级"必须<b>说出来</b>（{@link Loaded#problems} 会显示给用户）——
 * 用户写了 hook 却没生效，是最难自己发现的一类问题。
 *
 * <h3>配置格式</h3>
 * <pre>
 * {
 *   "hooks": [
 *     { "event": "PostToolUse",
 *       "matcher": "write_file|edit_file",
 *       "command": "echo 已修改文件",
 *       "timeout_seconds": 10 }
 *   ]
 * }
 * </pre>
 */
public final class HookLoader {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 装载结果：能用的 hook + 装不起来的原因（后者给用户看） */
    public record Loaded(List<Hook> hooks, List<String> problems) {
        public boolean hasProblems() {
            return !problems.isEmpty();
        }
    }

    private HookLoader() {
    }

    /** 用户级 hooks.json 的位置 */
    public static Path userHooksFile() {
        return Path.of(System.getProperty("user.home", "."), ".clicoding", "hooks.json");
    }

    /** 项目级 hooks.json 的位置 */
    public static Path projectHooksFile(Path workspaceRoot) {
        return workspaceRoot.resolve(".clicoding").resolve("hooks.json");
    }

    /**
     * 从两层来源装载。文件不存在 = 正常（不是每个用户都配 hook），
     * 文件坏了 = 记进 problems 并跳过。
     */
    public static Loaded load(Path workspaceRoot) {
        return loadTrusted(workspaceRoot, null, false);
    }

    /** 项目命令仅在本次启动明确批准其内容指纹后装载，配置变化使批准失效。 */
    public static Loaded loadTrusted(Path workspaceRoot, String approvedFingerprint, boolean disabled) {
        if (disabled) return new Loaded(List.of(), List.of());
        Path project = projectHooksFile(workspaceRoot);
        List<Hook> hooks = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        loadFile(userHooksFile(), hooks, problems);
        if (!Files.isRegularFile(project)) return new Loaded(List.copyOf(hooks), List.copyOf(problems));
        try {
            byte[] config;
            try (var input = Files.newInputStream(project)) { config = input.readNBytes(1_048_577); }
            if (config.length > 1_048_576) throw new java.io.IOException("Hook 配置超过 1 MiB");
            String fingerprint = fingerprint(workspaceRoot, config);
            if (fingerprint.equals(approvedFingerprint)) loadBytes(project, config, hooks, problems);
            else problems.add("项目 Hook 未获信任，已禁用：" + project
                    + "；审阅配置后可用 --trust-project-hooks=" + fingerprint + " 明确启用");
        } catch (Exception e) {
            problems.add("无法检查项目 Hook，已禁用：" + e.getMessage());
        }
        return new Loaded(List.copyOf(hooks), List.copyOf(problems));
    }

    public static String fingerprint(Path workspaceRoot, byte[] config) throws Exception {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        digest.update(workspaceRoot.toRealPath().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0);
        return java.util.HexFormat.of().formatHex(digest.digest(config));
    }

    /**
     * 两个文件路径都显式给出的版本 —— <b>测试用它做到隔离</b>。
     *
     * <p>不这么做的话，测试会读到运行机器上真实的 {@code ~/.clicoding/hooks.json}，
     * 本机配了一条 hook，断言"装出 0 条"就挂 —— 测试结果随环境漂移是不可接受的。
     */
    public static Loaded load(Path userFile, Path projectFile) {
        List<Hook> hooks = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        loadFile(userFile, hooks, problems);
        loadFile(projectFile, hooks, problems);
        return new Loaded(List.copyOf(hooks), List.copyOf(problems));
    }

    /**
     * 装载单个文件。
     *
     * <p>逐条解析、逐条容错 —— 一条写坏不该连累同文件里的其他条目：
     * 用户可能有五条 hook，其中一条的正则写错了，
     * "其余四条照常工作"远好过"整个文件作废"。
     */
    private static void loadFile(Path file, List<Hook> hooks, List<String> problems) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (var input = Files.newInputStream(file)) {
            byte[] config = input.readNBytes(1_048_577);
            if (config.length > 1_048_576) throw new java.io.IOException("Hook 配置超过 1 MiB");
            loadBytes(file, config, hooks, problems);
        } catch (Exception e) {
            problems.add(file + " 读取失败：" + e.getMessage());
        }
    }

    private static void loadBytes(Path file, byte[] config, List<Hook> hooks, List<String> problems) {
        JsonNode root;
        try {
            root = MAPPER.readTree(config);
        } catch (Exception e) {
            problems.add(file + " 解析失败，全部 hook 已跳过：" + e.getMessage());
            return;
        }

        JsonNode entries = root == null ? null : root.get("hooks");
        if (entries == null || !entries.isArray()) {
            problems.add(file + " 缺少 \"hooks\" 数组，已跳过");
            return;
        }

        for (JsonNode entry : entries) {
            try {
                hooks.add(parseEntry(entry, workspaceDirOf(file)));
            } catch (Exception e) {
                problems.add(file + " 中有一条 hook 无效，已跳过：" + e.getMessage());
            }
        }
    }

    /**
     * hook 命令的工作目录取 hooks.json 所在项目的根 ——
     * 项目级文件在 {@code <项目>/.clicoding/hooks.json}，上两级就是项目根；
     * 用户级文件没有"项目"可言，用当前工作目录兜底（相对路径对它本就没有确定含义，
     * 文档里建议用户写绝对路径）。
     */
    private static Path workspaceDirOf(Path hooksFile) {
        Path dir = hooksFile.getParent();
        if (dir != null && ".clicoding".equals(dir.getFileName().toString())) {
            Path root = dir.getParent();
            if (root != null) {
                return root;
            }
        }
        return Path.of("").toAbsolutePath();
    }

    private static Hook parseEntry(JsonNode entry, Path workDir) {
        String eventName = textOrEmpty(entry, "event");
        HookEvent event = HookEvent.fromWireName(eventName);
        if (event == null) {
            throw new IllegalArgumentException("未知事件 \"" + eventName + "\"，可选值："
                    + java.util.Arrays.stream(HookEvent.values())
                            .map(HookEvent::wireName).toList());
        }

        String command = textOrEmpty(entry, "command");
        if (command.isBlank()) {
            throw new IllegalArgumentException("缺少 command 字段");
        }

        String matcher = textOrEmpty(entry, "matcher");
        if (matcher.isBlank()) {
            matcher = CommandHook.MATCH_ALL;
        }

        // 这个组合永远不会触发 —— UserPromptSubmit 没有工具名可匹配。
        // 不警告的话，用户会以为自己的 hook 坏了或"程序没跑它"，
        // 而真相是配置从一开始就不可能生效
        if (event == HookEvent.USER_PROMPT_SUBMIT && !CommandHook.MATCH_ALL.equals(matcher)) {
            throw new IllegalArgumentException(
                    "UserPromptSubmit 没有工具名，matcher 只能是 \"*\"（或省略）");
        }

        int timeout = entry.has("timeout_seconds")
                ? entry.get("timeout_seconds").asInt(CommandHook.DEFAULT_TIMEOUT_SECONDS)
                : CommandHook.DEFAULT_TIMEOUT_SECONDS;

        // workDir 不参与"哪一条坏了"的定位 —— file 是给用户看的位置
        return new CommandHook(event, matcher, command, timeout, workDir);
    }

    private static String textOrEmpty(JsonNode entry, String field) {
        JsonNode node = entry.get(field);
        return node == null || node.isNull() ? "" : node.asText("").trim();
    }
}
