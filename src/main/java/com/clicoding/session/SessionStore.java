package com.clicoding.session;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 会话存储 —— 管目录、管列表、管创建与恢复。
 *
 * <p>{@link Transcript} 负责"一个文件怎么读写"，这个类负责
 * <b>"文件放哪、有哪些、用哪个"</b>。两者分开的理由和 Day 8 把遍历规则
 * 抽成 {@code ScanRules} 一样：把"格式"和"位置"这两件会各自变化的事拆开。
 *
 * <h2>目录结构</h2>
 * <pre>
 *   ~/.clicoding/projects/
 *   └── F--JavaStudy-CliCoding/          ← 按项目分目录
 *       ├── project.json                  {"path":"F:\\JavaStudy\\CliCoding"}
 *       └── sessions/
 *           ├── 20260922-143012-a1b2.jsonl
 *           └── 20260922-150233-c3d4.jsonl
 * </pre>
 *
 * <h2>为什么按项目分目录，而不是所有会话堆在一起？</h2>
 *
 * <p>因为会话是有<b>归属</b>的：一份历史里的"读一下 pom.xml"、"改一下 Main.java"
 * 都相对于当时的项目根目录才有意义。堆在一起的话，
 * {@code --resume} 会列出你在别的项目里说过的话，
 * 用户得靠记忆分辨哪条属于当前项目 —— 而"当前项目"恰恰是程序自己知道的信息，
 * 没道理把这个负担丢给用户。
 *
 * <p>（Claude Code 用的也是这套结构，原因相同。）
 *
 * <h2>目录名怎么来的：可读的 slug + 防碰撞的校验</h2>
 *
 * <p>把绝对路径里的非法字符替换成 {@code -}，就得到一个<b>人一眼能认出来</b>的目录名：
 * {@code F:\JavaStudy\CliCoding} → {@code F--JavaStudy-CliCoding}。
 * 可读是有实际价值的 —— 用户想清理磁盘时，得能看懂
 * "这个目录占了几百 MB，它是我哪个项目的"。
 *
 * <p>但字符替换必然<b>有损</b>：{@code /a/b-c} 和 {@code /a-b/c} 会得到同一个名字。
 * 直接信任这个名字，就等于"另一个项目的历史可能被写进你的目录里"。
 *
 * <p>解法是在目录里放一个 {@code project.json} 记下<b>真实绝对路径</b>：
 * 打开目录前先核对，对不上就换一个带哈希后缀的目录。
 * <b>名字用来给人看，校验用来保证正确</b> —— 两件事各司其职，
 * 而不是硬把两者塞进同一个字符串里。
 */
public final class SessionStore {

    private static final String SESSIONS_SUBDIR = "sessions";
    private static final String MARKER_FILE = "project.json";
    private static final String SESSION_SUFFIX = ".jsonl";

    /**
     * 子 Agent 记录的存放处（Day 13）。
     *
     * <p>放在一个专门的一级子目录里，是为了让"哪些文件是会话"这件事
     * 由目录结构本身回答 —— 见 {@link #createSubAgent} 的说明。
     */
    private static final String SUB_AGENT_SUBDIR = "sub";

    /** 记录文件名里任务简述的最大长度。文件名是给人看的，太长反而不好扫 */
    private static final int MAX_LABEL_LENGTH = 24;

    /** slug 太长会撞上文件系统的单段名长度上限，超过就截断加哈希 */
    private static final int MAX_SLUG_LENGTH = 80;

    private final Path projectDir;
    private final Path sessionsDir;
    private final Path workspace;

    private SessionStore(Path projectsRoot, Path workspace) throws IOException {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.projectDir = resolveProjectDir(projectsRoot, this.workspace);
        this.sessionsDir = projectDir.resolve(SESSIONS_SUBDIR);
        Files.createDirectories(sessionsDir);

        // 权限加固：只有属主能读写。
        // 非 POSIX 平台（Windows）无操作 —— 见 PrivateFiles 的类注释
        PrivateFiles.asDirectory(projectsRoot);
        PrivateFiles.asDirectory(projectDir);
        PrivateFiles.asDirectory(sessionsDir);
    }

    /** 生产入口：会话存在 {@code ~/.clicoding/projects} 下 */
    public static SessionStore forWorkspace(Path workspace) throws IOException {
        return new SessionStore(defaultProjectsRoot(), workspace);
    }

    /**
     * 可注入根目录的版本 —— <b>为了测试</b>。
     *
     * <p>否则每个测试都会往真实的 {@code ~/.clicoding} 里写东西：
     * 测试之间互相干扰、污染开发者本人的会话列表，而且还没法断言目录结构。
     * 参数化根目录之后，测试用临时目录，跑完即弃。
     * （和 Day 2 把 {@code ConfigLoader} 的三个输入源做成参数是同一个理由。）
     */
    public static SessionStore at(Path projectsRoot, Path workspace) throws IOException {
        return new SessionStore(projectsRoot, workspace);
    }

    public static Path defaultProjectsRoot() {
        return Path.of(System.getProperty("user.home"), ".clicoding", "projects");
    }

    public Path projectDir() {
        return projectDir;
    }

    public Path sessionsDir() {
        return sessionsDir;
    }

    public Path workspace() {
        return workspace;
    }

    // ==================================================================
    // 创建 / 恢复
    // ==================================================================

    /**
     * 开一个全新会话。
     *
     * <p>在这里就把文件建出来（而不是等第一条消息）—— 这样"会话存在"
     * 这件事从第一秒起就是真的，用户能看到它、能 {@code /resume} 到它。
     * 代价是空会话会留下一个只有两行的文件，可以接受。
     */
    public Transcript create(String model) throws IOException {
        // 【为什么要重试】newSessionId 里的随机后缀只是把撞名概率降得很低，
        // <b>并不能保证唯一</b> —— 而 Transcript.open 用的是 CREATE_NEW，
        // 撞名的结果不是覆盖，而是直接失败。
        //
        // 真正保证唯一的是这里的"文件已存在就换一个"。
        // <b>随机数负责把概率压下去，存在性检查负责把可能性归零</b> ——
        // 两者分工不同，缺一不可。只靠前者会有偶发失败，只靠后者则会在
        // id 生成规则单调时（比如同一秒内连续创建）频繁重试。
        //
        // （这套"可读/简短的名字 + 一次确定性的校验"和项目目录那套
        //   slug + project.json 是同一个思路。）
        for (int attempt = 0; attempt < 20; attempt++) {
            String id = newSessionId();
            Path file = fileFor(id);
            if (!Files.exists(file)) {
                return Transcript.open(file, SessionMeta.create(id, model, workspace), List.of());
            }
        }
        throw new IOException("无法分配新的会话 id：连续 20 次都撞名，请检查 " + sessionsDir);
    }

    /**
     * 为一次子 Agent 任务开一份旁路记录（Day 13）。
     *
     * <p><b>为什么放在子目录里而不是和会话文件并列？</b>
     *
     * <p>因为主会话列表是用 {@code Files.list(sessionsDir)} 扫出来的，
     * 而那个列表是给用户挑"我要恢复哪一个"用的。子 Agent 的记录<b>不是会话</b> ——
     * 它没有独立的开始与结束，只是某次会话中途的一段过程，
     * 混进列表里会让"历史会话"这个词失去意义（一次对话可能产生十几份子记录）。
     *
     * <p>放进 {@code sub/<父 id>/} 之后，过滤是<b>结构性的</b>：
     * {@code isSessionFile} 要求是普通文件，而这里是一层目录，天然被跳过。
     * <b>不用在列表代码里加一个"记住要排除子记录"的判断</b> ——
     * 那种判断迟早会有人漏掉（这和 Day 10 把消息通知收敛到 Conversation
     * 是同一个思路：让正确成为结构性的，而不是靠记得）。
     *
     * <p>文件名形如 {@code 1.找出所有TODO.jsonl}：序号保证唯一，
     * 后面那截是给人看的 —— 用户翻目录时不用逐个打开就知道哪个是哪个。
     *
     * @param parentId 父会话 id，用作子目录名
     * @param index    本次会话内第几次子任务，从 1 开始
     * @param label    任务简述，会被清理成合法的文件名片段；可为 null
     * @param model    当前模型，写进子记录的元数据
     */
    public Transcript createSubAgent(String parentId, int index, String label, String model)
            throws IOException {
        Path dir = sessionsDir.resolve(SUB_AGENT_SUBDIR).resolve(parentId);
        Files.createDirectories(dir);
        PrivateFiles.asDirectory(dir);

        Path file = dir.resolve(index + labelSuffix(label) + SESSION_SUFFIX);
        // id 用 '#' 分隔而不是 '-'：会话 id 本身含 '-'（形如 20260922-143012-a1b2），
        // 再用 '-' 拼接会让"20260922-143012-a1b2#1"退化成一段读不出结构的字符串
        String id = parentId + "#" + index;
        return Transcript.open(file, SessionMeta.create(id, model, workspace), List.of());
    }

    /**
     * 把任务简述变成可以安全放进文件名的后缀。
     *
     * <p>清理分三步，每一步都对应一类真实会出问题的情况：
     * <ol>
     *   <li>去掉路径分隔符和 Windows 保留字符 —— 否则 {@code Files.resolve}
     *       会被解释成路径穿越，或者直接抛 {@code InvalidPathException}</li>
     *   <li>去掉控制字符 —— 模型生成的描述里偶尔混进换行和制表符</li>
     *   <li>限制长度 —— 一个啰嗦的 description 会让文件名长到超出文件系统上限</li>
     * </ol>
     *
     * <p>清理完全是<b>尽力而为</b>：任务简述只是给人看的标签，
     * 它一个字都不剩也不影响记录本身可用（文件名退化成纯序号）。
     * <b>为一个展示字段让功能失败，是本末倒置。</b>
     */
    private static String labelSuffix(String label) {
        if (label == null || label.isBlank()) {
            return "";
        }
        String cleaned = label.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ")
                .replaceAll("\\s+", " ")
                .strip();
        if (cleaned.isEmpty()) {
            return "";
        }
        if (cleaned.length() > MAX_LABEL_LENGTH) {
            cleaned = cleaned.substring(0, MAX_LABEL_LENGTH);
        }
        return "." + cleaned;
    }

    /**
     * 从已有会话恢复。
     *
     * <p><b>恢复 = 读取旧文件 + 新建一个会话文件 + 把历史搬过去。</b>
     * 注意这里没有"在原文件上继续追加" —— 那看起来更省事，
     * 但会让一次会话的边界变得模糊：文件的开头是三小时前，结尾是现在，
     * 中间跨了好几次"重新开始"。新开一个文件，历史的断点就是清楚的。
     *
     * <p><b>代价是历史被复制了一份</b>（文件体积翻倍）。
     * 之所以接受，是因为这样每个会话文件都是<b>自包含</b>的：
     * 单看一个文件就能恢复出完整历史，不需要沿着"父会话"引用一路追溯。
     * 而那种引用链是脆的 —— 删掉中间一个文件，后面的全都读不出来了。
     * 一段几 MB 的对话换一个不脆的结构，很划算。
     *
     * @param id    要恢复的会话 id
     * @param model 当前使用的模型（写进新会话的元数据）
     */
    public Transcript resume(String id, String model) throws IOException {
        Path source = fileOf(id);
        if (source == null || !Files.isRegularFile(source)) {
            throw new IOException("找不到会话：" + id + "（可输入 /sessions 查看可用会话）");
        }

        Transcript.Loaded loaded = Transcript.read(source);

        // 【来源 id 优先信元数据，坏了就用文件名兜底】
        // 旧会话的 id 就是它的文件名（去掉后缀），和首行写没写对没有关系。
        // 只信 meta 的话，一个被改坏的首行会让"✓ 已恢复会话 xxx"凭空消失
        String sourceId = (loaded.meta() != null && loaded.meta().id() != null)
                ? loaded.meta().id()
                : id;

        // 修剪也要在构造 meta 之前 —— 修剪的说明要写进元数据的 recoveredNote
        Cleaned cleaned = sanitize(loaded.entries());

        String newId = newSessionId();
        SessionMeta meta = SessionMeta.resumed(loaded.meta(), newId, workspace, sourceId,
                cleaned.notes().isEmpty() ? null : String.join("；", cleaned.notes()));

        Transcript transcript = Transcript.open(fileFor(newId), meta, cleaned.entries());

        // 把上一次留下的问题带到这一次来展示 —— 否则那些问题只会在恢复的那个瞬间
        // 出现在内存里，用户没看到就永远消失了
        List<String> inherited = new ArrayList<>(loaded.problems());
        inherited.addAll(cleaned.notes());
        if (!loaded.ended()) {
            inherited.add("上一次会话没有正常结束（未找到结束记录）——"
                    + "可能是被强制关闭、崩溃或断电。历史已恢复到中断处");
        }
        String oldModel = loaded.meta() == null ? null : loaded.meta().model();
        if (oldModel != null && model != null && !oldModel.equals(model)) {
            // 不是错误，但值得说 —— 换模型恢复出来的对话，风格会明显不一致
            inherited.add("这份历史由 " + oldModel + " 产生，当前使用的是 " + model);
        }
        transcript.inheritProblems(inherited);
        // 摘要跟着历史一起搬过来 —— 否则模型会看到一个"从中间开始"的对话
        transcript.inheritSummaries(loaded.summaries());
        return transcript;
    }

    /**
     * 把恢复到内存里的历史<b>修成一份能直接用的东西</b>。
     *
     * <p>它做两件事，分别对付两种"断裂"：
     * <ol>
     *   <li>{@link #dropDanglingTail} —— 崩溃留下的<b>尾部</b>断口</li>
     *   <li>{@link #repairPairing} —— 文件被外部改动留下的<b>中间</b>断口</li>
     * </ol>
     *
     * <p><b>两件事都在这里做、而不是"恢复之后再修"，是有原因的：</b>
     * transcript 是只追加的，文件一旦写出去了，想撤回就只能再追加一条
     * rollback 事件。与其如此，不如在文件产生之前就把干净的版本算好 ——
     * 新文件从第一行起就是自洽的，内存里的历史和文件里的记录严格一致，
     * 不需要任何事后补救。
     *
     * <p><b>通用原则：在构造持久化数据之前把数据修好，而不是存下去之后再改。</b>
     */
    private static Cleaned sanitize(List<Transcript.Entry> entries) {
        List<Transcript.Entry> cleaned = new ArrayList<>(entries);
        List<String> notes = new ArrayList<>();

        dropDanglingTail(cleaned, notes);
        repairPairing(cleaned, notes);

        return new Cleaned(List.copyOf(cleaned), List.copyOf(notes));
    }

    /**
     * 丢掉"被截断的尾巴"。
     *
     * <p><b>什么情况下尾巴会被截断？</b> 崩溃可能停在写入的任意两步之间，
     * 而"请求调用工具"和"回传执行结果"之间恰好是一个危险的空档：
     *
     * <pre>
     *   ① 模型请求调用 read_file       ← 这一行已经写进文件
     *   ✗ 崩溃在这里
     *   ② 执行工具、把结果写回文件      ← 永远没发生
     * </pre>
     *
     * <p>恢复出来的历史就以一条"声明要调用工具、却没有任何结果"的消息结尾。
     * 这种历史<b>不能再发出去</b>：模型调了工具却没拿到结果，
     * 服务端也可能因为 tool_calls 与 tool 结果数量不匹配而直接拒绝请求。
     *
     * <p><b>为什么丢掉的不是那整轮对话？</b>
     * 因为只有"没有结果的那一次调用"是残缺的，它前面所有内容都是完整的。
     * 从尾巴开始往前退，退到第一条完整消息为止 —— 损失被压缩到最小。
     *
     * <p><b>为什么这里直接丢掉、而中间的同类问题却要"补一条说明"？</b>
     * 因为把握程度不同。走到这一步说明它<b>就是最后一条</b> ——
     * 工具几乎不可能已经执行过（结果写在请求后面，而后面什么都没有）。
     * 中间那种断口则很可能有副作用已经发生，删掉就等于抹掉事实。
     *
     * <p>而"以 user 或 tool 结尾"的情况也不在这里处理。它们同样是悬空的，
     * 但那两种是<b>合法消息</b>，删掉就是篡改历史；正确做法是补一句话把序列接上，
     * 那是 {@code Conversation.danglingTailNote()} 的职责。
     * <b>能丢的丢，不能丢的补</b> —— 区别在于那条消息本身是否自洽。
     */
    private static void dropDanglingTail(List<Transcript.Entry> cleaned, List<String> notes) {
        while (!cleaned.isEmpty()) {
            ChatMessage last = cleaned.get(cleaned.size() - 1).message();
            if (last.role() != Role.ASSISTANT || !last.hasToolCalls()) {
                break;
            }
            // 它是最后一条，说明后面不可能有对应的结果 —— 无论请求了几个工具都一样
            String names = last.toolCalls().stream()
                    .map(ToolCall::name)
                    .collect(Collectors.joining(", "));
            cleaned.remove(cleaned.size() - 1);
            notes.add("上一次会话在工具调用处被中断：请求调用 " + names
                    + " 之后就没有下文了，已丢弃这次没有结果的调用");
        }
    }

    /**
     * 补在"结果丢了"的工具调用后面的说明。
     *
     * <p><b>措辞要诚实</b>：我们只知道结果没了，<b>不知道那次调用到底执行了没有</b>。
     * 直接说"执行失败"是编造事实 —— 而模型会拿它当依据继续推理。
     * 所以明确写出"结果丢失，别假设它失败了"，让模型自己去确认。
     */
    private static final String LOST_RESULT_NOTE =
            "[系统] 这次调用的执行结果在会话文件中丢失了（文件可能被外部修改或损坏）。"
                    + "请不要假设它执行失败 —— 它可能已经生效，必要时重新确认一次。";

    /**
     * 修复历史<b>中间</b>的配对断裂 —— 这是 {@link #dropDanglingTail} 管不到的地方。
     *
     * <p><b>和"尾部截断"的区别在这里：</b>
     *
     * <pre>
     *   尾部截断（崩溃）：… assistant[tool_calls]  ✗ 后面什么都没有
     *   中间断裂（文件被改）：… assistant[tool_calls] … 别的消息 … tool「结果」
     *                                                    ↑ 结果没了，但后面还有内容
     * </pre>
     *
     * <p>触发原因不同：尾部的断口是崩溃造成的，中间的断口只可能是
     * <b>文件被外部编辑过</b>（手工删了一行、磁盘错误、同步工具冲突）。
     *
     * <p><b>为什么必须处理？</b> 服务端会拒绝"声称调用了工具、却没有对应结果"的历史，
     * 而 {@code Repl} 恢复后并不做配对校验 —— 于是症状是：
     * 这个会话<b>从此每次提问都被服务端拒绝</b>，用户看到的是一句 HTTP 400，
     * 完全联想不到是会话文件的问题 —— 文件明明在那儿，恢复时也没报错。
     *
     * <p><b>修法分两种，依据是"那条消息本身还能不能站得住"：</b>
     * <ul>
     *   <li><b>有结果、没请求</b>（孤儿结果）→ <b>丢掉</b>。
     *       它是一条没有来由的消息，服务端会直接拒绝，而且留着也没法解释</li>
     *   <li><b>有请求、没结果</b>（悬空请求）→ <b>补一条说明</b>。
     *       这条请求是真的发生过（模型确实调了工具），删掉就等于篡改历史；
     *       补一句"结果丢了"既补全了配对，又保留了事实</li>
     * </ul>
     *
     * <p>注意尾部的悬空请求不归这里管 —— 它已经被 {@code dropDanglingTail}
     * 丢掉了（那里是崩溃，我们知道工具还没跑；这里的结果丢失可能已经产生了副作用，
     * 所以只能说明、不能抹掉）。<b>同样是"没有结果"，两处的处置不同，
     * 因为我们对"到底发生了什么"的把握程度不同。</b>
     */
    private static void repairPairing(List<Transcript.Entry> entries, List<String> notes) {
        // 第一遍：所有被请求过的 id
        Set<String> requested = new LinkedHashSet<>();
        for (Transcript.Entry entry : entries) {
            ChatMessage message = entry.message();
            if (message.role() == Role.ASSISTANT && message.hasToolCalls()) {
                for (ToolCall call : message.toolCalls()) {
                    requested.add(call.id());
                }
            }
        }

        // 第二遍：真正拿到了结果的 id。
        // 全局先算一遍是必要的 —— 结果总是跟在请求【后面】，
        // 走到请求那一条时还没机会看到它
        Set<String> answered = new HashSet<>();
        for (Transcript.Entry entry : entries) {
            ChatMessage message = entry.message();
            if (message.role() == Role.TOOL && requested.contains(message.toolCallId())) {
                answered.add(message.toolCallId());
            }
        }

        // 第三遍：重建
        List<Transcript.Entry> repaired = new ArrayList<>(entries.size() + 4);
        int orphans = 0;
        int filled = 0;

        for (Transcript.Entry entry : entries) {
            ChatMessage message = entry.message();

            if (message.role() == Role.TOOL && !requested.contains(message.toolCallId())) {
                orphans++;
                continue;
            }
            repaired.add(entry);

            if (message.role() == Role.ASSISTANT && message.hasToolCalls()) {
                for (ToolCall call : message.toolCalls()) {
                    if (!answered.contains(call.id())) {
                        // 用触发它的那条消息的时间戳 —— 这次调用发生在那个时刻，
                        // 补的说明理应落在同一时间点上（用 now() 会让时间线前后错乱）
                        repaired.add(new Transcript.Entry(
                                ChatMessage.tool(call.id(), LOST_RESULT_NOTE),
                                entry.timestampOrEmpty()));
                        filled++;
                    }
                }
            }
        }

        if (orphans > 0) {
            notes.add("历史中有 " + orphans + " 条工具结果找不到对应的调用请求，已丢弃"
                    + "（文件可能被外部修改过）");
        }
        if (filled > 0) {
            notes.add("历史中有 " + filled + " 次工具调用丢失了执行结果，已补上说明"
                    + "（不补的话这段历史无法继续使用）");
        }
        entries.clear();
        entries.addAll(repaired);
    }

    /** 修剪的结果：干净的历史 + 修剪时产生的说明 */
    private record Cleaned(List<Transcript.Entry> entries, List<String> notes) {
    }

    // ==================================================================
    // 列表
    // ==================================================================

    /**
     * 列出本项目的所有会话，最近的排在前面。
     *
     * <p>用 {@link Transcript#summarize} 逐个<b>轻量扫描</b>，不加载完整历史 ——
     * 列表页不该为详情页的数据付代价（详见那个方法的注释）。
     */
    public List<SessionInfo> list() throws IOException {
        if (!Files.isDirectory(sessionsDir)) {
            return List.of();
        }
        List<SessionInfo> result = new ArrayList<>();
        try (Stream<Path> stream = Files.list(sessionsDir)) {
            for (Path file : stream.filter(SessionStore::isSessionFile).toList()) {
                result.add(describe(file));
            }
        }
        // 最近的排前面。startedAt 保证非空，所以这里不用担心空值排序的麻烦
        result.sort(Comparator.comparing(SessionInfo::startedAt).reversed());
        return result;
    }

    /** 最近的一个会话；没有任何会话时返回空 */
    public SessionInfo latest() throws IOException {
        List<SessionInfo> all = list();
        return all.isEmpty() ? null : all.get(0);
    }

    private SessionInfo describe(Path file) {
        String id = idOf(file);
        long size;
        Instant modified;
        try {
            size = Files.size(file);
            modified = Files.getLastModifiedTime(file).toInstant();
        } catch (IOException e) {
            size = 0;
            modified = Instant.now();
        }

        Transcript.Summary summary;
        try {
            summary = Transcript.summarize(file);
        } catch (IOException e) {
            // 读不出来也要列出来：让用户知道"这里有个会话，但它坏了"，
            // 比让它从列表里静默消失要好得多 —— 后者会让用户以为程序把文件删了
            return new SessionInfo(id, file, modified, null, false, null, 0, null, size,
                    List.of("无法读取：" + e.getMessage()));
        }

        String startedAtRaw = summary.meta() == null ? null : summary.meta().startedAt();
        Instant startedAt = parseInstant(startedAtRaw);
        if (startedAt == null) {
            // 元数据缺失（旧格式、损坏、手工创建的文件）时退回文件修改时间。
            // startedAt 是排序键，让它为空会让列表顺序变得随机 ——
            // 一个"不精确但稳定"的顺序，好过"精确但会突然错乱"
            startedAt = modified;
        }

        return new SessionInfo(
                id,
                file,
                startedAt,
                parseInstant(summary.endTimestamp()),
                summary.ended(),
                summary.meta() == null ? null : summary.meta().model(),
                summary.messageCount(),
                summary.preview(),
                size,
                summary.problems());
    }

    // ==================================================================
    // 删除
    // ==================================================================

    /**
     * 删除一个历史会话 —— 连同它的 {@code sub/<id>/} 旁路记录（Day 15）。
     *
     * <p><b>为什么补这个能力：</b>恢复会话会复制完整历史（见 {@link #resume}），
     * 会话目录只增不减。"程序不依赖任何一份特定的历史"意味着删除是安全的 ——
     * 但一直让用户手删文件，就等于把清理当成不存在的功能（CODE-REVIEW R3-P3-4）。
     *
     * <p><b>子 Agent 记录为什么要跟着删：</b>它从属于这次会话（存放在
     * {@code sub/<父 id>/} 下），父会话没了它就是孤儿。留着它只会让目录继续膨胀，
     * 而它单看并不自包含（是某次会话中途的一段过程）。
     * 只删本 id 的子目录 —— 兄弟会话的 {@code sub/<其他 id>/} 不受影响。
     *
     * <p><b>幂等：</b>id 合法但文件已不存在时返回 {@code 0}，不报错 ——
     * 清理命令可能被重复执行，第二次不该看到失败。
     *
     * @param id 会话 id（文件名去掉后缀）
     * @return 释放的字节数（主文件 + 旁路记录）
     * @throws IllegalArgumentException id 非法（空、含路径分隔符、越出会话目录）
     */
    public long delete(String id) throws IOException {
        Path file = fileOf(id);
        if (file == null) {
            // 和 resume 同一把尺子：id 穿越是输入非法，不是"找不到"
            throw new IllegalArgumentException("非法的会话 id：" + id);
        }
        long freed = 0;
        if (Files.isRegularFile(file)) {
            freed += Files.size(file);
            Files.delete(file);
        }
        // id 已经过 fileOf 校验（不含分隔符），这一层 resolve 不可能穿越；
        // normalize + 前缀检查保留是和 fileOf 同一防御口径
        Path subDir = sessionsDir.resolve(SUB_AGENT_SUBDIR).resolve(id).normalize();
        if (subDir.startsWith(sessionsDir) && Files.isDirectory(subDir)) {
            freed += deleteTree(subDir);
        }
        return freed;
    }

    /** 递归删除一棵小目录树，返回其中文件的总字节数。逆序删除：先文件后目录 */
    private static long deleteTree(Path dir) throws IOException {
        long freed = 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                if (Files.isRegularFile(path)) {
                    freed += Files.size(path);
                }
                Files.delete(path);
            }
        }
        return freed;
    }

    // ==================================================================
    // 路径
    // ==================================================================

    private Path fileFor(String id) {
        return sessionsDir.resolve(id + SESSION_SUFFIX);
    }

    /**
     * 由 id 反查文件，<b>并挡住路径穿越</b>。
     *
     * <p>id 是从命令行（{@code --resume=xxx}）或用户输入里来的，
     * 可能被构造成 {@code ../../.ssh/id_rsa} 这种形式 ——
     * 拼接之后就成了"读取任意文件"。
     *
     * <p>防御是两步，和 Day 6 的 {@code Workspace} 完全一致：
     * <b>先 {@link Path#normalize()} 消解 {@code ..}，再校验前缀</b>。
     * 只做字符串检查（比如"含 {@code ..} 就拒绝"）是挡不住的。
     *
     * @return 合法的文件路径；id 越界时返回 null
     */
    private Path fileOf(String id) {
        if (id == null || id.isBlank() || id.contains("/") || id.contains("\\")) {
            return null;
        }
        Path candidate = sessionsDir.resolve(id + SESSION_SUFFIX).normalize();
        if (!candidate.startsWith(sessionsDir)) {
            return null;
        }
        return candidate;
    }

    private static boolean isSessionFile(Path file) {
        return Files.isRegularFile(file)
                && file.getFileName().toString().endsWith(SESSION_SUFFIX);
    }

    private static String idOf(Path file) {
        String name = file.getFileName().toString();
        return name.substring(0, name.length() - SESSION_SUFFIX.length());
    }

    // ==================================================================
    // 项目目录的定位
    // ==================================================================

    /**
     * 找到（或创建）本项目对应的目录。
     *
     * <p>三条分支：
     * <ol>
     *   <li>目录不存在 → 建目录 + 写下标记，直接用</li>
     *   <li>目录存在且标记里的路径<b>就是本项目</b> → 直接用</li>
     *   <li>目录存在但标记对不上（或读不出来）→ 换一个带哈希后缀的目录</li>
     * </ol>
     *
     * <p><b>第 3 条为什么把"读不出来"也算作撞名？</b>
     * 因为读不出来就无法判断这个目录属于谁。这时候"占用它"是在赌 ——
     * 赌输了就是把另一个项目的历史写进别人的目录。
     * 换一个没人用的新目录则完全没有风险。
     * <b>无法判断时选那条不会破坏已有数据的路</b> ——
     * 和 Day 9 权限系统"询问器缺失时默认拒绝"是同一条原则。
     */
    private static Path resolveProjectDir(Path projectsRoot, Path workspace) throws IOException {
        String absolute = workspace.toString();
        String slug = slugify(absolute);
        Path dir = projectsRoot.resolve(slug);
        Path marker = dir.resolve(MARKER_FILE);

        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
            writeMarker(marker, absolute);
            return dir;
        }

        String recorded = readMarker(marker);
        if (absolute.equals(recorded)) {
            return dir;
        }

        // 撞名（或者标记不可读）：换一个确定唯一的目录。
        // 8 位十六进制 = 32 bit，两个不同路径撞到同一个值的概率可以忽略
        Path fallback = projectsRoot.resolve(slug + "-" + shortHash(absolute));
        Files.createDirectories(fallback);
        writeMarker(fallback.resolve(MARKER_FILE), absolute);
        return fallback;
    }

    private static String readMarker(Path marker) {
        try {
            if (!Files.isRegularFile(marker)) {
                return null;
            }
            String text = Files.readString(marker, StandardCharsets.UTF_8);
            int start = text.indexOf('"');
            if (start < 0) {
                return null;
            }
            int end = text.lastIndexOf('"');
            if (end <= start) {
                return null;
            }
            // 手工取出 path 字段的值。这里刻意不用 Jackson：
            // 标记文件是我们自己写的两行 JSON，而 SessionStore 不该为了它
            // 引入对 JSON 库的依赖 —— 读不出来就当撞名处理，逻辑上本来就安全
            String body = text.substring(start + 1, end);
            if (body.startsWith("path")) {
                int colon = body.indexOf(':');
                body = body.substring(colon + 1).strip();
                body = body.replaceAll("^\"|\"$", "");
            }
            return unescape(body);
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeMarker(Path marker, String absolutePath) throws IOException {
        Files.createDirectories(marker.getParent());
        String json = "{\n  \"path\": \"" + escape(absolutePath) + "\"\n}\n";
        Files.writeString(marker, json, StandardCharsets.UTF_8);
    }

    /**
     * 把绝对路径变成一个能当目录名的字符串。
     *
     * <p>{@code F:\JavaStudy\CliCoding} → {@code F--JavaStudy-CliCoding}
     * （冒号和反斜杠各变成一个横线）。
     *
     * <p><b>不折叠连续的横线</b>：折叠会让 {@code /a-b/c} 和 {@code /a/b/c}
     * 直接撞成同一个名字，而保留的话它们至少还不同。
     * 名字里的信息越少，需要靠 {@code project.json} 兜底的场合就越多。
     */
    static String slugify(String absolutePath) {
        String absolute = absolutePath;
        StringBuilder sb = new StringBuilder(absolute.length());
        for (int i = 0; i < absolute.length(); i++) {
            char c = absolute.charAt(i);
            // 保留字母数字和 . _，其余（冒号、分隔符、空格、中文……）一律换成横线。
            // 中文其实能当目录名，但它会让目录在别的工具里显示成乱码或问号，
            // 反而不如统一的横线可读
            sb.append(isSlugChar(c) ? c : '-');
        }
        String slug = trimDashes(sb.toString());

        if (slug.isEmpty()) {
            // 极端情况：路径全是不认识的字符（比如整条路径都是中文）
            slug = "project";
        }
        if (slug.length() > MAX_SLUG_LENGTH) {
            slug = slug.substring(0, MAX_SLUG_LENGTH) + "-" + shortHash(absolute);
        }
        return slug;
    }

    private static boolean isSlugChar(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-';
    }

    private static String trimDashes(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '-') {
            start++;
        }
        while (end > start && s.charAt(end - 1) == '-') {
            end--;
        }
        return s.substring(start, end);
    }

    /** 路径的短哈希，用于消歧。取 SHA-256 的前 4 字节 */
    static String shortHash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须提供的算法，正常环境到不了这里
            return Integer.toUnsignedString(value.hashCode(), 16);
        }
    }

    // ==================================================================
    // 小工具
    // ==================================================================

    /**
     * 生成会话 id：时间戳 + 4 位随机后缀。
     *
     * <p>为什么加随机后缀？因为只有时间戳的话，<b>同一秒内创建两个会话就会撞名</b>
     * —— 而 {@code Transcript.open} 用的是 {@code CREATE_NEW}，
     * 撞名的结果不是覆盖，而是直接失败。
     *
     * <p><b>但这个后缀不足以保证唯一。</b> 4 位十六进制只有 65536 种可能，
     * 同一秒内生成 200 个 id 时（生日悖论），撞上的概率已经超过 20% ——
     * 这是个真实存在的概率，不是可以忽略的"万一"。
     * 所以唯一性由 {@link #create} 里的<b>存在性检查</b>最终保证，
     * 随机后缀只负责让重试极少发生。
     *
     * <p>（顺带一个教训：把"概率很小"当成"不会发生"，正是各种偶发 bug 的来源。
     * 概率性手段可以提升性能，但<b>正确性不能建立在概率上</b>。）
     *
     * <p>时间戳保留在前是有用的：{@code ls} 一下就能按时间排序，
     * 不用打开文件看内容。
     */
    static String newSessionId() {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(LocalDateTime.now());
        return stamp + "-" + String.format("%04x", ThreadLocalRandom.current().nextInt(0x10000));
    }

    /** 解析 ISO-8601 时间戳。认不出来返回 null，由调用方决定怎么兜底 */
    static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(iso).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** JSON 字符串转义，够用即可 —— 我们要处理的只有路径里的反斜杠和引号 */
    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String unescape(String s) {
        return s.replace("\\\"", "\"").replace("\\\\", "\\");
    }
}
