package com.clicoding.cli;

import com.clicoding.agent.AgentListener;
import com.clicoding.agent.AgentLoop;
import com.clicoding.agent.AgentResult;
import com.clicoding.agent.CompactResult;
import com.clicoding.agent.ContextCompressor;
import com.clicoding.agent.Conversation;
import com.clicoding.agent.RuleBasedCompressor;
import com.clicoding.agent.ModelLimits;
import com.clicoding.agent.SubAgentProgress;
import com.clicoding.cli.command.CommandRegistry;
import com.clicoding.config.AppConfig;
import com.clicoding.hook.HookContext;
import com.clicoding.hook.HookDecision;
import com.clicoding.hook.HookRunner;
import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.LlmException;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.ToolCall;
import com.clicoding.prompt.SystemPrompt;
import com.clicoding.session.SessionInfo;
import com.clicoding.session.SessionStore;
import com.clicoding.session.Transcript;
import com.clicoding.skill.Skill;
import com.clicoding.tool.DefaultPermissionManager;
import com.clicoding.tool.PermissionPrompter;
import com.clicoding.tool.Tool;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.ToolResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 交互式主循环（REPL：Read-Eval-Print Loop）。
 *
 * <p>这是整个程序的"骨架"：读一行输入 → 处理 → 打印结果 → 再读下一行。
 *
 * <p><b>Day 5 起，这里发生了一次重要的职责转移</b>：
 * 以前 {@link #chat} 自己调用模型、自己处理工具调用；现在它只负责
 * <b>用户交互</b>，真正的 Agent 逻辑全部交给 {@link AgentLoop}。
 *
 * <pre>
 *   Day 4：Repl ──▶ 调用一次模型 ──▶ 如果有工具调用就执行 ──▶ 结束
 *   Day 5：Repl ──▶ AgentLoop ──▶ 循环直到模型给出最终回答
 *                     │
 *                     └── 通过 AgentListener 回调，把过程告诉 Repl
 * </pre>
 *
 * <p>这样分层的价值：Agent 逻辑可以脱离终端单独测试（今天就是这么做的），
 * 将来换成 Web 界面也只需要换掉这一层。
 */
public final class Repl implements AutoCloseable, AgentListener, PermissionPrompter,
        SubAgentProgress {

    /** 仅用于界面展示参数。ObjectMapper 是线程安全的，全局一个就够 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 系统提示词（Day 12 起由 {@code SystemPromptBuilder} 组装）。
     *
     * <p><b>这里曾经是一段硬编码的常量。</b> 从 Day 1 到 Day 11，
     * 它一直在原地长大：Day 4 加了工具规则、Day 5 加了"什么时候该停"、
     * Day 11 加了摘要层。到 Day 12 已经有三类来源不同的内容挤在里面。
     *
     * <p>拆出去之后，{@code Repl} 不再关心"提示词是怎么拼出来的" ——
     * 它只是把它传给 {@code Conversation}。而"哪些内容该分层、
     * 按什么顺序排"这些问题，都归 {@code prompt} 包管。
     *
     * <p>顺带一个实际收益：用户现在可以往 {@code CLAUDE.md} 里写项目规矩，
     * <b>不用改代码</b>。
     */
    private final SystemPrompt systemPrompt;

    private final Terminal terminal;
    private final LineReader lineReader;
    private final Output out;
    private final AppConfig config;
    private final LlmProvider provider;
    private final ToolRegistry tools;

    /** Agent 循环 —— 真正的"智能体"逻辑都在这里面 */
    private final AgentLoop agentLoop;

    /**
     * 权限管理器。
     *
     * <p>Repl 持有它只为了两件事：显示 {@code /permissions} 状态，
     * 以及在 {@link #prompt} 里回答它的询问。
     * <b>决策逻辑在 tool 包里，Repl 只负责"问"和"显示"。</b>
     */
    private final DefaultPermissionManager permissions;

    /**
     * 会话状态。
     *
     * <p>【核心认知】LLM 接口是无状态的，服务端不记得任何东西。
     * 所谓"多轮对话"完全是客户端行为：把历史消息全量重新发一遍。
     * 所以这个对象每轮都会变大，最终会撞上模型的上下文窗口上限 ——
     * 这正是 Day 11 "上下文压缩"要解决的问题。
     */
    /**
     * 会话状态。
     *
     * <p><b>【Day 10】为什么它不再是 final 字段、也不在构造器里创建？</b>
     *
     * <p>因为它和"当前打开的是哪个 transcript 文件"是绑定的 ——
     * 而 {@code /resume} 会在运行中途换文件。换文件就必须换 {@code Conversation}
     * （消息出口指向了新文件），所以它得是可变的。
     *
     * <p>初始值由 {@link #run} 开头的 {@code adoptSession} 负责设置。
     * 在那之前它是 null，而 {@code run} 是唯一的入口 —— 不存在"用到它时还没初始化"的路径。
     */
    private Conversation conversation;

    /** 当前会话的持久化文件；{@code --no-session} 时为 null */
    private Transcript transcript;

    /** 会话存储（目录管理、列表、创建、恢复） */
    private final SessionStore store;

    /**
     * 上下文压缩器（Day 11）。
     *
     * <p>和 {@code AgentLoop} 用的是<b>同一个实例</b> —— 都是 {@code Main} 组装好注入的。
     * 这保证 {@code /compact} 手动压缩和自动压缩的行为完全一致
     * （不会出现"手动用的是模型、自动用的是规则"这种莫名其妙的差异）。
     */
    private final ContextCompressor compressor;

    /**
     * 最近一次列出的会话 —— 供 {@code /resume <序号>} 反查。
     *
     * <p>序号只有相对于"用户刚才看到的那份列表"才有意义，所以必须把它记住。
     * 每次 {@code /sessions} 或 {@code /resume}（不带参数）都会刷新它。
     */
    private List<SessionInfo> listedSessions = List.of();

    /** 写入故障只提示一次，避免每轮都刷同一句话 */
    private boolean faultReported;

    /**
     * 斜杠命令的注册表（Day 14）。
     *
     * <p>由 {@code Main} 在 Repl 创建<b>之前</b>注册好全部命令再传进来 ——
     * 命令对象无状态（{@code execute} 时才拿到 {@code Repl}），
     * 所以注册可以提前发生。"加命令 = Main 里注册一行"，
     * 和加工具、加 hook、加技能完全对称。
     */
    private final CommandRegistry commands;

    /**
     * hook 调度台（Day 14）—— Repl 这边只用到 {@code UserPromptSubmit} 一个事件。
     *
     * <p>工具侧的 {@code Pre/PostToolUse} 挂在 {@code ToolRegistry.execute} 里，
     * 这里挂的是"用户输入能不能进对话"这道关卡。两者共用同一个跑器 ——
     * hook 是全程序的横切机制，不是某个类的私有设施。
     */
    private final HookRunner hookRunner;

    /**
     * 待注入的技能正文（Day 14）—— {@code /skill-name} 触发后暂存于此，
     * 拼进<b>下一条</b>用户消息。
     *
     * <p>为什么是"下一条"而不是立刻发给模型：技能是"给下一个任务的背景"，
     * 用户敲完 {@code /commit-style} 通常紧接着就想说"帮我提交"——
     * 拼进同一条消息只烧一轮调用，还让模型在同一个上下文里看到
     * "指南 + 任务"。单独发一轮的话，技能正文会和任务隔一条历史，
     * 而且用户得为这次"加载"多等一次网络往返。
     *
     * <p>用 List 而不是单个字段：连敲两条技能是合法的（先加载提交规范、
     * 再加载代码风格），两条都该进下一条消息。
     */
    private final List<Skill> pendingSkills = new ArrayList<>();

    /** /exit 要求退出 —— 只立标志，让主循环自然 break（见 ExitCommand 的说明） */
    private boolean exitRequested;
    private java.util.function.Supplier<String> memoryStatus = () -> "未配置";
    public void setMemoryStatus(java.util.function.Supplier<String> status) { this.memoryStatus = status; }

    public Repl(AppConfig config, LlmProvider provider, ToolRegistry tools, AgentLoop agentLoop,
                DefaultPermissionManager permissions, SessionStore store,
                ContextCompressor compressor, SystemPrompt systemPrompt,
                CommandRegistry commands, HookRunner hookRunner) throws IOException {
        this.config = config;
        this.provider = provider;
        this.tools = tools;
        this.agentLoop = agentLoop;
        this.permissions = permissions;
        this.store = store;
        this.compressor = compressor == null ? new RuleBasedCompressor() : compressor;
        this.systemPrompt = systemPrompt;
        this.commands = commands;
        this.hookRunner = hookRunner == null ? HookRunner.NONE : hookRunner;
        // system(true)：连接到真实的系统终端（stdin/stdout），而不是模拟终端。
        // 这样 JLine 才能接管行编辑、读取原始按键。
        this.terminal = TerminalBuilder.builder()
                .system(true)
                .build();
        this.lineReader = LineReaderBuilder.builder()
                .terminal(terminal)
                // 不指定 history 时 JLine 会用内存版 DefaultHistory，
                // 上下方向键就能翻历史。持久化到文件是 Day 10 的事。
                .build();
        // 宽度用方法引用现取：窗口拖着改大小之后，卡片宽度要跟着变
        this.out = new Output(terminal.writer(), detectColorSupport(terminal), terminal::getWidth);
        // 注意：Conversation 不在这里创建 —— 它依赖"当前打开的是哪个会话文件"，
        // 而那件事可能还需要跟用户交互（--resume 不带 id 时要让他挑），
        // 构造阶段拿不到 lineReader。见 run() 开头的 adoptSession
    }

    // ------------------------------------------------------------------
    // 主循环
    // ------------------------------------------------------------------

    public void run() {
        // 【顺序：先打横幅，再开会话，最后播报】
        //
        // 横幅排在最前是因为它不依赖任何会话状态 —— 用户一进来就该知道
        // "我在用什么工具、什么模型、什么权限"。而会话的打开可能要跟他交互
        // （--resume 不带 id 时要列出历史让他挑），那件事发生在打过招呼之后更自然。
        //
        // 会话又必须早于 Conversation：恢复出来的历史要灌进那个对象。
        // 所以顺序是 横幅 → 开会话 → 建 Conversation → 播报。
        out.banner(provider.providerName(), provider.modelName(),
                tools.size(), config.maxRounds(),
                permissions.mode().wireName());

        adoptSession(openSession());
        announceSession();

        while (true) {
            String line;
            try {
                out.inputArea(provider.modelName(), permissions.mode().wireName());
                line = lineReader.readLine(prompt());
            } catch (UserInterruptException e) {
                // Ctrl+C：只放弃当前这行输入，不退出程序（符合 shell 的直觉）
                out.info("已取消当前输入");
                continue;
            } catch (EndOfFileException e) {
                // Ctrl+D：正常退出
                break;
            }

            if (line == null) {
                break;
            }
            String input = line.trim();
            if (input.isEmpty()) {
                continue;
            }

            if (isExitCommand(input)) {
                break;
            }
            if (input.startsWith("/")) {
                handleCommand(input);
                if (exitRequested) {
                    break;
                }
                continue;
            }
            chat(input);

            // 每轮之后检查一次落盘是否出了故障。只提示一次 ——
            // 磁盘满的时候每轮都刷同一句话，会把真正有用的信息淹掉
            reportSessionFault();
        }

        saveSession("exit");
        out.info("再见！");
    }

    // ------------------------------------------------------------------
    // 会话的打开、装载与收尾（Day 10）
    // ------------------------------------------------------------------

    /**
     * 决定本次运行使用哪个 transcript。
     *
     * <p>三种来源，取决于配置：
     * <ol>
     *   <li>{@code --no-session} → 不记录（返回 null）</li>
     *   <li>{@code --resume=<id>} → 恢复指定会话</li>
     *   <li>{@code --resume}（不带 id）→ 列出历史让用户挑</li>
     *   <li>什么都不加 → 开一个新会话</li>
     * </ol>
     *
     * <p><b>任何一种失败都不该让程序起不来。</b>
     * 会话记录是"锦上添花"的功能 —— 目录没权限、磁盘满、旧的会话文件损坏，
     * 这些都不该阻止用户和模型对话。所以整个方法被一个 catch 包住，
     * 失败时降级成"本次不记录"并明确告知，而不是抛出去终止启动。
     * （这与 Day 9 权限系统的失败方向正好相反：那里出错必须【拒绝】，
     * 因为放行意味着执行了危险操作；这里出错可以【降级】，
     * 因为最坏后果只是这次对话没存下来。）
     */
    private Transcript openSession() {
        if (!config.sessionEnabled()) {
            out.sessionDisabled();
            return null;
        }
        if (store == null) {
            // 会话目录建不出来（home 目录不可写、磁盘满……）。
            // Main 已经在启动时解释过原因了，这里不重复刷屏
            return null;
        }
        try {
            if (!config.resumeRequested()) {
                return store.create(config.model());
            }
            String id = config.resumeNeedsPick() ? pickSession() : config.resume();
            if (id == null || id.isBlank()) {
                out.info("未选择历史会话，已开始新对话");
                return store.create(config.model());
            }
            return store.resume(id, config.model());
        } catch (IOException e) {
            out.warn("会话记录不可用：" + e.getMessage());
            out.warn("本次对话不会被保存，但功能完全正常");
            return null;
        }
    }

    /**
     * 让用户从历史会话里挑一个。
     *
     * <p>支持两种输入：<b>序号</b>（{@code 2}）和<b>会话 id 的后几位</b>
     * （{@code a1b2}）。序号最好用，因为 id 长达 19 个字符 ——
     * 那是用来给机器精确指认的，不该要求人打字。
     *
     * @return 选中的会话 id；取消则返回 null
     */
    private String pickSession() throws IOException {
        List<SessionInfo> sessions = resumeCandidates();
        if (sessions.isEmpty()) {
            out.info("没有可恢复的历史会话");
            return null;
        }
        listedSessions = sessions;
        out.sessions(sessions, store.sessionsDir());

        while (true) {
            String line;
            try {
                line = lineReader.readLine(out.resumeChoicePrompt());
            } catch (UserInterruptException | EndOfFileException e) {
                return null;
            }
            if (line == null || line.isBlank()) {
                return null;
            }
            String token = line.trim();

            // 纯数字按序号解释。会话 id 里一定含有 '-'（形如 20260922-143012-a1b2），
            // 所以"纯数字"和"id"这两种输入不会互相混淆 ——
            // 不用靠"反正 id 不会长这样"来碰巧区分，而是靠格式本身就不重叠
            if (token.chars().allMatch(Character::isDigit)) {
                int index = parseIntOrZero(token);
                if (index >= 1 && index <= sessions.size()) {
                    return sessions.get(index - 1).id();
                }
                out.warn("请输入 1 ~ " + sessions.size() + " 之间的序号");
                continue;
            }

            // 不是数字就当作 id（或 id 的后缀）交给存储层去解析。
            // 这里不自己判断它是否存在 —— 那本来就是 store.resume 的职责，
            // 重复一遍只会多一处可能不一致的判断
            for (SessionInfo s : sessions) {
                if (s.id().equals(token) || s.id().endsWith("-" + token)) {
                    return s.id();
                }
            }
            out.warn("找不到会话 \"" + token + "\"，请输入序号或 id 的后几位");
        }
    }

    /**
     * 把某个 transcript 装成"当前会话"。
     *
     * <p>做三件事：换掉 {@code Conversation}（消息出口指向新文件）、
     * 灌入历史、把上一步留下的悬空尾巴接上。
     *
     * @param session 新的会话；为 null 表示本次不记录（--no-session）
     */
    private void adoptSession(Transcript session) {
        out.clearToolHistory();
        this.transcript = session;
        this.faultReported = false;
        this.conversation = new Conversation(
                systemPrompt.text(), ModelLimits.contextWindow(config.model()), session);

        if (session == null) {
            return;
        }
        List<ChatMessage> history = session.entries().stream()
                .map(Transcript.Entry::message)
                .toList();
        if (!history.isEmpty()) {
            conversation.restore(history);
        }
        // 历次压缩的摘要也要带回来 —— 它们是"被压掉那部分"的唯一记录。
        // 不还回去的话，模型会以为对话就是从保留区那里开始的
        conversation.applySummaries(session.summaries());

        // 上一次如果中断在"提问之后"或"工具执行之后"，历史的结尾就是悬空的。
        // 补一句话把它接上 —— 注意这条消息会正常写进新文件（它是本次恢复【新产生】的），
        // 所以内存和磁盘从第一秒起就是一致的
        String note = conversation.danglingTailNote();
        if (note != null) {
            conversation.addAssistant(note);
        }
    }

    /** 横幅之后播报会话状态：恢复了什么、有什么遗留问题 */
    private void announceSession() {
        if (transcript == null) {
            return;
        }
        if (transcript.meta() != null && transcript.meta().resumedFrom() != null) {
            out.sessionResumed(transcript.meta().resumedFrom(),
                    transcript.meta().id(), transcript.messageCount());
        }
        // 上次崩溃、文件被改过、换了模型……这些问题只在这一刻存在于内存里，
        // 不提示就永远消失了
        for (String problem : transcript.problems()) {
            out.warn(problem);
        }
    }

    /** 保存并关闭当前会话 */
    private void saveSession(String reason) {
        if (transcript == null || transcript.isClosed()) {
            return;
        }
        transcript.close(reason);
        out.sessionSaved(transcript.file(), transcript.messageCount());
    }

    /** 落盘故障提示一次就够 */
    private void reportSessionFault() {
        if (transcript != null && transcript.hasFault() && !faultReported) {
            faultReported = true;
            out.warn("会话记录写入失败：" + transcript.fault());
        }
    }

    /**
     * 当前打开的会话文件；{@code --no-session} 时为 null（Day 13）。
     *
     * <p><b>为什么把内部状态暴露出来？</b> 因为子 Agent 的旁路记录要写在
     * "当前会话的旁边"，而"当前是哪个会话"这个事实只有这里知道 ——
     * 它会在 {@code /resume} 时变化，而且初始值要到 {@link #openSession()}
     * 才确定（用户可能要先挑一个会话）。
     *
     * <p>暴露的是一个<b>取值方法</b>而不是字段本身：调用方拿到的永远是
     * "此刻"的答案，不会持有一个过期的引用。{@code SessionSubAgentRecorder}
     * 通过 {@code Supplier} 每次现取，切换会话后自动跟上。
     *
     * <p>返回 null 是<b>正常情况</b>（用户开了 {@code --no-session}），
     * 调用方据此退化成"不记录"即可，不需要把它当异常处理。
     */
    public Transcript currentTranscript() {
        return transcript;
    }

    // ------------------------------------------------------------------
    // 命令对象的现场访问器（Day 14）
    //
    // 命令类分布在 cli.command 包里，它们要碰 Repl 的私有状态只能走这里。
    // 为什么不把字段直接 public？因为这些状态各有各的变与不变：
    // conversation 会在 /resume 时整个换掉、transcript 会关闭、
    // tools/config 则全程不变 —— 暴露取值方法让调用方永远拿到"此刻"的答案，
    // 而不是持有一个 /resume 之后就过期的引用（和 currentTranscript 同一条理由）。
    // ------------------------------------------------------------------

    /** 输出出口 */
    public Output out() {
        return out;
    }

    /** 当前会话状态（{@code /resume} 后是新对象） */
    public Conversation conversation() {
        return conversation;
    }

    public SystemPrompt systemPrompt() {
        return systemPrompt;
    }

    public ContextCompressor compressor() {
        return compressor;
    }

    public ToolRegistry tools() {
        return tools;
    }

    public DefaultPermissionManager permissions() {
        return permissions;
    }

    public AppConfig config() {
        return config;
    }

    public LlmProvider provider() {
        return provider;
    }

    /** 提示符：颜色规则在 {@link Output} 里（NO_COLOR 时不带色码） */
    private String prompt() {
        return out.inputPrompt();
    }

    // ------------------------------------------------------------------
    // 消息处理
    // ------------------------------------------------------------------

    /**
     * 处理一次用户提问 —— 现在是"跑一次 Agent 循环"，而不是"调用一次模型"。
     *
     * <p>失败回滚的逻辑依然保留：如果循环在第一步就抛错（比如网络断了），
     * 刚加入的用户消息必须撤回，否则历史里会留下孤立的 user 消息。
     *
     * <p>但要注意：<b>如果循环已经跑了几轮、工具都执行过了，就不能简单回滚了。</b>
     * 那些工具可能已经产生了真实的副作用（Day 6 之后会写文件、执行命令），
     * 历史必须保留这个事实。
     */
    private void chat(String userInput) {
        runInterruptibly(() -> chatInternal(userInput));
    }

    /** 普通聊天和工作流共享取消边界，取消后恢复终端并清除本次任务的中断标记。 */
    public void runInterruptibly(Runnable action) {
        Thread owner = Thread.currentThread();
        var previous = terminal.handle(org.jline.terminal.Terminal.Signal.INT, signal -> owner.interrupt());
        try { action.run(); }
        finally {
            terminal.handle(org.jline.terminal.Terminal.Signal.INT, previous);
            Thread.interrupted(); // 取消属于当前任务，下一次 REPL 输入需要正常工作。
            out.assistantEnd();
        }
    }

    private void chatInternal(String userInput) {
        // 【UserPromptSubmit hook】在消息入历史之前 ——
        // 拦下的提问不该留下任何痕迹（历史里多一条孤立 user 消息，
        // 会让后续压缩和恢复都看到一个"被删掉答案的提问"）。
        //
        // 注意 hook 看到的是【用户原始输入】，不带技能拼接 ——
        // 用户说了什么是事实，程序往里补了什么是机制，两者不能混
        HookDecision decision = hookRunner.run(HookContext.beforePrompt(userInput));
        if (!decision.allowed()) {
            out.warn("提问被 hook 拦截：" + decision.reason());
            return;
        }
        if (decision.note() != null && !decision.note().isBlank()) {
            out.info("hook：" + decision.note().trim());
        }

        conversation.addUser(composeMessage(userInput));
        long start = System.currentTimeMillis();
        int tokensInBefore = conversation.totalPromptTokens();
        int tokensOutBefore = conversation.totalCompletionTokens();

        AgentResult result;
        try {
            result = agentLoop.run(conversation, this);
        } catch (LlmException e) {
            // 出错时收尾：把已经流式输出的半截内容换行闭合，否则错误信息会接在内容后面
            out.assistantEnd();
            // 只有在这一轮还没执行过任何工具时，回滚才是安全的。
            // 判断依据是历史里最后一条是不是 user —— 如果是，
            // 说明循环连第一次模型调用都没成功
            if (conversation.rollbackLastUser()) {
                out.info("已回滚本轮提问（历史未受影响）");
            } else {
                conversation.addAssistant("[模型请求失败] 已保留此前工具执行结果，本轮任务尚未完成。");
            }
            out.error(e.getMessage());
            if (e.statusCode() == 401) {
                out.info("请检查 API Key 配置，运行 clicoding --help 查看配置方式");
            }
            return;
        }

        long elapsed = System.currentTimeMillis() - start;
        out.usage(
                conversation.totalPromptTokens() - tokensInBefore,
                conversation.totalCompletionTokens() - tokensOutBefore,
                elapsed, conversation);

        // 非正常结束的四种情况，各有各的提示
        switch (result.status()) {
            case EXECUTION_FAILED -> out.warn("执行失败，请检查工具返回和错误说明。");
            case INCOMPLETE -> out.warn("响应不完整，相关工具未执行，可以继续提问。");
            case CANCELLED -> out.info("任务已取消，已保留此前执行结果。");
            case MAX_ROUNDS -> out.warn("本轮达到 " + result.rounds()
                    + " 轮上限而停止。可以继续追问，或把任务拆小一些。");
            case LOOP_DETECTED -> out.warn("检测到重复的工具调用，已停止。"
                    + "试试换个说法描述需求，或检查工具返回的信息是否足够。");
            case CONTEXT_EXHAUSTED -> out.warn("压缩后上下文仍接近上限，已停止。"
                    + "可以 /clear 开始新对话。");
            case COMPLETED -> {
                // 正常完成，无需额外提示
            }
        }

        // 走到这里还吃紧，说明自动压缩没能救回来（比如单条消息本身就超预算）。
        // 这时候推荐 /compact 是没用的 —— 它刚刚才失败过
        if (conversation.isNearLimit()) {
            out.warn(String.format("上下文已用 %.0f%%，自动压缩未能降下来。"
                    + "可以 /clear 开始新对话", conversation.usageRatio() * 100));
        }
    }

    /**
     * 把暂存的技能正文拼进用户消息。
     *
     * <p>拼接格式刻意做成"指南在前、任务在后"，中间用显眼的分隔线断开 ——
     * 模型读到的顺序和用户思考的顺序一致：<b>先知道怎么做，再知道做什么</b>。
     * 分隔线是为了防止技能正文的最后一句话和用户提问黏成一句
     * （两段自然语言直接拼接，模型可能把任务当成指南的一部分）。
     *
     * <p>拼完即清空 —— 技能是"给下一个任务的背景"，只该影响一条消息。
     * 不清的话它会渗进后续每一轮，那时候它就不再是背景而是噪音了。
     */
    private String composeMessage(String userInput) {
        if (pendingSkills.isEmpty()) {
            return userInput;
        }
        StringBuilder sb = new StringBuilder();
        for (Skill skill : pendingSkills) {
            sb.append("【技能指南 · ").append(skill.name()).append("】\n")
                    .append(skill.body())
                    .append("\n————————\n");
        }
        sb.append(userInput);
        pendingSkills.clear();
        return sb.toString();
    }

    /**
     * 暂存一份技能正文，等下一条用户消息一起发出（{@code /skill-name} 的落点）。
     *
     * <p>多次触发会累积 —— 先 {@code /commit-style} 再 {@code /code-style}
     * 是合法的使用方式，两份指南都该进下一条消息。
     */
    public void queueSkill(Skill skill) {
        pendingSkills.add(skill);
        out.success("已加载技能 " + skill.name() + " —— " + skill.description()
                + "（会随你的下一条消息一起发给模型）");
    }

    /** {@code /exit} 的落点：只立标志位，让主循环走完正常收尾路径 */
    public void requestExit() {
        this.exitRequested = true;
    }

    // ------------------------------------------------------------------
    // AgentListener 实现：把 Agent 循环内部的事件转成终端输出
    //
    // 注意这些方法都是"被动回调"——Repl 不去问 AgentLoop 现在到哪一步了，
    // 而是 AgentLoop 主动通知它。这就是观察者模式：被观察者不知道观察者是谁，
    // 只按接口回调。将来加一个"把过程写进日志文件"的监听器，
    // AgentLoop 一行都不用改。
    // ------------------------------------------------------------------

    @Override
    public void onRoundStart(int round, int maxRounds) {
        out.round(round, maxRounds);
        out.assistantStart();
    }

    @Override
    public void onRoundEnd() {
        out.assistantEnd();
    }

    @Override
    public void onTextDelta(String delta) {
        out.assistantChunk(delta);
    }

    @Override
    public void onToolCall(ToolCall call) {
        // 参数解析放在 ToolRegistry 里做，这里只负责展示"原始参数"。
        // 解析失败也不影响我们把它打印出来 —— 反而有助于排查
        out.toolCall(call, previewArguments(call.arguments()));
    }

    @Override
    public void onToolResult(ToolResult result) {
        out.toolResult(result);
    }

    @Override
    public void onWarning(String message) {
        out.warn(message);
    }

    /**
     * 自动压缩发生了（Day 11）。
     *
     * <p>它发生在 {@code AgentLoop} 内部、用户没主动要求的时候 ——
     * <b>越是这样，越要说清楚</b>：用户没有触发它，如果也不告诉他有这回事，
     * 之后模型"记不清前面"的时候他会完全摸不着头脑。
     */
    @Override
    public void onCompact(CompactResult result) {
        out.compact(result);
    }

    // ------------------------------------------------------------------
    // SubAgentProgress 实现
    //
    // 这是 Repl 实现的【第四个】回调接口（前三个：AgentListener、PermissionPrompter、
    // AutoCloseable）。它会一直这样长下去 —— 因为 Repl 扮演的角色就是
    // "把所有核心层的事件翻译成终端输出"，每加一种事件出口，它就会多实现一个接口。
    //
    // **这是分层的正常代价，不是设计缺陷**：换来的是 agent / tool 包
    // 完全不认识终端（它们只认识接口），所以那些包可以脱离终端做单元测试。
    // 如果嫌接口多就把它们合并成一个大接口，反而会让每个实现方
    // 都被迫实现一堆自己用不到的方法。
    // ------------------------------------------------------------------

    /**
     * 子 Agent 的进度（第六轮审查 R6-P3-3）。
     *
     * <p><b>它可能在任意一个子 Agent 的虚拟线程上被调用</b> ——
     * 两个子 Agent 并发时就是两股线程同时进来。
     * 之所以不用在这里加锁，是因为 {@code Output} 的每个输出方法
     * 内部已经同步（见它的 {@code outputLock}）：
     * <b>把互斥放在唯一真正共享的资源上，而不是放在每个调用点上。</b>
     */
    @Override
    public void report(String label, int rounds, int toolCalls, long elapsedMillis) {
        out.subAgentProgress(label, rounds, toolCalls, elapsedMillis);
    }

    // ------------------------------------------------------------------
    // PermissionPrompter 实现
    //
    // 决策逻辑在 DefaultPermissionManager（tool 包），这里只负责"问"。
    // 依赖方向：tool 包定义接口，cli 包实现它 —— 和 AgentListener 是同一个手法，
    // 所以核心逻辑仍然可以脱离终端测试。
    // ------------------------------------------------------------------

    /**
     * 向用户征求执行许可。
     *
     * <p><b>三种回答的设计意图</b>：
     * <ul>
     *   <li>{@code y} —— 最安全，也最啰嗦</li>
     *   <li>{@code a} —— 便利性折中。让用户可以在"看明白这个工具在干什么"之后松手，
     *       同时把风险限制在<b>本次会话内</b>，程序退出即恢复</li>
     *   <li>{@code n} —— 拒绝。拒绝原因会回传给模型，让它换个思路</li>
     * </ul>
     */
    @Override
    public Answer prompt(Tool tool, String actionSummary) {
        out.permissionRequest(tool.name(), actionSummary);

        while (true) {
            String answer;
            try {
                // 【修复 R2-P2-2】提示串里明确写出"回车 = 拒绝"。
                // 原本空回车等于允许，但这个默认值没有写在界面上 ——
                // 在"确认破坏性操作"的场景里，未告知的默认同意是危险的。
                // CLI 惯例是 [y/N]（默认 N），这里跟惯例保持一致。
                //
                // 【R6-P3-2】选项里写"（含子 Agent）"：子 Agent 共享权限管理器，
                // 按下一个 a 会覆盖所有并行子 Agent 的同名工具。问题不在于
                // 授权跨了子 Agent，而在于用户不知道它跨了 —— 修的是"告知"。
                // 文案本身在 Output.permissionChoicePrompt()，这里是唯一调用点。
                answer = lineReader.readLine(out.permissionChoicePrompt());
            } catch (UserInterruptException | EndOfFileException e) {
                // 【安全默认】Ctrl+C / Ctrl+D 一律当作拒绝。
                // 用户中断输入表达的语义是"我现在不想做这个决定"——
                // 那就不该执行。**把中断当成允许是绝对不能犯的错。**
                out.info("已取消（视为拒绝）");
                return Answer.DENY;
            }
            if (answer == null) {
                return Answer.DENY;
            }

            switch (permissionChoice(answer)) {
                case "y", "yes" -> {
                    return Answer.ALLOW_ONCE;
                }
                case "a", "all" -> {
                    // 必须把"授权范围"讲清楚 —— 用户授权的是【一类操作】而不是一次，
                    // 后续同名工具的调用都不会再问，包括危险的。
                    //
                    // 【R6-P3-2】"含子 Agent" 也要说出来：这个授权会一并覆盖
                    // 所有并行子 Agent 的同类调用，而它们此刻可能正在跑
                    out.info("已授权：本次会话内 " + tool.name()
                            + " 的所有调用都不再询问（含子 Agent，程序退出后失效）");
                    return Answer.ALLOW_SESSION;
                }
                case "n", "no", "" -> {
                    // 【修复 R2-P2-2】空回车 = 拒绝。
                    // 误触回车是最容易发生的操作，它的结果必须是"什么都没发生"
                    return Answer.DENY;
                }
                default -> out.warn(
                        "请输入 1/y（这次）/ 2/a（本次会话）/ 3/n（拒绝，回车等同）");
            }
        }
    }

    // ------------------------------------------------------------------
    // 斜杠命令
    // ------------------------------------------------------------------

    /** 编号选项与旧字母快捷键统一，空输入仍由调用方按拒绝处理。 */
    static String permissionChoice(String answer) {
        String value = answer == null ? "" : answer.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (value) {
            case "1" -> "y";
            case "2" -> "a";
            case "3" -> "n";
            default -> value;
        };
    }

    /**
     * 处理斜杠命令 —— Day 14 起只剩一行转发。
     *
     * <p>以前这里是硬编码 switch，加一条命令要改三处（分支、{@code Output.help}、
     * 可能还有新方法），漏一处就"命令默默不存在"。现在命令是对象，
     * 注册表负责查找与分发，帮助文本也从同一个来源生成 ——
     * <b>加命令 = 写一个小类 + Main 里注册一行</b>。
     */
    private void handleCommand(String input) {
        commands.execute(input, this);
    }

    // ------------------------------------------------------------------
    // 会话命令（Day 10）
    // ------------------------------------------------------------------

    /**
     * 列出可恢复的历史会话。
     *
     * <p><b>【已经踩过的坑】当前会话必须从列表里排除。</b>
     *
     * <p>第一版把当前会话也列进去了，而它按时间排序总是排在第一 ——
     * 于是用户点 {@code /sessions}、看到"1)"、输入 {@code /resume 1}，
     * 恢复的其实是自己刚刚所在的这个会话。更糟的是它通常还是空的
     * （刚启动不久），恢复后什么都不显示，用户会以为<b>恢复失败了或者文件读不出来</b>，
     * 而真相是他选中的就是"现在"。
     *
     * <p>根源在于词义：用户点这个命令是要找<b>历史</b>，而"当前"不是历史。
     * 把它混进列表并占据最显眼的位置，是在制造一个必然会踩的坑。
     */
    public void listSessions() {
        try {
            // 记住这份列表 —— /resume <序号> 的序号是相对于它才有意义的
            listedSessions = resumeCandidates();
            out.sessions(listedSessions, store.sessionsDir());
        } catch (IOException e) {
            out.error("无法读取会话列表：" + e.getMessage());
        }
    }

    /**
     * 可以作为恢复目标的会话 —— <b>排除当前会话</b>。
     *
     * <p>理由见 {@link #listSessions}：用户找的是"历史"，"当前"不是历史。
     * 而它按时间排又总在最前，混在列表里就是一个必然会踩的坑。
     */
    private List<SessionInfo> resumeCandidates() throws IOException {
        String currentId = transcript == null ? null : transcript.meta().id();
        return store.list().stream()
                .filter(s -> !s.id().equals(currentId))
                .toList();
    }

    /**
     * {@code /sessions --clean [--yes]} —— 清理历史会话（Day 15）。
     *
     * <p><b>两步式：不带 {@code --yes} 只预览，带了才真删。</b>
     * 不做交互式"确定吗？[y/N]"是因为：命令对象不该去读终端输入
     * （保持无状态、可单测），而一个删除动作值得用户多敲一次显式确认 ——
     * 和权限审批"空回车 = 拒绝"是同一条安全直觉。
     *
     * <p><b>候选就是 {@code /resume} 的候选</b>（{@link #resumeCandidates}，
     * 已排除当前会话）—— 正在写的那个文件绝不能删：它还开着句柄，
     * 删了之后继续写会再创建一个空文件或直接报错，而且用户"退出前的记录"就没了。
     *
     * <p>{@code --no-session} 时同样可以清理：清理的是历史文件，
     * 与本次是否记录无关。
     */
    public void cleanSessions(boolean confirmed) {
        try {
            List<SessionInfo> candidates = resumeCandidates();
            if (candidates.isEmpty()) {
                out.info("没有可清理的历史会话");
                return;
            }
            if (!confirmed) {
                out.sessionCleanup(candidates, totalBytes(candidates), true);
                return;
            }
            long freed = 0;
            for (SessionInfo info : candidates) {
                freed += store.delete(info.id());
            }
            out.sessionCleanup(candidates, freed, false);
        } catch (IOException e) {
            out.error("清理失败：" + e.getMessage());
        }
    }

    private static long totalBytes(List<SessionInfo> sessions) {
        long total = 0;
        for (SessionInfo s : sessions) {
            total += s.sizeBytes();
        }
        return total;
    }

    /**
     * {@code /resume [序号或id]}
     *
     * <p>不带参数列出会话让用户挑；带参数则直接切换。
     */
    public void handleResume(String arg) {
        if (transcript == null) {
            out.warn("会话记录已关闭（--no-session），无法切换会话");
            return;
        }
        if (arg.isBlank()) {
            String id;
            try {
                id = pickSession();
            } catch (IOException e) {
                out.error("无法读取会话列表：" + e.getMessage());
                return;
            }
            if (id != null) {
                switchSession(id);
            }
            return;
        }

        // 纯数字一律按序号解释（会话 id 里含 '-'，两种输入不会混淆）
        if (arg.chars().allMatch(Character::isDigit)) {
            int index = parseIntOrZero(arg);
            if (index < 1 || index > listedSessions.size()) {
                out.warn("序号超出范围。先输入 /sessions 查看列表，再按序号恢复");
                return;
            }
            switchSession(listedSessions.get(index - 1).id());
            return;
        }
        switchSession(arg);
    }

    /**
     * 切换到另一个会话。
     *
     * <p><b>【顺序至关重要】先建好新会话，成功了才关旧的。</b>
     *
     * <p>反过来的话（先关旧的再开新的），一旦恢复失败 —— 文件被删了、
     * 路径算错了、磁盘出问题 —— 用户就会陷入"旧会话已经收尾、新会话没建成"
     * 的境地：手里什么都没了。而现在这个顺序下，恢复失败只是"什么都没发生"，
     * 当前对话分毫未动，用户可以接着聊，也可以再试一次。
     *
     * <p>这是"<b>先准备资源，再销毁旧资源</b>"的通用模式，
     * 和 Day 6 文件工具的原子写（先写临时文件再改名）是同一个道理：
     * <b>把不可逆的那一步放到最后。</b>
     */
    private void switchSession(String id) {
        // 目标是当前会话时直接返回。用户仍然可能通过 --resume=<id> 或手打 id
        // 走到这里，而"恢复到自己"不只是无意义 —— 它还会先读一遍自己那个
        // 还没写 end 记录的文件，于是报出一句莫名其妙的"上一次没有正常结束"
        if (transcript != null && id.equals(transcript.meta().id())) {
            out.info("已经在这个会话里了（" + id + "）");
            return;
        }

        Transcript next;
        try {
            next = store.resume(id, config.model());
        } catch (IOException e) {
            out.error("恢复失败：" + e.getMessage());
            return;
        }
        // 旧会话正常收尾（写 end 记录），然后才正式切过去
        saveSession("switched");
        adoptSession(next);
        announceSession();
    }

    public void printConfig() {
        out.blank();
        out.info("配置文件   " + com.clicoding.config.ConfigLoader.configFilePath());
        out.info("会话记录   " + (transcript == null
                ? "已关闭"
                : transcript.file().toString()));
        out.info("provider  " + provider.providerName());
        out.info("baseUrl   " + config.baseUrl());
        out.info("model     " + config.model());
        out.info("apiKey    " + config.maskedApiKey());
        out.info("maxTokens " + config.maxTokens());
        out.info("temperature " + config.temperature());
        out.info("stream    " + config.stream());
        out.info("最大轮数   " + config.maxRounds());
        out.info("规划轮数   " + config.planMaxRounds() + "（含最后一轮总结）");
        out.info("子任务轮数 " + config.subAgentMaxRounds());
        out.info("长时记忆   " + memoryStatus.get());
        out.info("上下文窗口 " + ModelLimits.format(conversation.contextWindow()));
        out.info("历史消息数 " + conversation.messageCount());
        out.blank();
    }

    /**
     * 不带斜杠的 {@code exit} / {@code quit} 也算退出。
     *
     * <p>这是 shell 肌肉记忆，认了它能少一次"未知输入"的困惑。
     * 但它<b>不进命令注册表</b> —— 命名空间里只有 {@code /exit}，
     * 否则 /help 里会出现一条"和 /exit 一模一样"的命令。
     *
     * <p>{@code /exit} 本身走 {@link com.clicoding.cli.command.ExitCommand}
     * （立标志位），这里只兜住不带斜杠的形态。
     */
    private static boolean isExitCommand(String input) {
        return switch (input.toLowerCase()) {
            case "exit", "quit" -> true;
            default -> false;
        };
    }

    // ------------------------------------------------------------------

    /**
     * 把参数的 JSON 字符串解析成 Map，仅用于界面展示。
     *
     * <p>解析失败时退化成"整串展示"而不是报错 ——
     * 这是展示路径，不该因为展示不出来就打断主流程（<b>展示失败不等于任务失败</b>）。
     */
    private static Map<String, Object> previewArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(arguments, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return Map.of("(原始参数)", arguments);
        }
    }

    /**
     * 检测终端是否支持颜色。
     *
     * <p>遵循 NO_COLOR 约定（https://no-color.org）：只要该环境变量存在，
     * 不论值是什么都应禁用颜色。这是 CLI 工具的通用礼仪 ——
     * 用户把输出重定向到文件时可不想看到一堆乱码转义符。
     */
    private static boolean detectColorSupport(Terminal terminal) {
        if (System.getenv("NO_COLOR") != null) {
            return false;
        }
        if ("dumb".equals(terminal.getType())) {
            return false;
        }
        return !"dumb".equals(System.getenv("TERM"));
    }

    /** 数字解析的兜底：认不出来返回 0（调用方用范围校验挡住它） */
    private static int parseIntOrZero(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public void close() throws IOException {
        // 兜底收尾：如果 run() 是异常退出的，正常路径那句 saveSession 就不会执行，
        // 会话文件会缺一条 end 记录（下次恢复时被当成"崩溃"）。
        // Transcript.close 是幂等的，正常路径已经关过就不会重复写。
        if (transcript != null) {
            transcript.close("closed");
        }
        // 必须关闭终端，否则终端会停留在 raw 模式，用户的 shell 会失灵
        terminal.close();
    }
}
