package com.clicoding.tool;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 目录遍历规则 —— 搜索类工具共同的"什么该看、什么该跳过"。
 *
 * <p><b>为什么要把这个抽出来？</b>
 * Day 8 新增的 {@code list_dir} / {@code glob} / {@code grep} 都要遍历目录树。
 * 如果每个工具自己写一套忽略逻辑，会出现三种不一致的行为：
 * <ul>
 *   <li>有的跳过了 {@code target/}，有的没跳 —— 同一个项目，两个工具给出的结果对不上</li>
 *   <li>规则改动要改三处，迟早漏掉一个</li>
 *   <li>模型要分别理解三套语义，工具描述也写三遍</li>
 * </ul>
 * 集中在这里，三个工具共享同一套规则，行为一致、描述也能统一。
 *
 * <p><b>面试点：为什么这些目录要忽略？</b>
 * 因为它们<b>不是源码，却数量巨大</b>。一个 Java 项目编译一次，
 * {@code target/} 下会产生成百上千个 {@code .class} 文件；
 * 一个前端项目 {@code node_modules/} 动辄几万个文件。
 * 不跳过的话：
 * <ul>
 *   <li>搜索结果被噪音淹没，真正有用的几行挤在几千行里</li>
 *   <li>直接撑爆上下文窗口</li>
 *   <li>遍历耗时从毫秒级涨到秒级</li>
 * </ul>
 * <b>这不是"优化"，而是"能不能用"的问题。</b>
 *
 * <p>（这也是 {@code .gitignore} 存在的同一个理由 —— 只不过那是给 git 看的，
 * 这是给 Agent 看的。）
 */
public final class ScanRules {

    /** 真正跳过忽略目录，不跟随链接；返回无法访问的路径，避免把部分搜索描述成完整。 */
    public static List<String> walkFiles(Path start, java.util.function.Predicate<Path> visitor) throws IOException {
        List<String> problems = new ArrayList<>();
        Files.walkFileTree(start, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("搜索已取消");
                return !dir.equals(start) && isIgnoredDirName(dir)
                        ? java.nio.file.FileVisitResult.SKIP_SUBTREE : java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                if (Thread.currentThread().isInterrupted()) return java.nio.file.FileVisitResult.TERMINATE;
                if (!attrs.isRegularFile()) return java.nio.file.FileVisitResult.CONTINUE;
                return visitor.test(file) ? java.nio.file.FileVisitResult.CONTINUE : java.nio.file.FileVisitResult.TERMINATE;
            }
            @Override public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException e) {
                if (problems.size() < 20) problems.add(file + "：" + e.getMessage());
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException error) {
                if (error != null && problems.size() < 20) problems.add(dir + "：" + error.getMessage());
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        return List.copyOf(problems);
    }

    /**
     * 默认跳过的目录名。
     *
     * <p>覆盖四类：版本控制元数据、构建产物、依赖目录、编辑器配置。
     * 它们的共同特征是<b>可以重新生成，或与任务无关</b>。
     *
     * <p><b>【入选标准】一个名字要进这份清单，必须是"几乎不可能装源码"的。</b>
     *
     * <p>曾经包含 {@code out} 和 {@code bin}，代码审查指出这是个真实缺陷：
     * 大量项目把启动脚本、模板、辅助程序放在 {@code bin/} 里，
     * 而 {@code out/} 除了 IntelliJ 的默认输出目录之外也可能有别的用途。
     * 一旦误伤，症状是"模型找不到明明存在的文件"，<b>而它根本不会知道自己在找的东西被工具藏起来了</b>。
     *
     * <p>所以现在的取舍偏向保守：<b>宁可多遍历一点，也不要静默漏掉用户的文件。</b>
     * {@code target} / {@code node_modules} 这类几乎可以确定是产物的才留下。
     *
     * <p><b>已知局限</b>：这份清单是硬编码的，项目自己的 {@code .gitignore}
     * 才是表达"什么不是源码"的权威来源，但本工具目前不读它。
     * 也就是说，一个被 {@code .gitignore} 忽略的目录，只要名字不在上面，
     * 仍然会被搜索到。（读 {@code .gitignore} 是后续可做的改进。）
     */
    private static final Set<String> IGNORED_DIRS = Set.of(
            // 版本控制 —— 元数据，且体积可能很大
            ".git", ".svn", ".hg",
            // 构建产物 —— 名字几乎专用于此
            "target", "build", "dist", "obj",
            // 依赖 —— 数量巨大且不是本项目代码
            "node_modules", "vendor",
            // 编辑器 / 工具链配置
            ".idea", ".vscode", ".gradle", ".mvn",
            // 语言特有的缓存
            "__pycache__", ".pytest_cache", ".mypy_cache", "venv", ".venv"
    );

    /** 单个目录下最多列举的条目数，防止一个目录有上万文件时刷屏 */
    public static final int MAX_ENTRIES_PER_DIR = 200;

    private ScanRules() {
    }

    /**
     * 判断路径是否位于被忽略的目录之下。
     *
     * <p><b>注意传的是<b>相对路径</b>的每一段</b>：只检查相对于搜索起点的部分。
     * 这样如果用户<b>主动</b>把搜索起点设在 {@code target/} 里
     * （比如"就在这个构建目录里找"），它是可以正常工作的 ——
     * 忽略规则不该反过来把用户明确指定的位置也屏蔽掉。
     *
     * <p>换句话说：<b>忽略的是"路过"的噪音目录，不是"指定"的搜索根。</b>
     */
    public static boolean isIgnored(Path path, Path root) {
        Path normalizedPath = path.toAbsolutePath().normalize();
        Path normalizedRoot = root.toAbsolutePath().normalize();
        if (!normalizedPath.startsWith(normalizedRoot)) {
            // 不在搜索根下（比如用户传了绝对路径），退回只检查文件名
            return IGNORED_DIRS.contains(normalizedPath.getFileName().toString());
        }
        Path relative = normalizedRoot.relativize(normalizedPath);
        for (Path segment : relative) {
            if (IGNORED_DIRS.contains(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    /** 目录名本身是否在忽略清单里（用于 {@code list_dir} 逐层列举时判断要不要展开） */
    public static boolean isIgnoredDirName(Path dir) {
        Path name = dir.getFileName();
        return name != null && IGNORED_DIRS.contains(name.toString());
    }

    /**
     * 判断文件是否像文本，值得做内容搜索。
     *
     * <p>grep 会遍历几百个文件，对每个都做一次 {@link FileSupport#looksBinary}
     * 要打开一次文件流。这里先用**扩展名**快速排除掉必然不是文本的类型，
     * 再做字节嗅探 —— 两级过滤，绝大多数文件在第一步就被挡掉了。
     */
    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "gif", "bmp", "ico", "webp", "svgz",
            "pdf", "zip", "jar", "war", "tar", "gz", "7z", "rar", "xz",
            "class", "exe", "dll", "so", "dylib", "o", "a", "lib",
            "mp3", "mp4", "avi", "mov", "wav", "flac",
            "woff", "woff2", "ttf", "otf", "eot",
            "db", "sqlite", "bin", "dat", "lock"
    );

    /**
     * 文件是否可能是文本（两级判断）。
     *
     * <p>第一级看扩展名（零成本），第二级嗅探前 8KB 有没有 NUL 字节。
     * 顺序不能反 —— 先做便宜的那个。
     */
    public static boolean looksTextual(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && BINARY_EXTENSIONS.contains(name.substring(dot + 1))) {
            return false;
        }
        try {
            return !FileSupport.looksBinary(file);
        } catch (IOException e) {
            // 读不了就当它不是文本 —— 搜索场景下静默跳过比报错更合适
            return false;
        }
    }

    /**
     * 单个文件的最大搜索体积。
     *
     * <p>超过这个大小的文件直接跳过。原因：几十 MB 的日志文件
     * 会让一次 grep 卡住好几秒，而它几乎不可能是有用的源码。
     * <b>在"完整"和"可用"之间，搜索工具应该选可用。</b>
     */
    private static final long MAX_TEXT_FILE_BYTES = 5L * 1024 * 1024;

    /** 文件是否值得搜索：大小合适 + 看起来是文本 */
    public static boolean isSearchable(Path file) {
        try {
            if (Files.size(file) > MAX_TEXT_FILE_BYTES) {
                return false;
            }
        } catch (IOException e) {
            return false;
        }
        return looksTextual(file);
    }

    /** 搜索入口使用可报告 IO 故障的版本，不能把不可读文件当作没有命中。 */
    public static boolean isSearchableStrict(Path file) throws IOException {
        if (Files.size(file) > MAX_TEXT_FILE_BYTES) return false;
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && BINARY_EXTENSIONS.contains(name.substring(dot + 1))) return false;
        return !FileSupport.looksBinary(file);
    }

    /**
     * 把 glob 模式展开成一组匹配器。
     *
     * <p><b>【为什么是一组而不是一个】因为 Java 的 {@code **} 语义反直觉。</b>
     *
     * <p>在 bash、gitignore、以及绝大多数人的认知里，
     * {@code src/**&#47;*.java} 里的 {@code **&#47;} 可以匹配<b>零层或多层</b>目录，
     * 所以它应该同时命中 {@code src/Main.java} 和 {@code src/util/Helper.java}。
     *
     * <p>但 Java 的 {@link java.nio.file.PathMatcher} 要求 {@code **&#47;}
     * <b>至少匹配一层</b> —— 于是 {@code src/Main.java} 落空了。
     * 实测这个差异会让模型按直觉写出的模式<b>静默返回空结果</b>，
     * 而诊断信息里没有一条指向真正原因。
     *
     * <p>解法是补一个"把 {@code **&#47;} 压平"的变体，两个都试：
     * <pre>
     *   src/**&#47;*.java  →  [src/**&#47;*.java,  src/*.java]
     *   **&#47;*.java      →  [**&#47;*.java,      *.java]
     * </pre>
     * 一个负责深层，一个负责浅层，合起来才符合直觉。
     */
    public static List<PathMatcher> globMatchers(String pattern) {
        List<PathMatcher> matchers = new ArrayList<>(2);
        addMatcher(matchers, pattern);

        if (pattern.contains("**/")) {
            // 先处理 "/**/" → "/"（src/**/*.java → src/*.java）
            String flattened = pattern.replace("/**/", "/");
            // 再处理开头的 "**/"（**/*.java → *.java）
            flattened = flattened.replace("**/", "");
            if (!flattened.equals(pattern)) {
                addMatcher(matchers, flattened);
            }
        }
        return matchers;
    }

    /** 单个模式是否能构造出匹配器；不合法就跳过（调用方自己决定怎么报错） */
    public static PathMatcher matcherOrNull(String pattern) {
        try {
            return FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void addMatcher(List<PathMatcher> target, String pattern) {
        PathMatcher matcher = matcherOrNull(pattern);
        if (matcher != null) {
            target.add(matcher);
        }
    }
}
