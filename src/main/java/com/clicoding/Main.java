package com.clicoding;

import com.clicoding.agent.AgentLoop;
import com.clicoding.agent.AgentSubAgentRunner;
import com.clicoding.agent.ContextCompressor;
import com.clicoding.agent.LlmCompressor;
import com.clicoding.agent.ModelLimits;
import com.clicoding.agent.RuleBasedCompressor;
import com.clicoding.agent.SubAgentRecorder;
import com.clicoding.cli.Repl;
import com.clicoding.cli.command.ClearCommand;
import com.clicoding.cli.command.CommandRegistry;
import com.clicoding.cli.command.CompactCommand;
import com.clicoding.cli.command.ConfigCommand;
import com.clicoding.cli.command.ContextCommand;
import com.clicoding.cli.command.ExitCommand;
import com.clicoding.cli.command.HelpCommand;
import com.clicoding.cli.command.PermissionsCommand;
import com.clicoding.cli.command.ResumeCommand;
import com.clicoding.cli.command.SessionsCommand;
import com.clicoding.cli.command.SkillCommand;
import com.clicoding.cli.command.SkillsCommand;
import com.clicoding.cli.command.ToolsCommand;
import com.clicoding.config.AppConfig;
import com.clicoding.config.ConfigLoader;
import com.clicoding.config.LaunchOptions;
import com.clicoding.hook.HookLoader;
import com.clicoding.hook.HookRunner;
import com.clicoding.llm.LlmProvider;
import com.clicoding.llm.openai.OpenAiCompatibleProvider;
import com.clicoding.os.CommandExecutor;
import com.clicoding.os.DockerSandbox;
import com.clicoding.os.RecoverableCommands;
import com.clicoding.prompt.ProjectInstructions;
import com.clicoding.prompt.SystemPrompt;
import com.clicoding.prompt.SystemPromptBuilder;
import com.clicoding.session.SessionStore;
import com.clicoding.session.SessionSubAgentRecorder;
import com.clicoding.skill.Skill;
import com.clicoding.skill.SkillStore;
import com.clicoding.tool.DefaultPermissionManager;
import com.clicoding.tool.PermissionMode;
import com.clicoding.tool.ToolRegistry;
import com.clicoding.tool.Workspace;
import com.clicoding.tool.impl.BashTool;
import com.clicoding.tool.impl.EditFileTool;
import com.clicoding.tool.impl.GlobTool;
import com.clicoding.tool.impl.GrepTool;
import com.clicoding.tool.impl.ListDirTool;
import com.clicoding.tool.impl.MoveFileTool;
import com.clicoding.tool.impl.ReadFileTool;
import com.clicoding.tool.impl.SkillTool;
import com.clicoding.tool.impl.TaskTool;
import com.clicoding.tool.impl.WriteFileTool;

import java.io.IOException;
import java.util.Arrays;

/**
 * 程序入口。
 *
 * <p>职责被刻意压到最薄：<b>解析配置 → 组装依赖 → 启动 REPL</b>。
 * 这里不含任何业务逻辑，好处是：
 * <ul>
 *   <li>依赖关系一眼看全（谁依赖谁，在 main 里集中体现）</li>
 *   <li>将来换成 Web 接口或 GUI，只需换掉 Repl 这一层，其余不动</li>
 * </ul>
 * 这种"在入口处组装、把依赖注入下去"的做法，就是<b>控制反转（IoC）</b>的手工版。
 * Spring 只是把这套动作自动化了，原理完全一样 —— 这也是面试常问的点。
 */
public final class Main {

    public static void main(String[] args) {
        if (args.length > 0 && "workflow-eval".equals(args[0])) {
            System.exit(com.clicoding.eval.WorkflowEvalCli.run(Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        if (args.length > 0 && "mcp-demo-server".equals(args[0])) {
            com.clicoding.mcp.DemoMcpServer.run();
            return;
        }
        if (args.length > 0 && "eval".equals(args[0])) {
            System.exit(com.clicoding.eval.EvalCli.run(Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        if (hasFlag(args, "--help", "-h")) {
            printUsage();
            return;
        }
        if (hasFlag(args, "--version", "-v")) {
            System.out.println("clicoding 0.1.0");
            return;
        }

        AppConfig config = ConfigLoader.load(args);
        LaunchOptions launch = new LaunchOptions(args);
        CommandExecutor shellCommands;
        try {
            shellCommands = switch (launch.get("sandbox", "docker")) {
                case "docker" -> new DockerSandbox(launch.get("sandbox-image", DockerSandbox.DEFAULT_IMAGE));
                case "host" -> CommandExecutor.HOST;
                default -> throw new IllegalArgumentException("--sandbox 只接受 docker 或 host");
            };
        } catch (IllegalArgumentException e) {
            System.err.println("[错误] " + e.getMessage());
            System.exit(1);
            return;
        }

        // 【配置校验放在最早期】拼错的安全配置不该等到别的地方才被发现，
        // 更不该因为后面某个检查先失败就永远看不到
        //
        // 【修复 R2-P1-2】配置写错时必须警告，不能静默降级。
        // 用户想写 read-only 却拼成 readonly!，落到 ASK 之后他会以为自己已被保护 ——
        // 而实际 Agent 开始弹确认，手快的回车就直接执行了写操作。
        // 【安全配置上的静默降级不该存在。】
        if (!PermissionMode.isKnown(config.permission())) {
            System.err.println("[警告] 未识别的权限模式 \"" + config.permission()
                    + "\"，已按 " + PermissionMode.ASK.wireName() + " 处理。"
                    + "可选值：" + PermissionMode.knownValues());
        }

        // 【修复 R3-P3-3】这两个参数放在一起是自相矛盾的：
        //   --no-session  表示"不碰任何会话记录"
        //   --resume      表示"读一个会话记录"
        // 现在的行为是前者优先、resume 被丢弃 —— 这个取舍是对的
        // （不读写是最安全的一侧），但【不该静默】：
        // 用户以为自己恢复了历史，实际看到的是一个全新对话，
        // 而且完全没有提示 —— 他会先去怀疑"是不是文件坏了"。
        //
        // 顺带一提，这个检查要和上面那个权限警告一样放在最早期：
        // 启动参数的问题必须在"开始干活之前"说，而不是等到用户困惑了再解释。
        if (!config.sessionEnabled() && config.resumeRequested()) {
            System.err.println("[提示] 已忽略 --resume：--no-session 表示本次不读写任何会话记录");
        }

        Workspace workspace = Workspace.currentDirectory();
        if (shellCommands instanceof DockerSandbox docker) {
            try {
                var recoverable = new RecoverableCommands(workspace.root(),
                        RecoverableCommands.defaultStore(workspace.root()), docker);
                recoverable.recover();
                if (launch.get("rollback") != null) {
                    recoverable.rollback(launch.get("rollback"));
                    System.out.println("[恢复] 文件已回滚到快照 " + launch.get("rollback"));
                    return;
                }
                shellCommands = recoverable;
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                System.err.println("[错误] 安全恢复未完成，启动已停止：" + e.getMessage());
                System.exit(1);
                return;
            }
        } else if (launch.get("rollback") != null) {
            System.err.println("[错误] 文件快照回滚需要 --sandbox=docker");
            return;
        }

        // API Key 是唯一无法给默认值的配置，缺失时给出明确的引导而不是抛异常堆栈
        if (!config.hasApiKey()) {
            printMissingApiKey();
            System.exit(1);
        }

        // 工具在这里显式注册。加新工具只需要加一行 ——
        // Agent 循环和 REPL 都不需要任何改动
        //
        // 所有文件工具共享同一个 Workspace，保证它们对"同一个路径字符串指向哪里"
        // 有完全一致的理解。否则会出现"read 读的是 A，edit 改的是 B"这种问题
        System.err.println("[提示] 命令执行环境：" + shellCommands.environment());

        // 权限系统。它挂在 ToolRegistry 上，而不是界面上 ——
        // 因为 ToolRegistry.execute() 是所有工具执行的必经之路，
        // 挂在这里就没有任何调用方能绕过（子 Agent、批处理、测试都绕不过）
        PermissionMode permissionMode = PermissionMode.fromString(config.permission());
        // 注入 workspace：权限判断需要"路径"这个维度 ——
        // 否则只读工具能零审批读取工作目录外的任意文件
        DefaultPermissionManager permissions =
                new DefaultPermissionManager(permissionMode, workspace);

        // 【Day 14】hook —— 两层来源（用户级 + 项目级）都加载，按序执行。
        // 装载问题（坏文件、坏条目）只警告并跳过：hooks.json 是附加能力，
        // 一条写坏不该让整个程序起不来 —— 但必须【说出来】，
        // 否则"我写了 hook 怎么没生效"会成为一桩悬案
        HookLoader.Loaded hooks = HookLoader.loadTrusted(workspace.root(),
                launch.get("trust-project-hooks"), launch.enabled("no-hooks"));
        for (String problem : hooks.problems()) {
            System.err.println("[警告] hooks.json：" + problem);
        }
        HookRunner hookRunner = new HookRunner(hooks.hooks());
        if (!hooks.hooks().isEmpty()) {
            System.err.println("[提示] 已加载 " + hooks.hooks().size() + " 个 hook（/config 可查来源文件）");
        }

        ToolRegistry tools = new ToolRegistry(permissions, hookRunner);
        // 读
        tools.register(new ReadFileTool(workspace));
        tools.register(new ListDirTool(workspace));
        // 搜
        tools.register(new GlobTool(workspace));
        tools.register(new GrepTool(workspace));
        // 写
        tools.register(new WriteFileTool(workspace));
        tools.register(new EditFileTool(workspace));
        tools.register(new MoveFileTool(workspace));
        // 执行
        tools.register(new BashTool(workspace, shellCommands));
        tools.register(new com.clicoding.tool.impl.ArtifactTool(false));
        tools.register(new com.clicoding.tool.impl.ArtifactTool(true));
        com.clicoding.mcp.McpManager mcp = new com.clicoding.mcp.McpManager();
        if (launch.get("mcp-config") != null) {
            try {
                mcp.connect(java.nio.file.Path.of(launch.get("mcp-config")), workspace.root(), permissionMode);
                for (var tool : mcp.tools()) tools.register(tool);
                for (String problem : mcp.problems()) System.err.println("[警告] MCP " + problem);
                System.err.println("[提示] MCP 已接入 " + mcp.tools().size() + " 个工具");
            } catch (IOException e) { mcp.close(); System.err.println("[警告] MCP 未启用：" + e.getMessage()); }
        }

        // 会话存储（Day 10）。目录按工作目录隔离 —— 一份历史里的
        // "改一下 Main.java" 只有相对于当时的项目根才有意义，
        // 所以 --resume 只该列出当前项目的会话。
        //
        // 建不出来（home 不可写、磁盘满）就降级成"不记录"，而不是拒绝启动：
        // 会话记录是锦上添花，不该变成能不能用的门槛
        SessionStore store = null;
        if (config.sessionEnabled()) {
            try {
                store = SessionStore.forWorkspace(workspace.root());
            } catch (IOException e) {
                System.err.println("[警告] 无法创建会话目录：" + e.getMessage());
                System.err.println("       本次对话不会被保存（等同于 --no-session）");
            }
        }

        com.clicoding.memory.MemoryService memory;
        if (launch.enabled("no-memory")) memory = com.clicoding.memory.MemoryService.disabled("--no-memory");
        else if (store == null) memory = com.clicoding.memory.MemoryService.disabled("会话持久化已关闭或不可用");
        else {
            try {
                memory = new com.clicoding.memory.MemoryService(new com.clicoding.memory.MemoryStore(
                        store.projectDir().resolve("memory"), workspace.root()),
                        Math.min(4000, ModelLimits.contextWindow(config.model()) / 8));
            } catch (IOException e) {
                System.err.println("[警告] 长时记忆未启用：" + e.getMessage());
                memory = com.clicoding.memory.MemoryService.disabled("记忆目录不可用");
            }
        }
        if (memory.enabled()) {
            tools.register(new com.clicoding.tool.impl.MemoryReadTool(memory));
            tools.register(new com.clicoding.tool.impl.MemoryWriteTool(memory));
        }

        com.clicoding.trace.TraceLog trace = new com.clicoding.trace.TraceLog();
        if (store != null && !launch.enabled("no-trace")) {
            try {
                java.nio.file.Path traceFile = store.projectDir().resolve("traces")
                        .resolve(java.util.UUID.randomUUID() + ".jsonl");
                trace = new com.clicoding.trace.TraceLog(traceFile);
                System.err.println("[提示] 运行追踪：" + traceFile);
            } catch (IOException e) { System.err.println("[警告] 追踪不能落盘，改为有界内存记录：" + e.getMessage()); }
        }
        LlmProvider provider = new com.clicoding.trace.TracingProvider(new OpenAiCompatibleProvider(config));
        com.clicoding.artifact.ArtifactStore artifacts;
        try { artifacts = new com.clicoding.artifact.ArtifactStore(store == null ? null : store.projectDir().resolve("artifacts")); }
        catch (IOException e) {
            System.err.println("[警告] 历史输出不能落盘，改为有界内存存储：" + e.getMessage());
            try { artifacts = new com.clicoding.artifact.ArtifactStore(null); }
            catch (IOException impossible) { throw new IllegalStateException(impossible); }
        }

        // 上下文压缩器（Day 11）
        //
        // 默认用模型生成摘要：压缩之后能不能接着干活，很大程度上取决于
        // 摘要写得好不好 —— 规则摘要给出的流水账，模型读完可能仍然不知道
        // "接下来该做什么"，于是用户还得把需求重讲一遍，压缩就白做了。
        //
        // 想省钱或离线用 --compact=rule 切到规则摘要（零 API 成本）。
        // 非法值不静默降级 —— 和上面权限模式那条同一个理由：
        // 【安全/成本相关的配置写错了，必须让人看见。】
        if (!"llm".equalsIgnoreCase(config.compaction())
                && !"rule".equalsIgnoreCase(config.compaction())) {
            System.err.println("[警告] 未识别的压缩方式 \"" + config.compaction()
                    + "\"，已按 llm 处理。可选值：llm / rule");
        }
        // 把窗口大小传给压缩器 —— 它要用它推导"摘要请求最多能带多少内容"。
        // 不传的话只能用一个默认窗口，而那会在小窗口模型上算出过大的 digest，
        // 每次都先白付一次注定失败的请求
        ContextCompressor compressor = config.usesLlmCompaction()
                ? new LlmCompressor(provider, ModelLimits.contextWindow(config.model()))
                : new RuleBasedCompressor();

        // 子 Agent（Day 13）
        //
        // 装配顺序在这里是被依赖关系推着走的，值得看一眼：
        //   记录器 需要 store（要知道会话文件在哪）
        //   runner 需要 记录器 + 权限管理器 + 压缩器
        //   task   需要 runner + 工具清单
        // 而"工具清单"要等它自己注册进去之后才完整 —— 所以最后一行是晚绑定。
        //
        // --no-session 时不给记录器：子 Agent 照跑，只是过程不落盘。
        // 这不是"功能缺失"，而是那个开关本来的语义（本次对话不写磁盘）
        SessionSubAgentRecorder recorder = (store == null)
                ? null
                : new SessionSubAgentRecorder(store, config.model());

        AgentSubAgentRunner subAgentRunner = new AgentSubAgentRunner(
                provider, permissions, compressor, workspace.root(),
                ModelLimits.contextWindow(config.model()),
                recorder == null ? SubAgentRecorder.NONE : recorder,
                hookRunner);
        subAgentRunner.setReferenceSource(memory::contextFor);

        TaskTool taskTool = new TaskTool(subAgentRunner, config.subAgentMaxRounds());
        tools.register(taskTool);
        // 【必须放在注册之后】它要挑出"除自己以外的工具"给子 Agent，
        // 而在这行之前，工具表里还没有它自己，挑出来的子集是错的
        taskTool.setToolSource(tools::all);

        // 【Day 14】技能 —— 两层目录扫描（同名时项目级覆盖用户级）。
        // 和 hooks.json 一样：坏文件只跳过并警告，不阻止启动
        SkillStore skills = SkillStore.scan(workspace.root());
        for (String problem : skills.problems()) {
            System.err.println("[警告] skills：" + problem);
        }
        // skill 工具让【模型】也能按需加载技能 —— 和 /skill-name 的人触发互补
        tools.register(new SkillTool(skills));

        AgentLoop agentLoop = new AgentLoop(provider, tools, config.stream(),
                config.maxRounds(), compressor, memory::contextFor);

        // 【Day 14】斜杠命令 —— 全部在这里注册，Repl 的主循环只负责转发。
        // 加命令 = 加一行（对称 Day 4 的"加工具 = 加一行"）
        CommandRegistry commands = new CommandRegistry();
        // /help 要遍历注册表自己，所以先建空注册表、再把 HelpCommand 装进去 ——
        // 不是循环依赖：命令对象持有注册表引用，注册表不持有命令的任何东西
        commands.register(new HelpCommand(commands));
        commands.register(new ClearCommand());
        commands.register(new ContextCommand());
        commands.register(new CompactCommand());
        commands.register(new SessionsCommand());
        commands.register(new ResumeCommand());
        commands.register(new ToolsCommand());
        commands.register(new com.clicoding.cli.command.TraceCommand());
        commands.register(new com.clicoding.cli.command.DetailsCommand());
        commands.register(new PermissionsCommand());
        commands.register(new ConfigCommand());
        commands.register(new ExitCommand());
        commands.register(new SkillsCommand(skills));
        commands.register(new com.clicoding.cli.command.MemoryCommand(memory));

        // 系统提示词（Day 12）：分层组装 + 加载项目指令
        //
        // 加载失败不该阻止启动 —— CLAUDE.md 是"锦上添花"，
        // 没它程序照样能跑，只是模型不知道这个项目的特殊规矩。
        // （ProjectInstructions.load 内部已经把读取失败降级成跳过）
        ProjectInstructions.Result instructions = ProjectInstructions.load(workspace.root());
        SystemPrompt systemPrompt =
                SystemPromptBuilder.build(workspace.root(), tools.all(), instructions);

        com.clicoding.workflow.WorkflowStore workflows = new com.clicoding.workflow.WorkflowStore(
                store == null ? null : store.projectDir().resolve("workflows"), workspace);
        com.clicoding.workflow.PlanGenerator planner = new com.clicoding.workflow.PlanGenerator(
                provider, workspace, ModelLimits.contextWindow(config.model()), config.planMaxRounds(),
                memory::contextFor, shellCommands);
        com.clicoding.workflow.WorkflowEngine workflowEngine = new com.clicoding.workflow.WorkflowEngine(workflows,
                new com.clicoding.workflow.MixedStepExecutor(workspace, tools,
                    new com.clicoding.workflow.AgentStepExecutor(provider, tools, config.stream(),
                        ModelLimits.contextWindow(config.model()), compressor, config.maxRounds(), skills::resolveBodies, memory::contextFor),
                    shellCommands),
                new com.clicoding.workflow.WorkflowVerifier(workspace, permissions, hookRunner, shellCommands), hookRunner);
        com.clicoding.workflow.WorkflowService workflowService = new com.clicoding.workflow.WorkflowService(
                workspace, workflows, planner, workflowEngine);
        for (String command : java.util.List.of("/plan", "/execute", "/workflow"))
            commands.register(new com.clicoding.cli.command.WorkflowCommand(command, workflowService));
        // 内置命令先占位；用户已有同名技能时保留 skill 工具入口，不能让新增命令阻止启动。
        for (Skill skill : skills.all()) {
            if (commands.find(skill.commandName()).isPresent()) {
                System.err.println("[警告] 技能命令与内置命令重名，已跳过 " + skill.commandName()
                        + "；仍可通过 skill 工具加载（" + skill.source() + "）");
            } else commands.register(new SkillCommand(skill));
        }

        // try-with-resources：无论正常退出还是异常，都会按声明顺序的逆序关闭资源。
        // 这里 Repl 先关（恢复终端模式），再关 Provider（释放连接池）—— 顺序很重要，
        // 必须在终端恢复之后才能安全地打印收尾信息。
        com.clicoding.trace.TraceLog activeTrace = trace;
        com.clicoding.artifact.ArtifactStore activeArtifacts = artifacts;
        com.clicoding.session.SessionLineage lineage = new com.clicoding.session.SessionLineage(store);
        try (mcp;
             activeTrace;
             var traceBinding = com.clicoding.trace.Trace.bind(activeTrace);
             var artifactBinding = com.clicoding.artifact.Artifacts.bind(activeArtifacts);
             provider;
             Repl repl = new Repl(config, provider, tools, agentLoop, permissions, store,
                     compressor, systemPrompt, commands, hookRunner)) {

            // 【晚绑定】打破 Repl ↔ ToolRegistry 的循环依赖：
            //   Repl 需要 tools（显示 /tools）
            //   tools 需要权限管理器
            //   权限管理器需要 Repl 提供交互式询问
            // 三者首尾相接，所以把这一步放到最后做。
            //
            // 忘记这一行会怎样？权限系统会拒绝所有写操作 ——
            // 因为 DefaultPermissionManager 在"没有询问器"时的失败方向是【拒绝】。
            // 可选的依赖只有在"缺失时行为安全"的前提下才可以接受
            permissions.setPrompter(repl);
            memory.sessionSource(() -> repl.currentTranscript() == null ? "memory" : repl.currentTranscript().meta().id());
            memory.noticeListener(repl.out()::info);
            var activeMemory = memory;
            repl.setMemoryStatus(() -> activeMemory.enabled() ? "已启用 · 项目级持久化" : "已关闭 · " + activeMemory.disabledReason());
            activeArtifacts.sessionSource(() -> repl.currentTranscript() == null ? "memory" : repl.currentTranscript().meta().id());
            activeArtifacts.readableSessions(() -> lineage.ancestors(repl.currentTranscript()));

            // 【晚绑定之二】子 Agent 的记录要写在"当前会话"旁边，
            // 而"当前是哪个会话"要到 Repl 打开它之后才知道
            // （用户可能还要先挑一个 --resume 目标）。
            // 传方法引用而不是当时取到的那个 Transcript ——
            // /resume 换会话之后，后续的子 Agent 记录会自动跟着换到新会话旁边
            if (recorder != null) {
                recorder.attach(repl::currentTranscript);
            }

            // 【晚绑定之三】子 Agent 的进度要显示在终端上，而终端在 Repl 手里。
            // Repl 本身就是 SubAgentProgress 的实现 —— 它扮演的角色就是
            // "把所有核心层的事件翻译成终端输出"（今天这是它实现的第四个回调接口）
            subAgentRunner.setProgress(repl);

            repl.run();
            if (activeTrace.fault() != null) System.err.println("[警告] 部分运行追踪未保存：" + activeTrace.fault());
        } catch (IOException e) {
            System.err.println("终端初始化失败：" + e.getMessage());
            System.err.println("提示：请在真实终端中运行，而不是重定向输入输出。");
            System.exit(1);
        }
    }

    private static boolean hasFlag(String[] args, String... flags) {
        return Arrays.stream(args).anyMatch(a -> Arrays.asList(flags).contains(a));
    }

    private static void printUsage() {
        System.out.println("""
                CliCoding —— 一个用 Java 从零实现的 CLI Coding Agent

                用法:
                  clicoding [选项]
                  clicoding eval --suite=evals/smoke.json [--live] [--repeats=3]

                选项:
                  --api-key=KEY      API 密钥（优先级最高）
                  --base-url=URL     接口地址，默认 %s
                  --model=NAME       模型名，默认 %s
                  --max-tokens=N     单次回复最大 token 数，默认 4096
                  --max-rounds=N     普通任务及工作流每次步骤尝试的轮数上限，默认 30（1~200）
                  --plan-max-rounds=N  规划调查轮数上限，默认 20（2~200，含最后一轮总结）
                  --sub-agent-max-rounds=N  子 Agent 轮数上限，默认 20（1~200）
                  --temperature=T    采样温度 0~2，默认 0
                  --stream=BOOL      是否流式输出，默认 true
                  --no-stream        关闭流式输出（等价于 --stream=false）
                  --permission=MODE  权限模式，默认 ask。可选值：
                                       ask       只读放行，写操作逐次确认（默认）
                                       auto      全部放行（危险，仅用于可信环境）
                                       read-only 只允许只读操作，写/执行一律拒绝
                  --compact=MODE     上下文压缩方式，默认 llm。可选值：
                                       llm   用模型生成摘要（质量高，会产生一次额外调用）
                                       rule  用固定规则生成摘要（零成本，内容偏流水账）
                                     上下文接近窗口上限时自动触发，也可用 /compact 手动压
                  --resume[=ID]      恢复历史会话。省略 ID 时列出本项目的历史让你挑
                  --no-hooks         禁用用户与项目 Hook
                  --sandbox=MODE     命令执行环境，默认 docker。host 显式使用宿主机 Shell
                  --sandbox-image=IMAGE  Docker 沙箱使用的本地 Linux 镜像，默认 eclipse-temurin:21-jdk
                  --rollback=ID      回滚已提交命令快照后退出（检查后续编辑冲突）
                  --no-trace         不保存运行追踪（--no-session 时也不保存）
                  --no-memory        禁用跨对话项目记忆的读写和自动检索
                  --mcp-config=PATH  显式启动配置中的本地 MCP Server（stdio / 2025-06-18）
                  --trust-project-hooks=HASH  审阅后按提示指纹批准项目 Hook（仅本次启动）
                  --no-session       本次对话不写入磁盘（默认会记录，可随时恢复）
                  -h, --help         显示本帮助
                  -v, --version      显示版本

                配置优先级（后者覆盖前者）:
                  内置默认值 < 配置文件 < 环境变量 < 命令行参数

                配置文件位置:
                  %s
                  内容示例:
                   {
                     "apiKey": "sk-xxxxxxxx",
                     "baseUrl": "https://api.deepseek.com/v1",
                     "model": "deepseek-chat"
                   }

                环境变量:
                  CLICODING_API_KEY / CLICODING_BASE_URL / CLICODING_MODEL
                  CLICODING_MAX_TOKENS / CLICODING_TEMPERATURE / CLICODING_STREAM
                  CLICODING_MAX_ROUNDS / CLICODING_PLAN_MAX_ROUNDS
                  CLICODING_SUB_AGENT_MAX_ROUNDS
                  CLICODING_PERMISSION / CLICODING_SESSION
                  （也兼容 OPENAI_API_KEY / OPENAI_BASE_URL / OPENAI_MODEL）

                会话记录:
                  位置  %s
                  按项目分目录，每个会话一个 .jsonl 文件（纯文本，可直接查看）。
                  程序内可用 /sessions 列出、/resume 恢复、
                  /sessions --clean 清理（--clean --yes 确认删除）。
                  注意：目录默认只增不减 —— 每次恢复都会复制一份完整历史
                  （这样每个文件都是自包含的）。不需要的历史用 --clean 清掉，
                  或直接删文件：程序不依赖任何一份特定的历史。

                安全建议:
                  不要把 API Key 写进配置文件后提交到 Git。
                  优先使用环境变量，或确保配置文件在 .gitignore 中。
                  注意：会话记录会保存你的提问和模型的回答（以及工具读到的内容），
                  默认开启。处理敏感项目时可用 --no-session 关闭。
                """.formatted(
                AppConfig.DEFAULT_BASE_URL,
                AppConfig.DEFAULT_MODEL,
                ConfigLoader.configFilePath(),
                SessionStore.defaultProjectsRoot()));
    }

    private static void printMissingApiKey() {
        System.err.println("""
                ✗ 未找到 API Key，无法启动。

                请任选一种方式配置：

                  1) 环境变量（推荐）
                     export CLICODING_API_KEY=sk-xxxxxxxx

                  2) 配置文件
                     %s
                     内容: {"apiKey": "sk-xxxxxxxx"}

                  3) 命令行参数
                     clicoding --api-key=sk-xxxxxxxx

                运行 clicoding --help 查看完整用法。
                """.formatted(ConfigLoader.configFilePath()));
    }

    private Main() {
    }
}
