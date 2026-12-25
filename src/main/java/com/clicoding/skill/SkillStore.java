package com.clicoding.skill;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 技能仓库 —— 扫描两层目录、解析 Markdown frontmatter、处理覆盖关系。
 *
 * <h3>两层来源（和 CLAUDE.md 的分层加载呼应）</h3>
 * <pre>
 *   ~/.clicoding/skills/*.md        ← 用户级：你个人的通用技能（跨项目）
 *   &lt;工作区&gt;/.clicoding/skills/*.md  ← 项目级：跟代码进版本库，谁 clone 谁能用
 * </pre>
 * 同名时<b>项目级覆盖用户级</b> —— "越贴近当前场景的越优先"，
 * 和 {@code ProjectInstructions} 里"具体覆盖通用"是同一条规则。
 * 技能是"这个项目该怎么做"的知识，项目的版本答案理应胜过个人习惯。
 *
 * <h3>文件名不是名字，frontmatter 里的 name 才是</h3>
 *
 * <p>文件名只是定位用的；真正的身份在 frontmatter 里。
 * 这样重命名文件不会破坏 {@code /commit-style} 这个命令，
 * 也允许一个文件被复制到两个目录后靠 name 判定覆盖关系。
 *
 * <h3>坏文件只跳过、不阻止启动</h3>
 *
 * <p>和 hooks.json、CLAUDE.md 同一个失败方向（附加能力降级）——
 * 但每条问题都记进 {@link #problems()} 并显示给用户：
 * <b>用户写了技能却用不了，是最难自己发现的一类问题。</b>
 *
 * <p>扫描完成后技能列表<b>按名字排序</b>且不再变化 ——
 * 排序保证 {@code skill} 工具描述的稳定（prompt 缓存友好，见 Day 12），
 * 不可变保证并发读取安全（{@code SkillTool} 声明了只读，会被并发调用）。
 */
public final class SkillStore {

    /** 用户级技能目录 */
    public static Path userSkillsDir() {
        return Path.of(System.getProperty("user.home", "."), ".clicoding", "skills");
    }

    /** 项目级技能目录 */
    public static Path projectSkillsDir(Path workspaceRoot) {
        return workspaceRoot.resolve(".clicoding").resolve("skills");
    }

    /** name（小写）→ 技能。LinkedHashMap + 装载后排序，保证顺序确定 */
    private final Map<String, Skill> skills;
    private final List<String> problems;
    /** 本次扫描用的用户级目录 —— isUserLevel 的判断基准 */
    private final Path userDir;

    private SkillStore(Map<String, Skill> skills, List<String> problems, Path userDir) {
        this.skills = skills;
        this.problems = problems;
        this.userDir = userDir;
    }

    /**
     * 扫描两层目录。
     *
     * <p>顺序：<b>先用户级、后项目级</b> —— 后者覆盖前者。
     * 单个文件解析失败只跳过那一个，不影响其余。
     */
    public static SkillStore scan(Path workspaceRoot) {
        return scan(userSkillsDir(), projectSkillsDir(workspaceRoot));
    }

    /**
     * 两层目录都显式给出的版本 —— <b>测试用它做到隔离</b>。
     *
     * <p>不这么做的话，测试结果会被运行机器上真实存在的
     * {@code ~/.clicoding/skills} 污染（本机有一条技能，断言"共 1 条"就挂）。
     * 测试的确定性优先于 API 的"少一个方法"。
     *
     * <p>之所以 public 而不是包私有：调用方不止 {@code skill} 包自己的测试，
     * {@code SkillToolTest} 在 {@code tool.impl} 包里，也要用它。
     */
    public static SkillStore scan(Path userDir, Path projectDir) {
        Map<String, Skill> collected = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        scanDir(userDir, collected, problems);
        scanDir(projectDir, collected, problems);

        // 按名字排序：/skills 的列表、skill 工具的描述都要稳定输出。
        // 这里会把"项目级覆盖用户级"的结果一起排序 —— 覆盖关系在装入时已定
        Map<String, Skill> sorted = new LinkedHashMap<>();
        collected.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return new SkillStore(sorted, List.copyOf(problems), userDir);
    }

    private static void scanDir(Path dir, Map<String, Skill> collected, List<String> problems) {
        if (!Files.isDirectory(dir)) {
            return; // 没有技能目录是常态，不是错误
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            problems.add("无法读取技能目录 " + dir + "：" + e.getMessage());
            return;
        }
        for (Path file : files) {
            try {
                Skill skill = parse(file);
                Skill previous = collected.put(skill.name().toLowerCase(Locale.ROOT), skill);
                if (previous != null && !previous.source().equals(skill.source())) {
                    // 覆盖是【预期行为】，不是错误 —— 但要让用户知道最终生效的是哪份，
                    // 否则"我明明改了 ~/.clicoding 里的那份怎么没生效"会成为一桩悬案
                    problems.add("技能 " + skill.name() + "：项目级 " + skill.source()
                            + " 覆盖了用户级 " + previous.source() + "（已生效的是前者）");
                }
            } catch (Exception e) {
                problems.add("技能文件 " + file + " 已跳过：" + e.getMessage());
            }
        }
    }

    /**
     * 解析一个技能文件：frontmatter + 正文。
     *
     * <p>frontmatter 是手写的极简解析（{@code ---} 包围的 {@code key: value} 行），
     * <b>不引 YAML 库</b> —— 整个字段就两个，为它加一个依赖讲不清楚为什么。
     * 需要复杂元数据的那天，再考虑换解析器，格式已经预留了扩展空间（未知键忽略）。
     *
     * <p>解析规则刻意宽容一点：键的大小写不敏感、值两侧空白去掉、
     * 冒号后的第一个空格之后都算值（值里允许再有冒号，比如 URL）。
     */
    static Skill parse(Path file) throws IOException {
        String text;
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(65_537);
            if (bytes.length > 65_536) throw new IOException("技能文件超过 64 KiB");
            text = new String(bytes, StandardCharsets.UTF_8);
        }
        if (!text.startsWith("---")) {
            throw new IllegalArgumentException("缺少 frontmatter（文件须以 --- 开头，"
                    + "并写明 name 和 description）");
        }
        int end = text.indexOf("---", 3);
        if (end < 0) {
            throw new IllegalArgumentException("frontmatter 没有闭合（缺少第二个 ---）");
        }

        Map<String, String> meta = new LinkedHashMap<>();
        String frontmatter = text.substring(3, end);
        for (String line : frontmatter.split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue; // 不是 key: value 形式的行，忽略（宽容解析）
            }
            meta.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim());
        }

        String body = text.substring(end + 3).strip();
        // 校验放在 Skill 的紧凑构造器里 —— "什么样的技能算合法"只有一份答案
        return new Skill(
                meta.getOrDefault("name", ""),
                meta.getOrDefault("description", ""),
                body,
                file);
    }

    /** 按名字找（大小写不敏感）。斜杠命令会先把输入转成小写 */
    public Optional<Skill> find(String name) {
        if (name == null) {
            return Optional.empty();
        }
        String key = name.trim();
        if (key.startsWith("/")) {
            key = key.substring(1);
        }
        return Optional.ofNullable(skills.get(key.toLowerCase(Locale.ROOT)));
    }

    /** 全部技能，按名字排序 */
    public List<Skill> all() {
        return List.copyOf(skills.values());
    }

    /** 工作流在执行前确定性加载技能，超过上下文额度时拒绝而不截掉规范。 */
    public String resolveBodies(List<String> names) {
        StringBuilder body = new StringBuilder();
        for (String name : names) {
            Skill skill = find(name).orElseThrow(() -> new IllegalArgumentException("未找到步骤技能：" + name));
            body.append("\n【步骤技能 · ").append(skill.name()).append("】\n").append(skill.body()).append('\n');
            if (body.length() > 24_000) throw new IllegalArgumentException("步骤技能正文合计超过 24000 字符，请拆分技能");
        }
        return body.toString();
    }

    public int size() {
        return skills.size();
    }

    /** 装载过程中的问题（覆盖提示也算 —— 它回答"为什么改了没生效"） */
    public List<String> problems() {
        return problems;
    }

    /**
     * 某个技能是否来自用户级目录（用于区分展示"用户级|项目级"）。
     *
     * <p>判断基准是<b>本次扫描用的</b> userDir，而不是硬编码的 {@link #userSkillsDir()} ——
     * "用户级"本来就是相对这份配置而言的。硬编码真实家目录的话，
     * 测试用临时目录造技能就会被判成项目级，等于把生产环境的巧合写死进了代码。
     */
    public boolean isUserLevel(Skill skill) {
        return skill.source().startsWith(userDir);
    }
}
