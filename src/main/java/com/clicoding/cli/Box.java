package com.clicoding.cli;

import java.util.ArrayList;
import java.util.List;

/**
 * 框线几何：可见宽度、折行、围框。
 *
 * <p><b>为什么单独抽一个类？</b> 权限卡片要画边框，而"画得齐不齐"取决于三个纯计算：
 * 可见宽度（ANSI 是 0 宽、中文是 2 列）、按宽度折行、围框。
 * 这三件事<b>不碰颜色也不碰 I/O</b>，塞进 {@link Output} 只会让那个类更臃肿，
 * 而抽出来则能脱离终端单测 —— 把"框线歪了"这种问题在单元测试里就抓住。
 *
 * <p><b>为什么不做成通用 TUI 组件库？</b> 项目里只有权限卡片一处用框，
 * 为一个调用点建组件体系是过度设计。这里只提供卡片真正需要的三件事。
 *
 * <p><b>与颜色的关系</b>：本类只算几何。{@link #displayWidth} 与 {@link #frame}
 * 能正确忽略内容里的 ANSI 转义序列，所以 {@link Output} 可以先上色再围框；
 * {@link #wrap} 则假定输入是<b>纯文本</b>（应先折行、后上色）。
 */
final class Box {

    /** 上左角 */
    private static final char TOP_LEFT = '┌';
    /** 上右角 */
    private static final char TOP_RIGHT = '┐';
    /** 下左角 */
    private static final char BOTTOM_LEFT = '└';
    /** 下右角 */
    private static final char BOTTOM_RIGHT = '┘';
    /** 横线 */
    private static final char HORIZONTAL = '─';
    /** 竖线 */
    private static final char VERTICAL = '│';

    /** 框内正文的左右内边距（各 2 空格） */
    private static final int PADDING = 2;

    private Box() {
    }

    /**
     * 字符串的<b>可见</b>宽度。
     *
     * <p>规则：ANSI 转义序列 0 列（终端不显示它）；全角/CJK 2 列；其余 1 列。
     *
     * <p><b>为什么不能用 {@code String.length()}？</b> 中文一个字占两列，
     * 用 {@code length()} 算出来的 padding 会让中文行把框撑歪 —— 右边框参差不齐。
     * 现有 {@code Output.padRight} 用 {@code length()} 只对 ASCII 的 /help 成立，
     * 不能照搬过来。
     */
    static int displayWidth(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int width = 0;
        int i = 0;
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (c == '\u001B') {
                // ANSI 转义序列：ESC [ … 一个字母结尾。它占 0 列
                i++;
                if (i < len && s.charAt(i) == '[') {
                    i++;
                    while (i < len) {
                        char cc = s.charAt(i++);
                        if ((cc >= 'a' && cc <= 'z') || (cc >= 'A' && cc <= 'Z')) {
                            break;
                        }
                    }
                }
                continue;
            }
            int cp = s.codePointAt(i);
            width += isWide(cp) ? 2 : 1;
            i += Character.charCount(cp);
        }
        return width;
    }

    /**
     * 按可见宽度折行。保留输入里的显式换行；空白行原样保留。
     *
     * <p>ASCII 连续串尽量在空格处断（单词不撕开）；实在没有空格就硬切。
     * CJK 本来就不靠空格分词，可以直接硬切。
     *
     * <p><b>超宽只折不断</b>：截断会砍掉用户做决策的路径或命令尾巴，
     * 而权限确认的全部意义就在于"看清它想干什么"。
     *
     * <p>约定：输入是<b>纯文本</b>（不含 ANSI）—— 折行要数列宽，
     * 而色码在这里只会干扰判断。请先折行、后上色。
     */
    static List<String> wrap(String text, int width) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        int limit = Math.max(1, width);
        for (String paragraph : text.split("\n", -1)) {
            if (paragraph.isEmpty()) {
                out.add("");
                continue;
            }
            StringBuilder line = new StringBuilder();
            int lineW = 0;
            int i = 0;
            int len = paragraph.length();
            while (i < len) {
                int cp = paragraph.codePointAt(i);
                int charCount = Character.charCount(cp);
                String ch = new String(Character.toChars(cp));
                int cw = isWide(cp) ? 2 : 1;

                if (lineW + cw > limit && lineW > 0) {
                    // 【放不下了】分两种情况：
                    // ① 下一个字符就是空格 —— 当前词组已经完整，整行送走、丢掉这个空格。
                    //    不这么做的话 "alpha beta gamma" 宽 10 会被拆成
                    //    "alpha" / "beta gamma"（把 beta 从 alpha 身边撕走了）
                    // ② 否则在最近的空格处断；没有空格就硬切
                    if (ch.equals(" ")) {
                        out.add(stripTrailingSpaces(line));
                        line = new StringBuilder();
                        lineW = 0;
                        i += charCount; // 跳过这个空格本身 —— 它是分隔符，不是内容
                        continue;
                    } else {
                        int space = line.lastIndexOf(" ");
                        if (space > 0) {
                            String head = line.substring(0, space);
                            String tail = line.substring(space + 1);
                            out.add(head);
                            line = new StringBuilder(tail);
                        } else {
                            out.add(line.toString());
                            line = new StringBuilder();
                        }
                    }
                    lineW = displayWidth(line.toString());
                    continue; // 非空格断点：这个字重新算一次，可能能放进新行
                }
                line.append(ch);
                lineW += cw;
                i += charCount;
            }
            out.add(stripTrailingSpaces(line));
        }
        return out;
    }

    /**
     * 生成完整框：上边（含标题）+ 正文行 + 下边。
     *
     * <p>返回的每一行都是 {@code totalWidth} 的可见宽度（内容里带 ANSI 也算得准），
     * <b>但本类不上色</b> —— 边框字符要什么颜色是 {@link Output} 的事。
     *
     * <p>正文行的布局：{@code │} + 2 空格 + 内容 + 2 空格 + {@code │}，
     * 内容区宽度 = {@code totalWidth - 6}。调用方要保证内容不超宽
     * （{@link #wrap} 过即可）。
     *
     * <p>标题嵌进上边框：{@code ┌─ 标题 ────┐}。标题过长会得到 0 根横线，
     * 但<b>不会自动截断</b> —— 截断由 {@link Output} 用 {@code abbreviate} 做，
     * 因为"怎么缩略"是展示策略，不是几何。
     *
     * @param bodyLines 正文行，可为空（此时画一行空正文）
     * @param title     上边框标题，可为 {@code null} 或空（此时上边框是纯横线）
     * @param totalWidth 整框可见宽度（含两侧竖线）
     */
    static List<String> frame(List<String> bodyLines, String title, int totalWidth) {
        int width = Math.max(totalWidth, 6); // 再窄也要放得下 │ + 2 + 2 + │
        List<String> lines = new ArrayList<>();
        lines.add(topLine(title, width));

        List<String> body = (bodyLines == null || bodyLines.isEmpty())
                ? List.of("")
                : bodyLines;
        int contentWidth = width - 2 - PADDING * 2;
        for (String content : body) {
            StringBuilder sb = new StringBuilder(width);
            sb.append(VERTICAL);
            sb.append(" ".repeat(PADDING));
            sb.append(content);
            int pad = contentWidth - displayWidth(content);
            if (pad > 0) {
                sb.append(" ".repeat(pad));
            }
            sb.append(" ".repeat(PADDING));
            sb.append(VERTICAL);
            lines.add(sb.toString());
        }

        lines.add(BOTTOM_LEFT + String.valueOf(HORIZONTAL).repeat(width - 2) + BOTTOM_RIGHT);
        return lines;
    }

    private static String topLine(String title, int width) {
        if (title == null || title.isEmpty()) {
            return TOP_LEFT + String.valueOf(HORIZONTAL).repeat(width - 2) + TOP_RIGHT;
        }
        // ┌─ 标题 ────┐ ：视觉上是 ┌ + ─ + 空格 + 标题 + 空格 + ─*n + ┐
        // 总宽 = 1+1+1+titleW+1+n+1 = titleW + n + 5  →  n = width - 5 - titleW
        int dashes = width - 5 - displayWidth(title);
        if (dashes < 0) {
            dashes = 0;
        }
        // 【陷阱】TOP_LEFT 和 HORIZONTAL 都是 char，写成 TOP_LEFT + HORIZONTAL
        // 会触发 Java 的 char+char 整数加法（0x250C + 0x2500 = 18956），
        // 拼出来的是 "18956" 而不是 "┌─"。必须先有一个 String 参与拼接。
        return String.valueOf(TOP_LEFT) + HORIZONTAL + " " + title + " "
                + String.valueOf(HORIZONTAL).repeat(dashes) + TOP_RIGHT;
    }

    /** 去掉行尾空格 —— 断点处的空格是分隔符，不该出现在行里 */
    private static String stripTrailingSpaces(StringBuilder sb) {
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        return sb.substring(0, end);
    }

    /** 全角判定：CJK、假名、谚文、全角符号都占 2 列 */
    private static boolean isWide(int cp) {
        return (cp >= 0x1100 && cp <= 0x115F)     // 谚文字母
                || (cp >= 0x2E80 && cp <= 0x303E) // CJK 部首、康熙部首、CJK 符号
                || (cp >= 0x3041 && cp <= 0x33FF) // 假名、注音、CJK 兼容
                || (cp >= 0x3400 && cp <= 0x4DBF) // CJK 扩展 A
                || (cp >= 0x4E00 && cp <= 0x9FFF) // CJK 统一汉字
                || (cp >= 0xA000 && cp <= 0xA4CF) // 彝文
                || (cp >= 0xAC00 && cp <= 0xD7A3) // 谚文音节
                || (cp >= 0xF900 && cp <= 0xFAFF) // CJK 兼容汉字
                || (cp >= 0xFE30 && cp <= 0xFE4F) // CJK 兼容形式
                || (cp >= 0xFF00 && cp <= 0xFF60) // 全角字母数字
                || (cp >= 0xFFE0 && cp <= 0xFFE6); // 全角符号
    }
}
