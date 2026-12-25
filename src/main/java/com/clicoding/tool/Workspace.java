package com.clicoding.tool;

import java.nio.file.Path;

/**
 * 工作空间 —— 统一的路径解析与边界判断。
 *
 * <p><b>为什么需要单独一个类？</b>
 * 因为"把模型给的路径字符串变成真实的文件路径"这件事，
 * 每个文件工具都要做，而且<b>做错的后果很严重</b>。
 *
 * <p>模型可能给出各种奇形怪状的路径：
 * <pre>
 *   pom.xml                     相对路径 → 基于工作目录
 *   ./src/../pom.xml            带冗余 → 需要归一化
 *   /etc/passwd                 绝对路径 → 可能在工作目录外
 *   ../../../.ssh/id_rsa        向上跳出 → ★ 危险
 *   C:\Windows\System32\...     Windows 绝对路径
 * </pre>
 *
 * <p>如果每个工具自己写 {@code Path.of(str)}，那么"是否在工作目录内"
 * 这个判断就会散落在各处 —— 迟早有人漏掉一条。
 * 集中在这里，所有工具共享同一套解析规则。
 *
 * <p><b>面试点：路径遍历攻击（Path Traversal）</b>
 * <code>../../etc/passwd</code> 这类输入叫路径遍历。
 * 防御的核心是两步：<b>先归一化（{@link Path#normalize()} 会消解 {@code ..}），
 * 再判断前缀</b>。
 * 只做字符串层面检查（比如"包含 .. 就拒绝"）是防不住的 ——
 * 攻击者可以用 <code>..././</code>、URL 编码、符号链接等方式绕过。
 */
public final class Workspace {

    private final Path root;

    public Workspace(Path root) {
        // toAbsolutePath 把相对路径锚定到当前目录；
        // normalize 消解掉 "." 和 ".."，这是后续安全检查的前提
        this.root = root.toAbsolutePath().normalize();
    }

    /** 以进程当前工作目录为根 */
    public static Workspace currentDirectory() {
        return new Workspace(Path.of(""));
    }

    public Path root() {
        return root;
    }

    /**
     * 把模型给的路径字符串解析成绝对路径。
     *
     * <p>相对路径基于工作目录，绝对路径原样使用（但仍会被归一化）。
     *
     * <p><b>注意：这里不检查边界。</b>
     * 解析和校验是两件事，分开更灵活 ——
     * 有些场景需要先解析再判断（比如给出"你在工作目录外操作"的警告，
     * 而不是直接拒绝）。边界检查用 {@link #contains(Path)}。
     */
    public Path resolve(String path) {
        Path raw = Path.of(path);
        Path target = raw.isAbsolute() ? raw : root.resolve(raw);
        return target.normalize();
    }

    /**
     * 判断路径是否落在工作目录内。
     *
     * <p><b>两步都要做，顺序也不能反</b>：
     * <ol>
     *   <li>{@code normalize()} 消解 {@code ..} ——
     *       {@code root/a/../../b} 归一化后是 {@code ../b}，不归一化就会误判为"在内部"</li>
     *   <li>{@link Path#startsWith} 做<b>路径边界</b>比较</li>
     * </ol>
     *
     * <p><b>【P0 缺陷修复】这里曾经用字符串前缀比较，而且画蛇添足地加了 Windows
     * 大小写特判。两个错误：</b>
     * <pre>
     *   字符串前缀： "C:\work\proj-other\f.txt".startsWith("C:\work\proj") → true ❌
     *   路径边界：   Path.of(".../proj-other/f.txt").startsWith(Path.of(".../proj")) → false ✅
     * </pre>
     * 兄弟目录 {@code proj-other} 会被误判成"在工作目录内"——
     * 于是文件工具那句"该路径在工作目录之外"的警告<b>永远不会出现</b>，
     * {@code display()} 还会把外部路径伪装成相对路径展示。
     *
     * <p><b>而那个 Windows 特判是多余的</b>：实测确认（JDK 21 / Windows 11）
     * {@code WindowsPath.startsWith} <b>本来就是大小写不敏感</b>，且能正确拒绝兄弟目录：
     * <pre>
     *   Path.of("C:/work/PROJ/src/A.java").startsWith(Path.of("c:/work/proj"))  → true
     *   Path.of("C:/work/proj-other/f.txt").startsWith(Path.of("C:/work/proj")) → false
     * </pre>
     * 转成小写再比较反而把<b>边界语义退化成了字符串语义</b>，引入上面那个 bug。
     *
     * <p><b>教训</b>：判断"是否在目录内"是<b>路径问题</b>，就该用路径 API 解决。
     * 一旦退化成字符串操作，边界条件（兄弟目录、大小写、分隔符）统统要靠手工处理，
     * 而漏掉任何一个都会造成静默的误判。
     */
    public boolean contains(Path path) {
        try {
            return realTarget(path).startsWith(realTarget(root));
        } catch (java.io.IOException | SecurityException e) {
            // 无法确认真实目标时不能按内部路径免审。
            return false;
        }
    }

    /** 解析最近存在的祖先，再拼接尚未创建的后缀，覆盖链接父目录内的新文件。 */
    public static Path realTarget(Path path) throws java.io.IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        java.util.Deque<Path> suffix = new java.util.ArrayDeque<>();
        while (!java.nio.file.Files.exists(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (existing.getParent() == null) throw new java.io.IOException("无法解析真实路径：" + path);
            suffix.addFirst(existing.getFileName());
            existing = existing.getParent();
        }
        Path resolved = existing.toRealPath();
        for (Path part : suffix) resolved = resolved.resolve(part);
        return resolved.normalize();
    }

    /**
     * 生成用于展示的路径。
     *
     * <p>工作目录内的显示相对路径（简短），目录外显示绝对路径（醒目）——
     * <b>让用户在界面上一眼看出这次操作是不是跑到了项目外面。</b>
     * Day 9 的权限系统会在此基础上要求额外确认。
     */
    public String display(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (normalized.startsWith(root) && contains(normalized)) {
            Path relative = root.relativize(normalized);
            // 根目录本身会被 relativize 成空路径，兜一下
            return relative.toString().isEmpty() ? "." : relative.toString();
        }
        return normalized.toString();
    }

    /** 路径是否在工作目录之外 —— 用于提醒而不是拒绝 */
    public boolean isOutside(Path path) {
        return !contains(path);
    }
}
