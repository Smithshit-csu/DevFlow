package com.clicoding.tool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 文件读写的基础支持 —— 原子写、换行符处理、二进制检测。
 *
 * <p>这些是写文件工具必须处理、但和具体工具逻辑无关的"脏活"。
 * 集中在这里，让 {@link com.clicoding.tool.impl.WriteFileTool} 之类的类
 * 只关心自己的业务判断。
 */
public final class FileSupport {

    /** 二进制检测时读取的头部字节数 */
    private static final int SNIFF_BYTES = 8192;

    private FileSupport() {
    }

    // ------------------------------------------------------------------
    // 原子写
    // ------------------------------------------------------------------

    /**
     * 原子写入文件。
     *
     * <p><b>为什么不能直接 {@code Files.writeString(target, content)}？</b>
     *
     * <p>因为写文件不是原子操作。假设要写入 100KB，写到 60KB 时进程被杀 / 断电：
     * <pre>
     *   直接写：  文件 = 新内容前 60KB + 旧内容剩余部分   ← 文件彻底损坏
     *   原子写：  文件 = 旧内容（完全没变）或新内容（完整）  ← 只有两种状态
     * </pre>
     *
     * <p>做法是<b>先写临时文件，再原子改名</b>。改名的原子性由文件系统保证
     * （POSIX 的 {@code rename(2)}、NTFS 的对应操作）—— 这是操作系统层面的能力，
     * 不需要我们加锁。
     *
     * <p><b>两个必须注意的细节</b>：
     * <ol>
     *   <li><b>临时文件必须和目标在同一目录</b>（同一文件系统）。
     *       如果放到系统临时目录，跨文件系统的 move 就不再是原子操作，
     *       {@code ATOMIC_MOVE} 会直接抛异常</li>
     *   <li><b>Windows 上要留退路</b>：如果目标文件被其他程序占用，
     *       原子移动会失败。这时降级为普通移动 —— 不完美，但比直接写安全</li>
     * </ol>
     *
     * @param target  目标文件（父目录必须已存在）
     * @param content 完整内容
     */
    public static void writeAtomically(Path target, String content) throws IOException {
        Path absolute = target.toAbsolutePath();
        Path dir = absolute.getParent();
        if (dir == null) {
            throw new IOException("无法确定父目录：" + target);
        }

        // 前缀用 "." 开头，多数目录列举会跳过它（ls 默认不显示隐藏文件）
        Path temp = Files.createTempFile(dir, ".clicoding-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);

            // 保留原文件的权限位。不保留的话，一个原本 0755 的可执行脚本
            // 改一次就变成 0644，再也执行不了了 —— 这种"顺手搞坏"最难排查
            copyPermissions(absolute, temp);

            moveIntoPlace(temp, absolute);
        } finally {
            // 成功时临时文件已经不在了，deleteIfExists 返回 false，无害。
            // 失败时这里负责清理，避免留下垃圾文件
            Files.deleteIfExists(temp);
        }
    }

    private static void moveIntoPlace(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // 某些文件系统（部分网络盘、FAT32）不支持原子移动。
            // 降级：仍然是"先写临时文件再移动"，比直接覆盖目标安全得多
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 复制权限位。Windows 上没有 POSIX 权限模型，直接跳过 */
    private static void copyPermissions(Path source, Path target) {
        if (!Files.exists(source)) {
            return;
        }
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(source);
            Files.setPosixFilePermissions(target, permissions);
        } catch (UnsupportedOperationException | IOException ignored) {
            // 权限复制失败不该影响写入本身 —— 内容正确比权限精确更重要
        }
    }

    // ------------------------------------------------------------------
    // 换行符
    // ------------------------------------------------------------------

    /**
     * 探测文件的换行符风格。
     *
     * <p><b>为什么必须处理这个？</b>
     * 因为 Windows 上大量文件是 CRLF，而模型生成的文本几乎总是 LF。
     * 如果直接拿 LF 的 {@code old_string} 去 CRLF 的文件里找，<b>永远找不到</b> ——
     * 而且报错信息是"找不到要替换的文本"，看起来像是模型给错了内容，
     * 真正的原因（换行符不匹配）完全看不出来。
     *
     * <p>这是一种<b>典型的"错误信息和真实原因脱节"</b>的故障，
     * 排查起来极耗时。所以在边界处主动归一化。
     */
    public static String detectLineEnding(String content) {
        return content.contains("\r\n") ? "\r\n" : "\n";
    }

    /**
     * 探测<b>磁盘上已有文件</b>的换行符风格。
     *
     * <p>只看字节里有没有 {@code \r\n} 序列，不涉及编码 —— 换行符在
     * ASCII 兼容的编码（UTF-8 / GBK / Latin-1）里字节值都一样。
     *
     * <p>为什么需要它？{@code write_file} 整体重写一个 CRLF 文件时，
     * 如果直接写入 LF 内容，整个文件会在 {@code git diff} 里显示成
     * <b>"全部改动"</b>——真实修改被淹没在噪音里，review 时根本看不出来。
     */
    public static String detectLineEnding(Path path) throws IOException {
        byte[] head;
        try (var in = Files.newInputStream(path)) {
            head = in.readNBytes(ENCODING_SNIFF_BYTES);
        }
        for (int i = 0; i < head.length - 1; i++) {
            if (head[i] == '\r' && head[i + 1] == '\n') {
                return "\r\n";
            }
        }
        return "\n";
    }

    /** 把任意换行符统一成 LF，用于比较和替换运算 */
    public static String normalizeToLf(String text) {
        // 先统一成 LF，避免 "\r\n" 被二次处理成 "\r\n" 里的 \n 再被替换
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /** 把 LF 风格文本转成目标换行符风格 */
    public static String toLineEnding(String text, String lineEnding) {
        if ("\n".equals(lineEnding)) {
            return text;
        }
        return text.replace("\n", lineEnding);
    }

    // ------------------------------------------------------------------
    // 内容嗅探
    // ------------------------------------------------------------------

    /**
     * 二进制检测：读头部若干字节，出现 NUL 字节即判定为二进制。
     *
     * <p>这不是 100% 准确（有些编码的文本也可能含 NUL），但作为
     * "避免把一张图片当文本读进上下文"的粗筛足够了 ——
     * 误判的代价是拒绝一次读取，用户可以换个方式；
     * 不检测的代价是把几 MB 的乱码塞进上下文，直接烧掉整个窗口。
     */
    public static boolean looksBinary(Path path) throws IOException {
        byte[] head;
        try (var in = Files.newInputStream(path)) {
            head = in.readNBytes(SNIFF_BYTES);
        }
        for (byte b : head) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 统计子串出现次数。
     *
     * <p>用循环 {@code indexOf} 而不是正则 —— 待查找的文本可能包含
     * 正则元字符（{@code .} {@code *} {@code (} 等），
     * 直接当正则用会匹配错误或者抛异常，还得先转义。
     * <b>查找字面量文本时，永远不要用正则。</b>
     */
    public static int countOccurrences(String text, String target) {
        if (target.isEmpty()) {
            return 0;
        }
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(target, from)) >= 0) {
            count++;
            from += target.length();
        }
        return count;
    }

    // ------------------------------------------------------------------
    // 文本读取（编码自适应）
    // ------------------------------------------------------------------

    /** 编码探测时读取的头部字节数 */
    private static final int ENCODING_SNIFF_BYTES = 8192;

    /**
     * 系统本地编码。
     *
     * <p>{@code native.encoding} 是 Java 18+ 提供的属性，值为<b>操作系统自己的
     * 字符编码</b>：中文 Windows 上是 GBK/MS936，俄语 Windows 上是 CP1251，
     * 日语 Windows 上是 Shift_JIS，Linux/macOS 上通常是 UTF-8。
     *
     * <p>用它比硬编码 {@code "GBK"} 通用得多，也比 {@code Charset.defaultCharset()}
     * 准确 —— 后者在 Java 18+ 恒为 UTF-8（JEP 400），反映的是 JVM 的默认编码，
     * 不是系统的。</p>
     */
    public static Charset nativeCharset() {
        // 实现已下沉到 os 层（Charsets）—— 编码是操作系统的属性，
        // hook 的子进程解码也要用它。这里保留同名入口，
        // 是因为"读文件的编码兜底"调用方在 tool 包里，从 FileSupport 问更顺
        return com.clicoding.os.Charsets.nativeCharset();
    }

    /**
     * 读取整个文本文件，<b>自动适配编码</b>。
     *
     * <p><b>【P1 缺陷修复】为什么不能直接 {@code Files.readString(path, UTF_8)}？</b>
     *
     * <p>因为中文 Windows 上 GBK 文本极其常见（老项目源码、cmd 重定向生成的文件、
     * 记事本"另存为 ANSI"）。而 GBK 编码的中文<b>不含 NUL 字节</b>，
     * 能通过 {@link #looksBinary} 的检查，然后在 UTF-8 解码时炸掉：
     * <pre>
     *   工具执行异常：MalformedInputException: Input length = 1
     * </pre>
     * 模型拿到这种报错，既不知道原因、也不知道怎么绕，
     * 很可能原地重试直到触发循环检测。
     *
     * <p>策略：先用 UTF-8 严格解码，失败则用系统本地编码重试一次。
     * 两个都失败才报错，且错误信息要说清"是什么编码问题"而不是甩一个异常类名。
     */
    public static String readText(Path path) throws IOException {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (MalformedInputException e) {
            Charset fallback = nativeCharset();
            if (fallback.equals(StandardCharsets.UTF_8)) {
                throw new IOException(encodingErrorMessage(path, null), e);
            }
            try {
                return Files.readString(path, fallback);
            } catch (MalformedInputException stillFailing) {
                throw new IOException(encodingErrorMessage(path, fallback), stillFailing);
            }
        }
    }

    /**
     * 按行读取文件的一个片段，<b>惰性加载</b>。
     *
     * <p><b>【P2 修复】这里不再先把整个文件读进内存。</b>
     * 之前的实现是 {@code Files.readAllLines()} 之后才 {@code subList} ——
     * 即使只要第 1-100 行，也会把整个文件读进来。
     * 对一个几百 MB 的日志文件，这就是一次 OOM。
     *
     * <p>改用 {@code Files.lines(...).skip().limit()}：流的处理是<b>逐行推进</b>的，
     * 只需要读够 offset+limit 行就会停下。
     *
     * <p>注意 {@code Files.lines} 是<b>惰性</b>的，所以必须用 try-with-resources
     * 包住 —— 否则文件句柄会泄漏到 GC 才回收。
     *
     * @param offset 跳过前多少行（从 0 开始）
     * @param limit  最多返回多少行
     */
    public static List<String> readLines(Path path, int offset, int limit) throws IOException {
        java.util.ArrayList<String> page = new java.util.ArrayList<>();
        try (var reader = openReader(path)) {
            String line;
            int position = 0;
            while ((line = com.clicoding.os.BoundedReader.readLine(reader, 65_536, false)) != null) {
                if (position++ >= offset) page.add(line);
                if (page.size() >= limit) break;
            }
        }
        return List.copyOf(page);
    }

    /** 有缓冲的自动编码读取，调用者负责关闭和设置行/结果预算。 */
    public static java.io.BufferedReader openReader(Path path) throws IOException {
        return Files.newBufferedReader(path, sniffCharset(path));
    }

    /**
     * 流式统计总行数。
     *
     * <p>只计数不保留内容，所以内存占用是常数级的 ——
     * 即使文件有几个 GB 也不会 OOM（只是慢）。
     */
    public static long countLines(Path path, Charset charset) throws IOException {
        long count = 0;
        try (var reader = Files.newBufferedReader(path, charset)) {
            while (com.clicoding.os.BoundedReader.readLine(reader, 0, false) != null) count++;
        }
        return count;
    }

    /** 流式统计总行数（自动探测编码） */
    public static long countLines(Path path) throws IOException {
        return countLines(path, sniffCharset(path));
    }

    /**
     * 读取整个文件的所有行（自动适配编码）。
     *
     * <p>与 {@link #readLines} 的区别：那个是给"分页查看"用的（惰性、有上限），
     * 这个是给<b>搜索</b>用的（要逐行扫描，本来就得全读）。
     *
     * <p>注意它仍然会把文件读进内存 —— 调用方应该先用
     * {@link ScanRules#isSearchable} 把过大的文件挡掉。
     */
    public static List<String> readAllLines(Path path) throws IOException {
        return Files.readAllLines(path, sniffCharset(path));
    }

    /**
     * 探测文件编码：读头部若干字节试解一次。
     *
     * <p>只读前 8KB 是为了性能 —— 大多数文件的信息量在开头就够判断了。
     *
     * <p><b>一个容易踩的细节</b>：前 8KB 很可能在某个多字节字符的中间被切断，
     * 直接解码会报"非法字节"，从而把一个正常的 UTF-8 文件误判成 GBK。
     * 解法是给解码器传 {@code endOfInput=false} —— 这样末尾不完整的序列
     * 会被当作"还需要更多数据"而不是"编码错误"。
     */
    private static Charset sniffCharset(Path path) throws IOException {
        byte[] head;
        try (var in = Files.newInputStream(path)) {
            head = in.readNBytes(ENCODING_SNIFF_BYTES);
        }
        if (head.length == 0) {
            return StandardCharsets.UTF_8;
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);

        // 注意选的是 decode(ByteBuffer, CharBuffer, boolean) 这个重载 ——
        // 它【不抛异常】，而是返回 CoderResult 让你自己判断。
        // （抛 CharacterCodingException 的是 decode(ByteBuffer) 那个便捷版本。）
        CoderResult result = decoder.decode(
                ByteBuffer.wrap(head),
                CharBuffer.allocate(head.length + 1),
                false);       // ← false：不认为输入到此结束，容忍末尾半截字符

        return result.isError() ? nativeCharset() : StandardCharsets.UTF_8;
    }

    private static String encodingErrorMessage(Path path, Charset tried) {
        String sys = nativeCharset().name();
        return "无法解码文件 " + path.getFileName() + "：它既不是 UTF-8 编码"
                + (tried != null ? "，也不是系统编码 " + sys : "")
                + "。\n"
                + "这通常是二进制文件，或使用了其它编码（如 GB18030、Big5）。\n"
                + "如果是代码/文本文件，可以在外部转成 UTF-8 后再试。";
    }

    // ------------------------------------------------------------------

    /**
     * 人类易读的文件大小。
     *
     * <p><b>为什么不用精确字节数？</b> 因为在这个场景下，
     * 精确值既没有用、又占地方。模型看 {@code 3154 B} 和 {@code 3.1 KB}
     * 得到的信息完全一样 —— "这是个几百行的小文件"。
     * 而一屏列出 50 个文件时，多出来的 3 位数字只是噪音。
     *
     * <p>用 1024 进制（而不是 {@code ModelLimits} 那处的 1000 进制）：
     * 文件大小是计算机内部概念，用户预期就是 1024 进制；
     * 而模型窗口是厂商按十进制宣传的，两者场景不同。
     */
    public static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return (bytes / 1024) + " KB";
        }
        return (bytes / (1024 * 1024)) + " MB";
    }
}
