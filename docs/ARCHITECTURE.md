# CliCoding 架构与运行流程

文件恢复由 os 层的 `RecoverableCommands` 包装 Docker 执行器，Main 将同一个包装器注入 Shell、工作流步骤和验收命令。每次命令在独立工作区副本中运行，成功后以内容摘要和权限核验基线，再把差异逐文件原子应用。PREPARING、RUNNING、APPLYING、COMMITTED、ROLLING_BACK 等状态通过强制落盘与原子替换保存。启动先持有项目文件锁，再清理精确挂载原工作区或其快照的沙箱容器，随后恢复中断事务。手动回滚与恢复都会检查冲突，避免覆盖后续编辑。容量与支持范围见 README 的命令沙箱说明。

Docker 命令沙箱由 Main 组装，把同一个 `CommandExecutor` 注入 BashTool、MixedStepExecutor 和 WorkflowVerifier。ToolRegistry 完成 Hook 和权限裁决后才进入执行后端。三个入口共用限时进程与输出处理，Docker 后端额外管理容器创建、启动和清理。容器禁网，只绑定工作区，阶段之间通过工作区文件交换结果。交互 CLI 默认使用 Docker，评测与已有嵌入入口使用宿主机 Shell。配置见 [命令沙箱](../README.md#命令沙箱)。

2026-12-16 长时记忆：新增 memory 基础设施包（MemoryEntry / MemoryStore / MemorySearch / MemoryService），由 Main 按项目目录组装。MemoryCommand 和 search_memory/save_memory 分别提供用户及模型入口。AgentLoop 通过注入的 Function 查询参考，Conversation 独立参考层参与预算但不直接写入消息日志；Plan、工作流和子 Agent 使用相同来源，独立评测默认不注入。存储使用有界 JSON 快照、文件锁、修订检查和原子替换，关闭模式不读写持久化记忆。详见 [LONG-TERM-MEMORY.md](LONG-TERM-MEMORY.md)。

2026-12-16 能力整合：PlanSpec.Step 增加 type/role/mode/skills/maxRounds/command/timeoutSeconds，旧构造和 JSON 默认 Agent/general。AgentStepExecutor 按内置角色收窄工具注册表并确定性注入技能，MixedStepExecutor 将命令步骤分派到局部 workflow_command 工具，仍走原有权限与 Hook。WorkflowEngine 发出开始/步骤/结束事件；HookScope 使工具和子 Agent 继承 workflow_id/step_id，并保持工具 matcher 的语义。WorkflowTemplate 只在 JSON 值内替换，命令参数限制为 token，展开后再校验。workflow-eval 独立运行隔离工作流，并将外部断言符合率与实际完成率分别报告。Main 注入独立子 Agent 预算和上述协作依赖。详见 [整合说明](WORKFLOW-INTEGRATION.md)。

2026-12-15 工作流终端视图：WorkflowCommand 将快照交给 Output.workflow，WorkflowView 只生成展示内容，按依赖排序并明确列出前置步骤；Output 统一控制字符过滤、中文折行、颜色和整块输出锁。详情视图保留完整验收命令与证据，状态回调追加紧凑卡片，进度只统计 PASSED。核心工作流和持久化不依赖视图。操作验收和离线预览见 [PLAN-WORKFLOW-CHECKLIST.md](PLAN-WORKFLOW-CHECKLIST.md)。

2026-12-15 轮次预算：AppConfig / ConfigLoader 通过默认值、配置文件、环境变量与命令行合并 maxRounds（默认 30）和 planMaxRounds（默认 20），Main 分别注入普通 AgentLoop、工作流步骤执行器和规划器。规划器在最后一轮撤掉工具并请求有界总结，将调查覆盖限制写入计划约束。原有 AgentLoop 仍保留轮次、重复调用、取消和上下文预算停止条件；评测清单 CLI 的默认 10 轮及子 Agent 显式预算保持独立。

2026-12-14 Plan 与工作流：新增 `workflow` 编排层，依赖既有 agent/llm/tool，底层不反向依赖它。`PlanGenerator` 只使用四个内置只读工具调查仓库，然后无工具生成 JSON，`PlanValidator` 校验结构、依赖与路径。`WorkflowService` 隔离会话当前计划；`WorkflowEngine` 选择依赖就绪步骤，`AgentStepExecutor` 用独立上下文调用原 AgentLoop，`WorkflowVerifier` 独立检查文件或通过工具权限执行验收命令。`WorkflowStore` 追加 JSONL 事件，执行前落盘、全程加锁、版本校验，异常恢复将未结束步骤阻塞。CLI 只负责 `/plan /execute /workflow` 的展示与输入；Main 组装依赖，Repl 提供共用 Ctrl+C 边界。详细流程、格式、限制与验证见 [PLAN-WORKFLOW.md](PLAN-WORKFLOW.md)。

评测支持快照关闭和开启两组对照。`EvaluationRunner` 用相同清单在独立工作区执行两组试验。`EvaluationMetrics` 从模型与工具追踪聚合指标，`EvaluationComparison` 按任务和重复序号配对。快照开关同时控制工具注册与归档作用域，普通 CLI 的默认行为仍按原配置运行。[长日志快照对照](AGENT-ENGINEERING.md#长日志快照对照)

2026-11-04 工程扩展：新增 `eval`（任务工作区与独立验收）、`trace`（主/子任务及模型调用的关联统计）、`artifact`（会话隔离的历史输出与检索）、`mcp`（固定版本 stdio 工具适配）。Main 绑定记录器和仓库并显式连接 MCP；ToolRegistry 承担工具作用域，TracingProvider 计量模型请求；ProcessIO 统一 Hook/Bash 的输入、输出、期限和清理。Repl 增加运行中取消，`/trace` 查看统一用量。详见 [使用、架构与验证](AGENT-ENGINEERING.md)。以下学习笔记中的早期工具数和类图保留阶段语境。

上下文修复（2026-11-02）：请求预算包含消息、工具 Schema 与回复预留；`AgentLoop` 先通过 `Conversation.trimToolOutputs` 免费回收已观察的工具结果，再按需调用摘要器。`SummaryBudget` 为生成及应用阶段提供首尾截短；`Conversation` 重建后重新计量。`Transcript` 用 compact 事件的可选 `toolUpdates` 重放保留区替换。`BashTool` 使用底层 `BoundedOutputBuffer` 保留首尾日志。Provider 增加兼容的独立回复上限重载。具体行为、兼容性与边界见 [CONTEXT-MANAGEMENT.md](CONTEXT-MANAGEMENT.md)。

终端展示更新（2026-11-02）：`Output` 统一渲染暖橙色角色标记、圆角权限卡片、流式文本与紧凑工具预览，并缓存最近 20 个完成结果供 `/details [编号]` 展开。缓存只属于界面层，`/clear` 和恢复会话时清理；不参与模型上下文或持久化。批量工具用 FIFO 关联展示标题与按序返回的结果，展示块统一持有输出锁。`Repl` 负责编号权限输入和状态条，`DetailsCommand` 在 `Main` 注册。说明和样例见 [TERMINAL-UI.md](TERMINAL-UI.md)。

> 这篇文档回答一个问题：**一条用户输入，到最终输出，中间经过了哪些类，每个类做了什么。**
>
> 建议配合源码一起看。面试前把这里过一遍，就能把整个项目串成一条线。

---

## 一、全局结构

### 1.1 包的职责

```
com.clicoding
├── Main.java          入口：组装依赖 + 启动。不含任何业务逻辑
│
├── cli/               终端交互层
│   ├── Repl.java        主循环：读输入、分发、展示
│   ├── Output.java      所有终端输出的唯一出口（颜色/格式/流式）
│   ├── Box.java         框线几何（宽度/折行/围框，纯函数）—— 权限卡片用
│   └── command/         斜杠命令（Day 14）—— 命令模式
│       ├── Command.java         命令接口（对称 Tool）
│       ├── CommandRegistry.java 注册表 + 分发 + 自动生成帮助（对称 ToolRegistry）
│       └── *Command.java        每条命令一个小对象（help/clear/…/skills/skill）
│
├── hook/              用户钩子（Day 14）—— 横切扩展点
│   ├── HookEvent.java    触发时机 + 失败方向语义（failClosedOnFault）
│   ├── HookContext.java  事件上下文（toJson 交给外部进程）
│   ├── HookDecision.java 三态裁决：允许 / 拦截 / 故障 ★
│   ├── Hook.java         hook 接口（Java 侧扩展）
│   ├── HookRunner.java   调度台：筛选、短路、串行、裁定失败方向 ★
│   ├── CommandHook.java  外部命令实现（stdin JSON + 退出码协议）
│   └── HookLoader.java   hooks.json 装载（两层来源、逐条容错）
│
├── skill/             技能包（Day 14）—— 数据驱动的能力
│   ├── Skill.java        技能 record：name/description/body/source
│   └── SkillStore.java   扫两层目录、frontmatter 解析、项目级覆盖用户级 ★
│
├── os/                操作系统层（Day 14）—— tool 和 hook 共用的底层
│   ├── ShellSupport.java ★ 平台 shell / 进程树终止 / 环境清理
│   └── Charsets.java     系统本地编码（文件兜底解码、子进程输出解码）
│
├── config/            配置
│   ├── AppConfig.java     不可变配置模型（record + Builder）
│   └── ConfigLoader.java  四层来源合并
│
├── llm/               LLM 抽象层
│   ├── LlmProvider.java     接口 —— 依赖倒置的关键
│   ├── ChatMessage.java     一条消息（含工具调用字段）
│   ├── ChatRequest.java     请求体
│   ├── ChatResponse.java    响应体
│   ├── ToolCall.java        模型请求调用工具的请求
│   ├── ToolDefinition.java  发给模型的工具说明书
│   ├── StreamCallback.java  流式回调
│   └── openai/
│       └── OpenAiCompatibleProvider.java   协议实现（HTTP + SSE）
│
├── agent/             ★ 核心：智能体逻辑
│   ├── AgentLoop.java        ReAct 循环
│   ├── AgentListener.java    事件回调接口
│   ├── AgentResult.java      循环结束状态
│   ├── Conversation.java     会话状态（消息历史的唯一持有者）
│   ├── ToolRunner.java       ★ 工具执行调度：只读并发、写串行（Day 13）
│   ├── MessageSink.java      ★ 历史变化的出口（Day 10）
│   ├── SubAgentRecorder.java ★ 子 Agent 旁路记录的抽象（Day 13）
│   ├── SubAgentProgress.java ★ 子 Agent 的进度出口（Day 13，第六轮审查补）
│   ├── AgentSubAgentRunner.java ★ 子 Agent 执行器：新会话 + 新工具表（Day 13）
│   ├── ContextCompressor.java 压缩器接口 —— 把"谁来写摘要"抽走（Day 11）
│   ├── LlmCompressor.java    ★ 模型摘要（主力）：读懂内容再写，含降级
│   ├── RuleBasedCompressor.java 规则摘要（兜底）：零成本、不会失败
│   ├── Compactor.java        压缩算法：算切点、写规则摘要
│   ├── ToolOutputTrimmer.java ★ 工具输出专项瘦身
│   ├── CompactResult.java    一次压缩的结果
│   ├── TokenEstimator.java   Token 估算
│   └── ModelLimits.java      上下文窗口容量表
│
├── prompt/            提示词工程（Day 12）
│   ├── SystemPromptBuilder.java  ★ 分层组装（顺序 = 缓存友好性）
│   ├── SystemPrompt.java         组装结果 + 分层构成（供 /context 展示）
│   ├── ProjectInstructions.java  CLAUDE.md 的查找与加载
│   └── SubAgentPrompt.java       子 Agent 的提示词（处境不同，规则不同）
│
├── session/           会话持久化（Day 10）
│   ├── Transcript.java      单个会话的【只追加】JSONL 日志 ★
│   ├── SessionStore.java    目录管理、列表、创建、恢复、删除 ★
│   ├── SessionMeta.java     写在文件首行的元数据
│   ├── SessionSubAgentRecorder.java ★ 子 Agent 记录的落地实现（Day 13）
│   └── SessionInfo.java     列表页上的一行摘要
│
└── tool/              工具系统（10 个工具）
    ├── Tool.java             工具契约
    ├── ToolRegistry.java     注册中心 + 统一执行入口（含 hook 触发点，Day 14）
    ├── ToolResult.java       执行结果（含全局输出上限 + 给用户看的附注）
    ├── SubAgentRunner.java   ★ "跑一个子 Agent"的接口 —— 打断包级循环依赖（Day 13）
    ├── JsonSchema.java       参数 Schema 构造器
    ├── Workspace.java        路径解析与工作目录边界判断 ★
    ├── FileSupport.java      原子写 / 换行符 / 编码自适应 / 惰性读取 ★
    ├── ScanRules.java        共享遍历规则：忽略哪些目录、什么算文本 ★
    ├── PermissionMode.java        ask / auto / read-only ★
    ├── PermissionManager.java     权限检查接口
    ├── DefaultPermissionManager.java  决策逻辑（工具维度 + 路径维度）
    ├── PermissionPrompter.java    询问用户的接口
    ├── PermissionDecision.java    放行或拒绝
    ├── JsonArgs.java              参数读取的唯一一份宽容规则 ★
    └── impl/
        ├── ReadFileTool.java   读文件（带行号，惰性分页）
        ├── ListDirTool.java    列目录（树形，可控深度）
        ├── GlobTool.java       按文件名模式查找
        ├── GrepTool.java       按内容正则搜索
        ├── WriteFileTool.java  创建/整体覆盖（原子写）
        ├── EditFileTool.java   精确替换（唯一性检查）
        ├── MoveFileTool.java   移动/重命名（默认拒绝覆盖）
        ├── BashTool.java       执行命令（超时/限流/进程树终止）
        ├── TaskTool.java       派子 Agent（默认只读，禁止递归）
        └── SkillTool.java      按名加载技能正文（只读，动态 description，Day 14）
```

> ★ 这些是沉淀出的**基础设施**，被多个工具 / hook 共享：
>
> | 类 | 谁在用 | 解决什么 |
> |---|---|---|
> | `Workspace` | 全部 7 个文件类工具 | 保证对"同一个路径指向哪里"有一致理解 |
> | `FileSupport` | read/write/edit/move/grep | 原子写、换行符、编码、惰性读取这些"脏活" |
> | `ScanRules` | list_dir/glob/grep | 保证三个搜索工具**可见范围一致**，否则模型会对项目形成矛盾认知 |
> | `os.ShellSupport`（Day 14） | BashTool、CommandHook | 平台 shell 选择、进程树终止、敏感环境变量清理 —— 起子进程的"脏活" |
>
> **`ShellSupport` 为什么在 `os` 包而不在 `tool` 包**（和前三个不一样）：
> 它的两个使用方是 `tool`（BashTool）和 `hook`（CommandHook）。放进 tool 会让
> hook→tool、tool→hook 成**包级双向依赖**；下沉到 os 后两边都指向底层，没有环。
> **被多个包共享的基础设施，要放在它们共同的下方。**

### 1.2 依赖方向（**架构的核心约束**）

```
                   ┌─────────────────────────┐
                   │          Main           │  ← 唯一知道所有类的地方
                   └────────────┬────────────┘
                                │ 组装并注入
        ┌───────────────────────┼───────────────────────┐
        ▼                       ▼                       ▼
  ┌──────────┐           ┌────────────┐          ┌────────────┐
  │  config  │           │    cli     │          │   agent    │
  │          │           │            │          │            │
  │AppConfig │◀──────────│   Repl     │─────────▶│ AgentLoop  │
  │  Loader  │           │   Output   │  驱动     │Conversation│
  └──────────┘           │ command/*  │          └──────┬─────┘
                         └─────┬──────┘                 │
                               │                        │ 定义接口
                               │ 持有                    ▼
                               │                 ┌──────────────┐
                               │                 │ AgentListener│(接口)
                               │                 │ MessageSink  │(接口)
                               │                 └──────────────┘
                               ▼                        ▲
                        ┌────────────┐                  │ 实现
                        │  session   │──────────────────┘
                        │            │
                        │ Transcript │  ← 唯一同时实现 MessageSink 的类
                        │SessionStore│
                        └─────┬──────┘
                              │ 依赖
                              ▼
                        ┌────────────┐          ┌────────────┐
                        │    llm     │◀─────────│    tool    │
                        │            │          │            │
                        │LlmProvider │          │ToolRegistry│
                        │  (接口)    │          │  Tool      │
                        └─────┬──────┘          └──┬───┬──┬──┘
                              │                    │   │  │
                              ▼                    │   │  │
                    ┌──────────────────┐           │   │  │
                    │OpenAi兼容实现     │           │   │  │
                    │(HTTP + SSE)      │           │   │  │
                    └──────────────────┘           │   │  │
                                                   ▼   ▼  ▼
                                            ┌──────┐ ┌────┐ ┌────┐
                                            │ hook │ │skill│ │ os │  ← 底层三件
                                            └──┬───┘ └────┘ └─┬──┘
                                               │              ▲
                                               └──────────────┘
```

**Day 14 新增的三个底层包**，全部只被依赖、不依赖上层：

| 包 | 被谁依赖 | 依赖谁 |
|---|---|---|
| `hook` | tool（执行前后触发）、agent（子 Agent 同一套 hook）、cli（UserPromptSubmit） | `os`（CommandHook 要起子进程） |
| `skill` | tool（SkillTool）、cli（/skills、/skill-name） | 无（纯数据 + 文件解析） |
| `os` | tool（BashTool）、hook（CommandHook） | 无（JDK 之外零依赖） |

**四条必须守住的规则**：

| 规则 | 违反的后果 |
|---|---|
| **`agent` 不依赖 `cli`** | 核心逻辑和终端绑死 → 无法测试、无法换界面。这就是 `AgentListener` 存在的原因 |
| **`agent` 不依赖 `session`** | 核心逻辑和文件系统绑死 → 单测要写临时文件。这就是 `MessageSink` 存在的原因 |
| **`llm` / `tool` 不依赖上层** | 底层被业务逻辑污染 → 换协议、加工具都要改底层 |
| **`hook` / `skill` / `os` 不依赖上层**（Day 14） | 同上。hook 的裁决走**返回值**不走回调 —— 所以 hook 系统没有新增任何反向依赖 |
| **只有 `Main` 知道所有类** | 依赖关系散落各处 → 想知道"谁用了谁"要翻遍全项目。这叫**组合根（Composition Root）** |

> **面试可以这样讲**：整个项目是一条单向依赖链
> `Main → cli → agent → llm/tool`，没有任何反向依赖。
> 需要反向通信的地方（Agent 要通知界面、要落盘）用**接口回调**打破，
> 而不是直接引用 —— 这是依赖倒置的典型应用。
>
> Day 10 加持久化时这条规则又一次生效了：`Conversation` 需要"把消息写进文件"，
> 但它定义的是 `MessageSink` 接口（在 `agent` 包），
> 真正的实现 `Transcript` 在 `session` 包。**核心不知道外围的存在** ——
> 所以 `AgentLoopTest` 里跑一轮循环，根本不需要碰文件系统。

#### 反向依赖清单：一共八条，全部靠接口打破

单向依赖链不是免费的 —— 每出现一次"底层需要回调上层"，就要付出一个接口的代价。
这个项目到现在为止付了八次：

| # | 谁需要回调 | 接口（定义在） | 实现（在） | 出现在 |
|---|---|---|---|---|
| 1 | Agent 要通知界面 | `AgentListener`（agent） | `Repl`（cli） | Day 5 |
| 2 | 核心要落盘 | `MessageSink`（agent） | `Transcript`（session） | Day 10 |
| 3 | 权限要问用户 | `PermissionPrompter`（tool） | `Repl`（cli） | Day 9 |
| 4 | 核心要调模型 | `LlmProvider`（llm） | `OpenAiCompatibleProvider`（llm.openai） | Day 1 |
| 5 | 工具要压缩历史 | `ContextCompressor`（agent） | `LlmCompressor` / `RuleBasedCompressor` | Day 11 |
| 6 | **工具要跑 Agent** | `SubAgentRunner`（tool） | `AgentSubAgentRunner`（agent） | **Day 13** |
| 7 | **Agent 要记录过程** | `SubAgentRecorder`（agent） | `SessionSubAgentRecorder`（session） | **Day 13** |
| 8 | **Agent 要报进度** | `SubAgentProgress`（agent） | `Repl`（cli） | **Day 13（第六轮审查补）** |

> **`Repl` 一个人实现了其中四条**（1、3、8 和一个 `AutoCloseable`）。
> 这不是巧合 —— 它的角色就是"把所有核心层的事件翻译成终端输出"，
> 所以每加一种事件出口，它就会多实现一个接口。
>
> **这是分层的正常代价，不是设计缺陷**：换来的是 `agent` / `tool` 包
> 完全不认识终端（它们只认识接口），所以那些包能脱离终端做单元测试。
> 如果嫌接口多就把它们合并成一个大接口，反而会让每个实现方
> 都被迫实现一堆自己用不到的方法。

> **第 6 条最值得注意**：它的方向和第 4 条正好相反。
> `SubAgentRunner` 定义在 **`tool` 包**、实现放在 **`agent` 包** ——
> 因为调用方（`TaskTool`）在 tool 包里，
> 而 `agent` 本来就依赖 `tool`，再把接口放 agent 就成环了。
>
> **接口该定义在"调用方"那一侧，而不是"实现方"那一侧。**
> 这条和"接口属于高层"的直觉相反，但它才是依赖倒置真正要说的事：
> **谁需要这个能力，接口就归谁** —— 只有这样才能保证依赖箭头始终指向接口。

> **Day 14 的 hook 系统没有让清单变成"九条"**，这一点值得单独说。
> hook 明明是个"底层要向上层报告结果"的场景（工具执行前后，
> 要把用户 hook 的裁决送回 `ToolRegistry`），但它用的是**返回值**：
>
> ```
> ToolRegistry ──run(HookContext)──▶ HookRunner ──▶ Hook / CommandHook
>              ◀──HookDecision─────────────────────
> ```
>
> **裁决走返回值、不走回调**，就没有"底层定义接口、上层实现"的需求，
> 反向依赖一条没加。什么时候才需要接口回调？**当底层要在"自己的时间"里
> 通知上层时**（Agent 循环跑着跑着要报进度）；hook 是同步调用、当场拿结果，
> 返回值就是最自然的形状。

### 1.3 工具系统的内部结构

```
                        ┌─────────────────┐
                        │    AgentLoop    │  编排：循环 + 四条终止条件
                        └────────┬────────┘
                                 │ run(calls, listener)
                                 ▼
              ┌────────────────────────────────────────┐
              │             ToolRunner                 │  ★ 调度：分批（Day 13）
              │   只读的连续段 → 并发；写操作 → 单独成批串行    │
              │   结果顺序 = 请求顺序，回调只在调用线程上        │
              └────────┬───────────────────────┬───────┘
                       │ 串行批                 │ 并发批（虚拟线程 + 信号量）
                       ▼                       ▼
              ┌────────────────────────────────────────┐
              │             ToolRegistry               │  ★ 唯一入口
              │  查找 → 解析参数 → 权限检查 → 执行 → 兜底  │
              └───┬────────────────────────────────┬───┘
                  │                                │
          依赖接口 │                                │ 依赖接口
                  ▼                                ▼
    ┌──────────────────────┐          ┌──────────────────────┐
    │  PermissionManager   │          │         Tool         │  契约
    │    （决策逻辑）        │          │     （9 个实现）      │
    └──────────┬───────────┘          └──────────┬───────────┘
               │ 询问                             │ 使用
               ▼                                  ▼
    ┌──────────────────────┐          ┌──────────────────────────┐
    │ PermissionPrompter   │          │     基础设施（共享）       │
    │  （接口，cli 层实现）  │          │  Workspace   FileSupport  │
    └──────────────────────┘          │  ScanRules               │
                                      └──────────────────────────┘
                                                  ▲
                                                  │ 子 Agent 复用同一套
                                      ┌───────────┴────────────┐
                                      │    SubAgentRunner      │ (接口，agent 实现)
                                      │  ── 新 Conversation     │
                                      │  ── 新 ToolRegistry     │  ← 递归在这里被切断
                                      │  ── 共享 PermissionManager │
                                      └────────────────────────┘
```

**各类的职责边界**：

| 类 | 职责 | **不该知道**什么 |
|---|---|---|
| `AgentLoop` | 循环编排、终止判断 | 工具内部怎么实现、本轮该不该并发 |
| `ToolRunner` | 分批与并发调度、保证结果顺序 | 工具做什么、权限怎么判 |
| `ToolRegistry` | 查找、解析、**权限关卡**、异常兜底 | 具体工具的业务逻辑 |
| `SubAgentRunner` | 跑一个上下文隔离的子 Agent | 谁在调用它、为什么要调 |
| `PermissionManager` | 决定放行 / 拒绝 / 询问 | 界面长什么样 |
| `PermissionPrompter` | 向用户征求许可 | 权限规则是什么 |
| `Tool` | 单一能力的契约 | 权限、历史、其他工具 |
| `Workspace` / `FileSupport` / `ScanRules` | 路径 / 文件 / 遍历的公共能力 | 任何具体工具的存在 |

**并发下的三条串行化约束**（Day 13 起，第六轮审查补齐）：

| 共享资源 | 串行化在哪里 | 为什么放在那儿 |
|---|---|---|
| **用户的注意力** | `DefaultPermissionManager.askLock` | "同一时刻只能被问一个问题"是**权限系统的语义约束**，不是界面细节。放在 `Repl` 里的话，正确性就押在"每个询问器实现都记得同步"上 |
| **终端** | `Output.outputLock` | 它是唯一真正被多线程共享的资源，锁放在它自己身上，而不是每个调用点 |
| **磁盘** | `ToolRunner` 的信号量 | 只读调用并发、写操作串行 —— 但上限是**每批**的，嵌套时会放大（见那个常量的说明） |

> **三条的共同点：把互斥放在"资源"那一侧，而不是"调用方"那一侧。**
> 调用方会变多（今天就在 `Repl` 之外多了子 Agent 的虚拟线程），
> 而资源只有一份。

**四条结构规则**：

1. **`ToolRegistry` 是唯一入口** —— 权限检查挂在这里，任何调用方都绕不过。
   Day 13 加并发和子 Agent 时这条规则的价值直接兑现了：
   两个新功能都没有绕开权限层，**一行判断都不用加**
2. **决策与交互分离** —— `PermissionManager`（tool 包）做决策，
   `PermissionPrompter`（cli 层实现）做交互，核心逻辑仍可脱离终端测试。
   模式不再是启动常量：`DefaultPermissionManager.setMode()` 运行期可切换
   （`/permissions <mode>`），切换即清空会话授权；运行期未知输入拒绝切换
   （对照启动期的"回落 ASK + 警告"—— 运行期回落是放松，必须拒绝）
3. **基础设施靠组合，不靠继承** —— 三个基础设施类被工具**持有**，而不是被继承。
   继承会带来"工具即文件操作器"的错误语义绑定，组合则允许一个工具同时用多个
4. **调度与执行分离**（Day 13）—— `ToolRunner` 决定"怎么跑"，
   `ToolRegistry` 负责"跑一个"。并发策略变化（上限、批的切法）不需要碰执行逻辑，
   而新增一个工具也不需要知道自己是并发跑的

---

## 二、启动流程

```
$ java -jar clicoding.jar --model=deepseek-chat
```

```
Main.main(args)
 │
 ├─ ① 拦截 --help / --version  →  直接返回，不初始化任何东西
 │
 ├─ ② ConfigLoader.load(args)          【四层合并，后者覆盖前者】
 │     ├─ readConfigFile()   ← ~/.clicoding/config.json（不存在则空）
 │     ├─ applyConfigFile()  ← 铺底
 │     ├─ applyEnv()         ← 环境变量覆盖
 │     ├─ applyArgs()        ← 命令行最后覆盖
 │     └─ builder.build()    →  AppConfig（不可变 record）
 │
 ├─ ③ config.hasApiKey()? 否 → 打印引导信息 + exit(1)
 │
 ├─ ④ 组装依赖（组合根的全部工作）
 │     ├─ Workspace workspace = Workspace.currentDirectory()
 │     │    └─ 所有文件工具【共享同一个实例】，保证路径解析规则完全一致 ——
 │     │       否则会出现"read 读的是 A、edit 改的是 B"这种极难排查的问题
 │     ├─ HookLoader.load(workspace.root())   【Day 14】
 │     │    ├─ 读 ~/.clicoding/hooks.json + <工作区>/.clicoding/hooks.json（叠加）
 │     │    ├─ 问题打印 [警告]（坏配置只跳过，不阻止启动）
 │     │    └─ HookRunner hookRunner = new HookRunner(hooks)
 │     ├─ ToolRegistry tools = new ToolRegistry(permissions, hookRunner)
 │     │    ├─ 读：ReadFileTool / ListDirTool
 │     │    ├─ 搜：GlobTool / GrepTool
 │     │    ├─ 写：WriteFileTool / EditFileTool / MoveFileTool
 │     │    ├─ 执行：BashTool
 │     │    ├─ 子 Agent：TaskTool
 │     │    └─ 技能：SkillTool                       ← 加工具只需这一行
 │     ├─ SkillStore skills = SkillStore.scan(workspace.root())   【Day 14】
 │     │    ├─ 读 ~/.clicoding/skills/ + <工作区>/.clicoding/skills/（项目级覆盖）
 │     │    └─ 问题打印 [警告]（含"谁覆盖了谁"）
 │     ├─ SessionStore store = SessionStore.forWorkspace(workspace.root())
 │     │    └─ 定位到 ~/.clicoding/projects/<项目slug>/sessions/
 │     │       建不出来就降级成"不记录"，不阻止启动
 │     ├─ LlmProvider provider = new OpenAiCompatibleProvider(config)
 │     │    └─ 构造器里创建 HttpClient（持有连接池，必须复用）
 │     ├─ CommandRegistry commands = new CommandRegistry()          【Day 14】
 │     │    ├─ register(new HelpCommand(commands))   ← 先建空表再装 HelpCommand
 │     │    ├─ register(...12 条内置命令)
 │     │    └─ for (Skill s : skills.all()) register(new SkillCommand(s))
 │     └─ AgentLoop agentLoop = new AgentLoop(provider, tools, config.stream())
 │
 │     ★ AgentSubAgentRunner 同样注入 hookRunner —— 子 Agent 的工具表
 │       也带同一套 PreToolUse/PostToolUse 检查，不能借派活绕过 hook
 │
 ├─ ⑤ new Repl(config, provider, tools, agentLoop, permissions, store,
 │            compressor, systemPrompt, commands, hookRunner)
 │     ├─ TerminalBuilder.system(true)   ← 接管真实终端
 │     ├─ LineReaderBuilder             ← 行编辑 + 历史（↑↓ 翻历史）
 │     └─ new Output(terminal.writer(), detectColorSupport(terminal))
 │          ⚠ 注意：这里【不创建 Conversation】—— 见下面 run() 里的说明
 │
 ├─ ⑥ repl.run()
 │     ├─ out.banner(...)                  ← 先打招呼（不依赖任何会话状态）
 │     ├─ openSession()                    ← 决定用哪个 transcript
 │     │    ├─ --no-session        → null（不记录）
 │     │    ├─ --resume=<id>       → store.resume(id)（读旧文件 + 新建 + 搬历史 + 修剪尾巴）
 │     │    ├─ --resume（不带 id）  → 列出历史让用户挑
 │     │    └─ 什么都不加            → store.create()（全新会话）
 │     ├─ adoptSession(session)            ← 建 Conversation（消息出口指向 transcript）
 │     │    └─ 有历史就 conversation.restore(history)
 │     │         └─ 结尾悬空的话补一条中断说明（会正常写进新文件）
 │     ├─ announceSession()                ← 播报"恢复了什么 / 有什么遗留问题"
 │     └─ 进入主循环（见下）
 │
 └─ ⑦ try-with-resources 逆序关闭
       ├─ repl.close()      → transcript.close("closed") → terminal.close()
       │                       ↑ 兜底写 end 记录（幂等，正常路径已写过）
       └─ provider.close()  → httpClient.close()
```

**为什么 Conversation 不在构造器里创建？**

因为它和"当前打开的是哪个 transcript 文件"是绑定的，
而 `--resume` 不带 id 时要**先问用户选哪个**——那需要 `lineReader`，
构造阶段还没有。所以顺序被拉成了
`banner → openSession → adoptSession → announceSession`。

> **这里有个通用的教训**：当一个对象需要"先和用户交互才能确定依赖"时，
> 构造器就不再是合适的入口了 —— 因为构造器不能等待输入。
> 解法是把初始化从构造器挪到一个显式的 `initialize/run` 步骤，
> 代价是对象会有一段"半初始化"的状态（这里的 `conversation` 暂时是 null）。
> 这个代价可以接受，前提是**只有一个入口**（`run`），
> 这样"用到它时还没初始化"的路径根本不存在。

**为什么关闭顺序重要？**

`try (A a = ...; B b = ...)` 关闭顺序是 **B 先、A 后**（逆序）。
这里 Repl 先关（恢复终端），再关 Provider —— 必须在终端恢复之后才能安全打印收尾信息。

> **面试点**：`ConfigLoader` 只负责"读"，不负责"缺 Key 怎么提示用户"。
> 这叫**关注点分离** —— 加载器不知道用户长什么样，交互层的事交给交互层。

---

## 三、请求流程 A：普通对话（不触发工具）

```
你 › 你好
```

```
Repl.chat("你好")
 │
 ├─ ⓪ UserPromptSubmit hook（Day 14）      ← 入历史【之前】，拦下就不进对话
 │      └─ hookRunner.run(HookContext.userPrompt("你好"))
 │           ├─ 拦截 → out.info("被 hook 拦截：…")，本轮直接返回
 │           └─ 放行 → note（若有）作为附注展示，继续
 │
 ├─ ① conversation.addUser(composeMessage("你好"))   ← 消息入历史
 │      └─ composeMessage：若 pendingSkills 非空，把技能正文拼成前缀
 │         （【技能指南 · name】+ body + 分隔线），拼完清空 —— 见 /<技能名>
 │      └─ 内部走 append()：加入 messages 列表 + 通知 MessageSink
 │           └─ Transcript.onAppend()  →  追加一行 JSONL + flush
 │                 ★ 这是【落盘的唯一路径】。所有消息的产生点
 │                   （Repl、AgentLoop、回滚、清空）都必须经过 Conversation，
 │                   而 Conversation 保证每次都通知出口 —— 结构上不可能漏
 │
 ├─ ② 记录 token 基线（用于算本次增量）
 │
 ├─ ③ agentLoop.run(conversation, this)   ← 注意 this：Repl 自己就是监听器
 │    │
 │    ├─ tools.definitions()  → List<ToolDefinition>   ← 每轮都要重新发
 │    │
 │    ├─ 检查 conversation.usageRatio() ≥ 0.9 ?
 │    │    是 → 返回 CONTEXT_EXHAUSTED（一次模型调用都不浪费）
 │    │
 │    ├─ 【第 1 轮开始】
 │    ├─ listener.onRoundStart(1, 10)
 │    │    └─ Repl.onRoundStart → out.assistantStart()（换行、重置行首状态）
 │    │
 │    ├─ callModel()
 │    │    ├─ conversation.messages()  → List.copyOf 不可变快照
 │    │    └─ provider.chatStream(context, toolDefs, listener::onTextDelta)
 │    │         │
 │    │         └─ OpenAiCompatibleProvider.chatStream()
 │    │              ├─ ChatRequest.of(model, msgs, maxTokens, temp, true, tools)
 │    │              │    └─ 流式时自动附上 stream_options.include_usage
 │    │              ├─ toJson()  → JSON 字符串
 │    │              ├─ HttpRequest：POST /chat/completions + Bearer 鉴权
 │    │              ├─ httpClient.send(request, BodyHandlers.ofInputStream())
 │    │              │    ↑ 关键：响应头一到就返回，body 是边到边读的流
 │    │              └─ parseSse(body, callback)
 │    │                   ├─ 逐行读，跳空行、跳非 data 行
 │    │                   ├─ [DONE] → break
 │    │                   ├─ usage 块 → 解析（必须在 choices 判断之前！）
 │    │                   ├─ delta.content → callback.onToken(delta)
 │    │                   │     └─ Repl.onTextDelta → out.assistantChunk()
 │    │                   │          └─ writer.print + flush  ← 打字机效果
 │    │                   └─ delta.tool_calls → ToolCallAccumulator 累积
 │    │              → 返回 ChatResponse
 │    │
 │    ├─ conversation.recordUsage(response.usage())
 │    ├─ listener.onRoundEnd() → out.assistantEnd()（补换行）
 │    │
 │    ├─ response.wantsToolCall() ?
 │    │    否 ↓
 │    ├─ conversation.addAssistant(text)
 │    └─ return AgentResult.completed(text, 1)
 │
 ├─ ④ 计算 token 增量 = 当前总量 - 基线
 ├─ ⑤ out.usage(增量, 耗时, conversation)
 │      └─ 显示 "本次 X in / Y out · Zs · 下轮上下文 ~A / B"
 │
 └─ ⑥ switch(result.status()) → 处理四种结局
       └─ conversation.isNearLimit()? → 额外预警
```

**这条路径上没有工具参与。** 模型直接给出文本，`wantsToolCall()` 为 false，循环第一轮就结束。

---

## 四、请求流程 B：工具调用（Agent 循环）

```
你 › 读取 pom.xml，告诉我用了哪些依赖
```

这是**本项目最重要的一条链路**。注意它比流程 A 多了一个"循环回来"的动作。

### 第 1 轮：模型要求动手

```
AgentLoop 第 1 轮
 │
 ├─ listener.onRoundStart(1, 10) → out.assistantStart()
 │
 ├─ callModel() → ChatResponse{
 │       content: "I'll read the pom.xml file...",
 │       toolCalls: [ToolCall(id="call_01", name="read_file",
 │                           arguments="{\"path\":\"pom.xml\"}")],
 │       finishReason: "tool_calls"
 │   }
 │    │
 │    └─ 流式过程中：content 逐字推给界面；tool_calls 分片在累积器里拼装
 │
 ├─ conversation.recordUsage(...)
 ├─ listener.onRoundEnd() → out.assistantEnd()
 │
 ├─ wantsToolCall() → true，进入工具分支
 │
 ├─ 计算签名 "read_file({\"path\":\"pom.xml\"})"
 │    └─ 与上次比较：首次 → repeatCount = 0
 │
 ├─ ④ conversation.addAssistantToolCalls([call_01])
 │      【关键】必须原样保留！不能简化成 "[想读 pom.xml]" 这样的文本 ——
 │             后面的 tool 结果要靠 id 和它配对
 │
 ├─ ⑤ executeToolCalls([call_01], conversation, listener)
 │    └─ for (ToolCall call : calls)
 │         ├─ listener.onToolCall(call) → Repl.onToolCall
 │         │    └─ previewArguments() 解析参数 → out.toolCall()
 │         │         显示：  → read_file  path=pom.xml
 │         │
 │         ├─ tools.execute(call)                      【ToolRegistry】
 │         │    ├─ find("read_file") → Optional<ReadFileTool>
 │         │    │    空 → 返回 error("不存在该工具，可用：...")
 │         │    ├─ parseArguments("{\"path\":\"pom.xml\"}")
 │         │    │    失败 → 返回 error("参数不是合法 JSON")   ← 模型会产坏 JSON
 │         │    │
 │         │    ├─ ★ PreToolUse hook ★（Day 14，在权限之前）
 │         │    │    hookRunner.run(HookContext.beforeTool(name, args))
 │         │    │    ├─ 拦截 → 直接返回 error("被 PreToolUse hook 拦截：…")
 │         │    │    │         ← 原因回传模型；hook 自身故障也算拦（fail-closed）
 │         │    │    └─ 放行 → 继续
 │         │    │
 │         │    ├─ ★ 权限检查 ★                        【PermissionManager】
 │         │    │    ① tool.isReadOnly(args)？ → 放行（不问模式）
 │         │    │         ↑ 带参数！task(mode=full) 在这里如实报告"有副作用"
 │         │    │    ② AUTO 模式？        → 放行
 │         │    │    ③ READ_ONLY 模式？   → 拒绝（带可执行的建议）
 │         │    │    ④ 本次会话已授权？    → 放行
 │         │    │    ⑤ 询问用户（askLock 串行）→ PermissionPrompter
 │         │    │         └─ Repl.prompt() 弹确认 → y / a / n
 │         │    │    拒绝 → 返回 error(拒绝原因)  ← 原因会回传给模型
 │         │    │
 │         │    ├─ tool.execute(map)                   【ReadFileTool】
 │         │    │    ├─ workspace.resolve(路径)  ← 统一的路径解析
 │         │    │    ├─ Files.exists / isDirectory 检查 → error 或继续
 │         │    │    ├─ FileSupport.looksBinary() 读前 8KB 找 NUL 字节
 │         │    │    ├─ FileSupport.readLines() 惰性分页 + 编码自适应
 │         │    │    ├─ 逐行拼 "行号\t内容\n"
 │         │    │    └─ ToolResult.ok(文本)
 │         │    │   （任何异常 → catch → ToolResult.error）
 │         │    │
 │         │    ├─ ★ PostToolUse hook ★（Day 14，成败都触发）
 │         │    │    hookRunner.run(HookContext.afterTool(name, args, content))
 │         │    │    ├─ 拦截 → 原因【追加】进 ToolResult（不改写成败）
 │         │    │    │         ← 副作用已发生拦不回；hook 故障放行（fail-open）
 │         │    │    └─ 放行 → note（若有）挂到 ToolResult.note（给用户看）
 │         │    └─ withElapsed(耗时)
 │         │
 │         ├─ listener.onToolResult(result) → out.toolResult()
 │         │    └─ 显示：  ✓ 返回 80 行 / 3041 字符  ·  1ms
 │         │               + 前 6 行预览
 │         │
 │         └─ ⑥ conversation.addToolResult(call.id(), result.content())
 │              【关键】结果进历史 —— 这就是 Day 5 补上的那一步
 │                     回传的是【完整内容】，不是摘要
 │
 └─ 循环继续 → 进入第 2 轮
```

### 第 2 轮：模型看到结果，给出回答

```
AgentLoop 第 2 轮
 │
 ├─ 检查上下文占用（防止越跑越接近上限）
 ├─ listener.onRoundStart(2, 10)
 │    └─ out.round(2, 10) 显示 "── 第 2 / 10 轮 ──"
 │
 ├─ callModel()
 │    └─ 这次发出的历史有 4 条：
 │         [0] system      —— 角色设定 + 工具使用规则
 │         [1] user        —— "读取 pom.xml..."
 │         [2] assistant   —— tool_calls=[call_01]     ← 模型能看见自己请求了什么
 │         [3] tool        —— pom.xml 的 80 行内容      ← 模型能看见结果 ★★★
 │
 │    模型基于 [3] 的真实内容生成分析
 │
 ├─ wantsToolCall() → false
 ├─ conversation.addAssistant("| jackson-databind | 2.17.1 | ...")
 └─ return AgentResult.completed(text, 2)
```

**第 2 轮是"智能体"成立的关键**：模型在第 2 轮看到的不是自己的想象，
而是第 1 轮动作的**真实结果**。

### 循环的终止

AgentLoop 的 for 循环有**四条**出口（详见 [day05-agent-loop.md](day05-agent-loop.md)）：

| 出口 | 判断位置 | 结果 |
|---|---|---|
| ① 模型不再请求工具 | 每轮 `wantsToolCall()` 为 false | `COMPLETED` |
| ② 达到轮数上限 | for 循环自然结束 | `MAX_ROUNDS` |
| ③ 连续 3 次相同调用 | 写入历史**之前** | `LOOP_DETECTED` |
| ④ 上下文 ≥ 90% | 每轮**开始前** | `CONTEXT_EXHAUSTED` |

**出口 ④ 在 Day 11 多了一道前置动作**：

```
每轮开始
  │
  ├─ 占用 ≥ 80%？ ──是──▶ conversation.compact()
  │                          ├─ 压得动 → 继续往下走（不停止）
  │                          └─ 压不动 → 落到下面的判断
  │
  ├─ 占用 ≥ 90%？ ──是──▶ 停止（CONTEXT_EXHAUSTED）
  │
  └─ 正常调用模型
```

**顺序不能反**：先判断停止的话，压缩永远没机会执行 —— 而那正是它最该被执行的时候。

**"压不动"的两种情况**（此时才会真的停止）：

- 单条消息本身就超过保留预算（比如一次 `read_file` 读进来一个大文件）
- 历史太短、找不到安全的切分点（切点必须落在 user 消息上）

---

## 五、请求流程 C：斜杠命令

**不经过 LLM，纯本地处理**，所以是瞬时的、免费的。

```
Repl.run() 检测到 input.startsWith("/")
 │
 └─ Repl.handleCommand(input)
      │
      └─ CommandRegistry.execute(input, repl)          ← Day 14：命令模式
           ├─ 拆分 input.split("\\s+", 2) → 名字 + 剩余参数
           ├─ find(name)：先按 name 再按 aliases 找（大小写不敏感）
           │    └─ 找不到 → unknownMessage()：列出相近命令
           └─ command.execute(args, repl)              ← 执行时才拿到 Repl

  12 条内置命令（每条一个小对象）+ N 条技能命令（SkillCommand）：
  /help /clear /context /compact /sessions /resume /tools
  /permissions [ask|auto|read-only] [--yes]（别名 /perm，切到 auto 需 --yes）
  /config /exit /quit /skills /<技能名>...

      ├─ /help    → out.help(commands.helpLines())     从注册表自动生成
      │
      ├─ /clear   → conversation.clear()
      │              ├─ removeIf(role != SYSTEM) + turnCount = 0
      │              │   保留 system prompt 和累计 token 统计
      │              └─ 通知 MessageSink → transcript 追加一行 {"type":"clear"}
      │                  ★ 文件里【不删】任何东西，只是记一笔"从这以后前面不算了"
      │
      ├─ /context → out.context(conversation)
      │              ├─ conv.messageCount() / turnCount()
      │              ├─ conv.usageRatio()
      │              │    └─ TokenEstimator.estimateMessages()
      │              │         └─ 逐字符判断 CJK，按系数估算（不调 API）
      │              ├─ ModelLimits.format()  65536 → "64K"
      │              ├─ conv.totalPromptTokens() / totalCompletionTokens()
      │              └─ conv.validate()  ★ 结构体检
      │                   ├─ system 唯一且在首位？
      │                   ├─ 有空 user 消息？
      │                   ├─ 结束位置干净？（不能是 user 或 tool）
      │                   └─ tool 消息与 tool_calls 双向配对完整？
      │
      ├─ /compact → conversation.compact()
      │              ├─ 压缩成功 → out.compact(result) 展示"省了多少"
      │              └─ 压不动   → 说明原因（历史太短 / 找不到安全切点）
      │
      ├─ /sessions → store.list()  （轻量扫描，不加载完整历史）
      │              └─ 排除当前会话后列出（见 Repl.listSessions 的注释）
      │
      ├─ /resume   → 不带参数：列出 → 让用户挑 → switchSession(id)
      │              带参数  ：序号（相对最近一次列表）或会话 id
      │              └─ switchSession 的顺序很关键：
      │                   ① store.resume(id)  ← 先建好新的
      │                   ② saveSession()     ← 成功了才关旧的
      │                   ③ adoptSession(next) + announceSession()
      │                 ★ 反过来写的话，一旦恢复失败，用户手里什么都没了
      │
      ├─ /tools   → out.tools(tools.all())
      │              └─ 遍历打印 name / [只读] / description
      │
      ├─ /exit /quit → repl.requestExit()               ★ 只立标志位
      │              └─ 主循环 break 后走正常收尾（try-with-resources 逆序关闭）
      │
      ├─ /skills  → out.skills(skills)                  名字/描述/来源/层级
      │
      ├─ /<技能名> → repl.queueSkill(skill)             技能注入下一条消息
      │              └─ pendingSkills 里排队，下轮 chat() 拼进消息前缀
      │
      └─ /config  → Repl.printConfig()
                     ├─ ConfigLoader.configFilePath()
                     ├─ provider.providerName()
                     └─ config 各字段（apiKey 已打码）
```

**为什么 `/context` 里的 `validate()` 有价值？**
上下文被破坏的症状是"模型突然变笨"，而不是报错。
有了这个体检，可以把**隐性问题显性化**。

---

## 六、退出与异常流程

### 6.1 正常退出

```
Ctrl+D  → EndOfFileException  ┐
/exit   → isExitCommand       ├─→ break 主循环
"quit"  → isExitCommand       ┘
                              │
                              ▼
                  saveSession("exit")
                    ├─ transcript.close("exit")
                    │    └─ 写一行 {"type":"end","reason":"exit","messages":N}
                    │       ★ 这一行是"上次正常结束"的唯一证据 ——
                    │         恢复时靠它区分"用户自己退出的"和"崩溃的"
                    └─ out.sessionSaved(file, messageCount)
                              │
                              ▼
                    out.info("再见！")
                              │
                              ▼
              try-with-resources 逆序关闭
                    ├─ Repl.close()
                    │    ├─ transcript.close("closed")   ← 兜底，幂等
                    │    └─ terminal.close()             恢复终端模式
                    └─ Provider.close() → httpClient.close() 释放连接池
```

**为什么要"兜底 + 幂等"两件事一起做？**

`saveSession` 在正常路径上已经关过一次了。但如果是**异常退出**
（比如 `agentLoop.run` 抛出未捕获的异常），那行代码根本不会执行，
会话文件就会缺一条 end 记录 —— 下次恢复时被当成"崩溃"。

所以 `Repl.close()`（try-with-resources 一定会调）里再关一次。
而这就要求 `Transcript.close()` 是**幂等**的，否则会写出两条 end 记录。

> **通用模式：清理动作放在 `finally` / `close` 里，并把清理本身做成幂等的。**
> 正常路径的显式清理负责"结果正确"（带上真实的原因），
> 兜底清理负责"不会漏"。

### 6.2 LLM 调用失败

```
OpenAiCompatibleProvider 抛 LlmException
  （网络故障 / 401 鉴权 / 429 限流 / 5xx）
        │
        ▼
Repl.chat 的 try-catch
  ├─ out.assistantEnd()          收尾（否则错误信息会接在流式内容后面）
  ├─ conversation.rollbackLastUser()
  │    └─ 只在最后一条确实是 user 时成功 —— 这是 Conversation 内部的防护
  │       （如果已经跑了几轮工具、产生了副作用，就不能回滚了）
  ├─ out.error(e.getMessage())   显示友好错误（describeError 已做人性化）
  └─ statusCode == 401 → 额外提示如何配置 API Key
```

### 6.3 工具执行失败

```
ReadFileTool 内部错误（文件不存在等）
  → return ToolResult.error("文件不存在：...")    ← 不抛异常
        │
        ▼
  作为 tool 消息回传模型
        │
        ▼
  模型看到错误，下一轮自己调整参数重试
```

**这是 Agent 自我纠错的关键路径。** 抛异常会中断循环，
返回错误则把处置权交给模型 —— 详见 [day04-tools.md](day04-tools.md)。

---

## 七、类的职责速查表

| 类 | 一句话职责 | 关键点 |
|---|---|---|
| `Main` | 组装依赖 + 启动 | 组合根，唯一知道所有类的地方 |
| `ConfigLoader` | 四层配置合并 | 常量在后；boolean 要判断"是否显式设置" |
| `AppConfig` | 不可变配置模型 | record + Builder；`maskedApiKey()` 防泄露 |
| `Repl` | 读输入、分发、展示 | 实现 `AgentListener`，不懂任何具体工具 |
| `Output` | 所有终端输出的唯一出口 | 有状态（流式的行首标记）；`NO_COLOR` 支持 |
| `Box` | 框线几何：宽度/折行/围框 | 纯函数无 I/O；CJK 全角=2 列、ANSI=0 列，保证中文卡片不撑歪 |
| `AgentLoop` | ReAct 循环 + 四条终止条件 | 项目核心；不依赖终端 |
| `AgentListener` | 事件回调接口 | 打破 `agent → cli` 的反向依赖 |
| `AgentResult` | 循环结束状态 | 四态枚举，不返回 boolean |
| `Conversation` | 消息历史的唯一持有者 | 充血模型；保证配对不变量；**唯一的写入口 `append`——落盘不可能漏** |
| `MessageSink` | 历史变化的出口（接口） | 打破 `agent → session` 的反向依赖；`clear`/`rollback`/`compact` 都是要通知的事件 |
| `ContextCompressor` | 压缩器接口 | 让"谁来写摘要"成为可注入的选择；实现约定**不抛异常** |
| `LlmCompressor` | 模型摘要（主力） | 读懂内容再写；**任何失败都降级到规则**，绝不往外抛 |
| `RuleBasedCompressor` | 规则摘要（兜底） | 纯字符串处理，不会失败；也是 `--compact=rule` 的实现 |
| `Compactor` | 压缩算法 | **切点必须对齐到 user 消息**；`plan()` 被两种压缩器共用 |
| `ToolOutputTrimmer` | 工具输出瘦身 | 大而旧的 tool 结果换成"可重新获取"的引用；**只换 content 不换 id**，配对天然安全 |
| `CompactResult` | 一次压缩的结果 | `summary == null` 但 `trimmedCount > 0` = "只瘦身没摘要" |
| `TokenEstimator` | 不调 API 估算 token | 只用于决策，绝不用于计费 |
| `ModelLimits` | 上下文窗口容量表 | 三级查找；认不出时保守取值 |
| `LlmProvider` | 服务商抽象接口 | 依赖倒置的关键；default 方法做接口演化 |
| `OpenAiCompatibleProvider` | 协议实现 | HTTP + SSE + 工具调用分片累积 |
| `ChatMessage` | 一条消息 | 四种形态；`content=null` 表示"没说话" |
| `ToolCall` | 模型的调用请求 | `arguments` 是**字符串**不是对象 |
| `ToolDefinition` | 工具说明书 | 每轮都要重发；description 最值钱 |
| `Tool` | 工具契约 | `isReadOnly()` 默认 false（安全侧）；**带参数的重载回答"这一次"** —— 默认委托给无参版本 |
| `ToolRegistry` | 注册 + 执行入口 | 承担查找/解析/异常兜底三件横切事 |
| `ToolResult` | 执行结果 | 失败返回 error 而非抛异常；**含全局输出上限 30K** |
| `JsonSchema` | 参数 Schema 构造器 | 链式 API；用 LinkedHashMap 保键顺序（prompt 缓存友好） |
| `Workspace` | 路径解析与边界判断 | `normalize` + `startsWith`；不依赖字符串前缀比较 |
| `FileSupport` | 文件读写基础设施 | 原子写 / 换行符归一化 / 编码自适应 / 惰性读取 |
| `ScanRules` | **共享遍历规则** | 三个搜索工具可见范围必须一致；忽略的是"路过"的目录，不是"指定"的根 |
| `ReadFileTool` | 读文件（带行号） | 惰性分页；行号是给模型定位用的 |
| `ListDirTool` | 列目录（树形） | 噪音目录**可见但不展开**——"知道它在那儿"和"翻遍它"是两件事 |
| `GlobTool` | 按文件名找 | `*` 不跨目录、`**` 跨；简单模式额外按文件名匹配以支持递归 |
| `GrepTool` | 按内容搜 | **用 `find()` 而非 `matches()`**——写错了不报错，只是永远搜不到 |
| `WriteFileTool` | 创建/整体覆盖 | 保持原文件换行符风格；明确警告"会完全覆盖" |
| `EditFileTool` | 精确替换 | **唯一性检查：多处匹配必须报错，不猜** |
| `MoveFileTool` | 移动/重命名 | **默认拒绝覆盖**；歧义检查要排在覆盖检查之前 |
| `BashTool` | 执行 shell 命令 | 合并双流防死锁 / 虚拟线程读流 / 进程树终止 / 环境变量清理 |
| `DefaultPermissionManager` | **权限决策** | 只读放行 / 会话级授权 / **失败方向倒向安全** / 运行期可切换（setMode，切换即清空会话授权） |
| `PermissionPrompter` | 询问用户的接口 | tool 层定义、cli 层实现，核心逻辑能脱离终端测试 |
| `Transcript` | 单个会话的 JSONL 日志 | **只追加**。半截的最后一行安静跳过，中间损坏必须报警 |
| `SessionStore` | 会话目录、列表、创建、恢复、删除 | 项目隔离 + slug 撞名校验；恢复时**先修剪再建文件**；`delete` 顺带删 `sub/<id>/`、id 穿越复用 `fileOf` 防御（Day 15） |
| `SessionMeta` | 文件首行的元数据 | 记模型/目录/版本/来源，**不记 system prompt**（恢复用当前的） |
| `SessionInfo` | 列表页的一行摘要 | `ended`（事实）与 `endedAt`（细节）分开，null 不能身兼二职 |
| `SystemPromptBuilder` | 提示词分层组装 | **顺序 = 稳定性递减**（缓存只认前缀）；工具清单动态取 |
| `SystemPrompt` | 组装结果 + 分层构成 | 带着"怎么拼出来的"——可观测性是优化的前提 |
| `ProjectInstructions` | CLAUDE.md 查找与加载 | **从工作目录一路向上找**；通用 → 具体；读不出来静默跳过 |
| `ToolRunner` | 工具执行调度 | **切连续段而不是按类型分组**——否则"读→写→读"会被打乱；回调只在调用线程上 |
| `SubAgentRunner` | 跑子 Agent 的接口 | 定义在 **tool** 包（调用方那侧），实现在 agent 包 —— 打断包级循环依赖 |
| `AgentSubAgentRunner` | 子 Agent 执行器 | **新 Conversation + 新 ToolRegistry**；共享权限管理器；未正常结束必须写进报告 |
| `SubAgentRecorder` | 子 Agent 记录的抽象 | 记录失败返回 null，子 Agent 照跑 —— 附加能力出问题就降级 |
| `SubAgentProgress` | 子 Agent 的进度出口 | **从第二轮起每轮报一次**；只给"还在动"的信号，不报细节 |
| `SessionSubAgentRecorder` | 记录的落地 | 写在 `sub/<父id>/` 下；**靠目录结构**把子记录排除在会话列表之外 |
| `SubAgentPrompt` | 子 Agent 的提示词 | 处境不同规则就不同：看不到历史（别猜）、不能提问（别等）、输出给模型看（别客套） |
| `TaskTool` | 派子 Agent | **只读与否看 `mode`**（`isReadOnly(args)`）；默认只读；**永远不给子 Agent 自己** |
| `Command` / `CommandRegistry`（Day 14） | 斜杠命令对象 / 注册表 | 对称 `Tool`/`ToolRegistry`；命令**无状态**，execute 时才拿 Repl；帮助自动生成 |
| `Skill` / `SkillStore`（Day 14） | 技能模型 / 两层仓库 | frontmatter 手写解析（不引 YAML 库）；**项目级覆盖用户级**；坏文件跳过 + 记录 |
| `SkillTool` | 按名加载技能正文 | 只读；description **动态列清单**（清单启动扫一次、按名排序 —— 缓存友好） |
| `HookEvent` / `HookContext` / `HookDecision`（Day 14） | 事件 / 上下文 / 三态裁决 | **allow / block / fault 分开**——"hook 说不行"和"hook 坏了"是两回事 |
| `Hook` / `CommandHook`（Day 14） | hook 接口 / 外部命令实现 | 配置驱动的扩展（受众是用户）；stdin JSON + 退出码 0/2 协议 |
| `HookRunner`（Day 14） | hook 调度台 | block 短路；**故障按事件语义裁定**（Pre 拦 / 其余放）；锁内串行执行 |
| `HookLoader`（Day 14） | hooks.json 装载 | 两层叠加（不是覆盖）；一条坏只跳过那条；永不生效的组合当场报 |
| `os.ShellSupport`（Day 14） | 起子进程的脏活 | BashTool 与 CommandHook 共用；**放 os 包防 tool↔hook 包环** |
| `os.Charsets`（Day 14） | 系统本地编码 | 文件兜底解码与子进程输出解码共用一份答案 |

---

## 八、一次完整请求的"数据变形"过程

以"读 pom.xml"为例，看数据在每一层长什么样：

```
① 用户输入（String）
   "读取 pom.xml，告诉我用了哪些依赖"

② Conversation 里（ChatMessage）
   ChatMessage{role=USER, content="读取 pom.xml...", toolCalls=[], toolCallId=null}

③ 发给服务端（JSON）
   {"model":"deepseek-chat",
    "messages":[{role:system,...},{role:user,...}],
    "tools":[{"type":"function","function":{"name":"read_file",...}}],
    "stream":true,"stream_options":{"include_usage":true}}

④ 服务端返回（SSE 文本流）
   data: {"choices":[{"delta":{"content":"I'll"}...}]}
   data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_01",...
                                               "function":{"name":"read_file","arguments":""}}]}}]}
   data: {"choices":[{"delta":{"tool_calls":[{"index":0,
                                               "function":{"arguments":"{\"pa"}}]}}]}
   ...（arguments 被切成多片）
   data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}
   data: {"choices":[],"usage":{...}}
   data: [DONE]

⑤ 解析后（ChatResponse）
   ChatResponse{
     content: "I'll read the pom.xml file...",
     toolCalls: [ToolCall{id="call_01", name="read_file",
                          arguments="{\"path\":\"pom.xml\"}"}],
     finishReason: "tool_calls"
   }

⑥ 工具参数（Map）
   {path=pom.xml}

⑦ 工具结果（ToolResult → String）
   "1\t<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n2\t<project ..."

⑧ 回传消息（ChatMessage）
   ChatMessage{role=TOOL, content="1\t<?xml...", toolCallId="call_01"}

⑨ 第 2 轮发给服务端的 JSON（多了一条 assistant 和一条 tool）
   {"messages":[
     {role:system,...},
     {role:user,...},
     {role:assistant, content:null, tool_calls:[{id:"call_01",...}]},   ← 原样保留
     {role:tool, tool_call_id:"call_01", content:"1\t<?xml..."}          ← 完整内容
   ], ...}

⑩ 最终回答（String）→ 显示给用户 + 存入历史
```

> **看懂这张图，就看懂了整个项目。**
> 每一步的"变形"都发生在明确的边界上：
> `llm` 层负责 ③④⑤（协议 ↔ 领域模型），
> `tool` 层负责 ⑥⑦（JSON 字符串 ↔ Map ↔ 结果），
> `agent` 层负责 ⑧⑨（历史编排）。

### 8.1 写文件的变形链（Day 6 起）

以"把 demo.txt 里的 alpha 改成 omega"为例 —— 这是一条**会改变磁盘状态**的链路：

```
① 用户输入（String）
   "把 demo.txt 里的 alpha 改成 omega"

② 第 1 轮：模型请求查看
   toolCalls=[ToolCall{name="read_file", arguments="{\"path\":\"demo.txt\"}"}]

③ 工具参数（Map）          【tool 层解析 JSON 字符串】
   {path=demo.txt}

④ 工作空间解析（Workspace） 【路径问题用路径 API 解决】
   workspace.resolve("demo.txt") → F:\...\demo.txt（归一化后的绝对路径）
   workspace.isOutside(...) → false

⑤ 工具结果（ToolResult → String）
   "1\talpha\n2\tbeta\n"      ← 行号是给模型定位用的

⑥ 第 2 轮：模型请求修改
   toolCalls=[ToolCall{name="edit_file",
             arguments="{\"path\":\"demo.txt\",\"old_string\":\"alpha\",\"new_string\":\"omega\"}"}]
   ← 注意【没有】把 "1\t" 行号一起复制进来（描述里的提醒生效了）

⑦ 编辑执行（EditFileTool）—— 项目的"防呆"集中地
   ├─ 读文件（FileSupport.readText：UTF-8 优先，失败回退系统本地编码）
   ├─ 探测换行符 → "\n"
   ├─ 归一化后查找 "alpha" → 恰好 1 处 ✅（多于 1 处会直接报错，不猜）
   ├─ 替换 → "omega\nbeta\n"
   ├─ 还原换行符风格
   └─ writeAtomically（临时文件 + ATOMIC_MOVE）

⑧ 工具结果
   "已修改 demo.txt（1 行 → 1 行）\n文件现在共 2 行。"

⑨ 第 3 轮：模型确认完成
```

**对比 ③④⑤ 和 ⑥⑦⑧ 两段，能看出三层各管什么**：

| 层 | 职责 | 不知道什么 |
|---|---|---|
| `llm` | 把模型意图翻译成结构化的 `ToolCall` | 不知道文件系统 |
| `tool` | 把意图变成对真实文件的读写 | 不知道对话历史 |
| `agent` | 把结果编排进历史，让模型看见 | 不知道工具内部怎么实现 |

### 8.2 落到磁盘的形态（Day 10 起）

同一条消息，在**发给模型**和**写进文件**时长得**不一样** ——
这是刻意设计的：

```
② 内存里（ChatMessage）
   ChatMessage{role=ASSISTANT, content=null,
               toolCalls=[ToolCall{id="call_01", name="read_file",
                                   arguments="{\"path\":\"pom.xml\"}"}]}

③ 发给服务端（API 协议格式 —— 工具调用【嵌套】在 function 里）
   {"role":"assistant","content":null,
    "tool_calls":[{"id":"call_01","type":"function",
                   "function":{"name":"read_file","arguments":"{\"path\":\"pom.xml\"}"}}]}

④ 写进 transcript（存储格式 —— 全部【扁平】）
   {"type":"message","ts":"2026-09-22T11:17:04.552+08:00",
    "message":{"role":"assistant",
               "toolCalls":[{"id":"call_01","name":"read_file",
                             "arguments":"{\"path\":\"pom.xml\"}"}]}}
```

**为什么不直接复用 ③ 的格式？** 因为 `ToolCall` 上的 Jackson 注解是
一套**单向映射**：`@JsonProperty("function")` 把它拼成协议要求的嵌套结构，
但服务端（以及我们）都没法从这个结构反序列化回扁平的
`ToolCall(id, name, arguments)` —— 发得出去，读不回来。

改 `ToolCall` 的注解当然可以做到双向，但那是**每天都要发给服务端**的数据结构，
为存储需求去动它，风险和收益完全不成比例（Day 4 的 `"empty":false` 就是前车之鉴）。

所以存储格式自己定义。多写几十行，换来三件事：

| 收益 | 说明 |
|---|---|
| 协议格式零风险 | 存储的改动永远影响不到发给模型的内容 |
| 存储更省 | 不存 `"type":"function"` 这种协议冗余 |
| 换厂商不用重写历史 | Anthropic 的 tool 结构（`tool_use` / `tool_result`）是另一套。存储若跟着协议走，加支持的那天所有旧会话文件都会变成废数据 |

> **一句话**：**协议格式面向"这一次请求"，存储格式面向"长期可读"。**
> 两者的约束不同（一个跟着服务端变，一个跟着自己变），
> 表面上的"复用"实际是把两个独立的演进方向绑死在一起。

### 8.3 上下文压缩的形态（Day 11 起）

**压缩分三层执行，顺序有讲究：**

```
① 工具输出瘦身（ToolOutputTrimmer）
     大而旧的 tool 结果 → "可重新获取"的引用
     不丢消息、不换 id → 配对天然安全，零风险
     实测：26K → 7K，历史一条没丢

② 算切点（Compactor.plan）
     对齐到 user 消息 → 保证不切断 tool 配对
     ★ 规则版和模型版共用这一份实现

③ 生成摘要
     模型优先（质量高）→ 失败降级到规则（不会失败）
```

**顺序不能颠倒**：必须先瘦身再算切点 ——
因为瘦身会让各条消息的体积大幅变化，按瘦身前的大小去算保留区，
会白白多压掉一堆本来放得下的对话内容。

一次真实的摘要压缩（实测数据）：

```
压缩前（~26K token / 101 条消息）
  [0]   system     你是……
  [1]   user       第 1 个问题：……
  [2]   assistant  第 1 个回答：……
  ……
  [100] assistant  第 50 个回答：……

                        ↓  compact

压缩后（~20K token / 75 条消息）
  [0]   system     你是……
                   ─────────────────────────────────
                   [会话摘要 · 以下内容是程序生成的，不是原文]
                   本次会话较早的部分（共 26 条消息）已被压缩，只保留要点：
                   - 用户：第 1 个问题：……
                   - 我：第 1 个回答：……
                   ……
  [1]   user       第 14 个问题：……        ← 保留区从这里开始
  ……
```

**三个必须理解的点：**

| 点 | 为什么 |
|---|---|
| **摘要进 system，不是插一条消息** | 插消息要么用 user（会和保留区开头的 user 连成两条）、要么用 assistant（凭空冒出一句"我说过的话"）。而 system 本来就是"程序设定"，摘要恰好是同一类东西 —— **它是背景，不是对话** |
| **切点对齐到 user** | 因为"请求 → 结果"之间**绝不会夹着 user 消息**，所以以 user 为界，一刀切下去不会切断任何一对 tool 配对。<b>这是整个压缩里最容易写错、且错了最难查的地方</b> ——服务端会直接拒绝请求，而症状和压缩这个动作在时间上离得很远 |
| **原文仍然在文件里** | 压缩只改内存，transcript 是只追加的 —— 被压掉的消息一行都没少，只是多了一条 `{"type":"compact","summary":"...","dropped":26}` 记录。**压缩是有损的，但损失是可追溯的** |

**压缩记录的重放规则**很直白：**从当前收集到的消息头部丢掉 N 条**。

```jsonl
{"type":"compact","ts":"...","summary":"...","dropped":26}
```

`dropped` 这个数字是必须的 —— 因为压缩是"丢掉早期的、保留最近的"，
而文件里**两批消息都还在**（只追加，一行不删）。光有摘要没有条数，重放时就不知道该丢多少。

> **这也是 Day 10 预留"未知记录类型跳过"那套机制的回报**：
> 加一种新事件类型，对旧会话文件零影响 —— 旧版本读新文件会跳过它并提示，
> 而不是整份读不出来。

### 8.4 并发的形态（Day 13 起）

**一次请求里的多个工具调用，先分批再执行：**

```
模型返回 6 个调用：
  read_file(a)  read_file(b)  read_file(c)  write_file(d)  read_file(e)  grep(f)

切法：连续的只读段各自成批，写操作单独成批
  ┌────────────── 批 1 ──────────────┐   ┌─ 批 2 ─┐   ┌──── 批 3 ────┐
  │ read a │ read b │ read c          │   │ write d │   │ read e │ grep f │
  └── 并发（虚拟线程 + 信号量=4）──────┘   └── 串行 ─┘   └──── 并发 ────┘
                    │                          │                    │
                    └────────── 批与批之间串行 ──┴────────────────────┘

结果收集：按【请求顺序】get，而不是谁先完成谁先出
回调时机：批开始前统一报 onToolCall，批结束后按序报 onToolResult
          —— 全部发生在调用线程上，Output 那个有状态的写者不需要加锁
```

**为什么切"连续段"而不是"按类型分成两堆"？**

```
模型请求：读 A → 写 A → 读 A
按类型分：读 A、读 A（并发）→ 写 A       ← 第二次读看到的还是旧内容 ❌
切连续段：(读 A) → (写 A) → (读 A)       ← 顺序完全保留 ✅
```

> 这个错误**不会报任何异常**，只是结果悄悄不对 ——
> 而 Agent 的后续推理会建立在这个错误的结果上。

### 8.5 子 Agent 的形态（Day 13 起）

一次 `task` 调用在系统里发生了什么：

```
主 Agent 的上下文                    子 Agent 的上下文（全新的）
┌──────────────────────────┐        ┌──────────────────────────┐
│ system（主提示词）         │        │ system（SubAgentPrompt）  │
│ user  "查一下错误处理"      │        │ user  ← 主 Agent 写的 prompt│
│ assistant tool_calls:[task]│        │ assistant tool_calls:[grep]│
│                           │        │ tool  ← grep 的结果        │
│                           │        │ assistant tool_calls:[read]│
│                           │        │ tool                       │
│                           │        │ ...（5 轮、11 次工具调用）   │
│ tool  ← 只回这一段 ────────┼────────│ assistant "结论：……"       │
│ assistant "根据子 Agent……" │        └──────────────────────────┘
└──────────────────────────┘                    │
     主上下文只涨了 ~1K                ┌────────┴─────────┐
                                       ▼                  ▼
                              sub/<父id>/1.xxx.jsonl    丢弃
                              （完整过程的旁路记录）
```

**隔离的三样、共享的三样：**

| 隔离 | 为什么 | 共享 | 为什么 |
|---|---|---|---|
| `Conversation` | 这正是子 Agent 存在的理由：把探索挡在主线之外 | 权限管理器 | 隔离它，子 Agent 就成了绕过审批的后门 |
| `ToolRegistry` | 新表里没有 `task` → **递归成为结构上不可能的事** | 压缩器 | 子 Agent 一样会撞上窗口 |
| `MessageSink` | 子 Agent 的消息进主记录会破坏 tool 配对 | 模型与窗口 | 避免"为什么子 Agent 变笨了"变成一个要排查的问题 |

> **注意最后一行。** 想让一个 Agent 少做某件事，不要靠提示词去劝 ——
> **从它的工具表里拿掉那个工具**。模型看不到 `task`，就不会去调它。
> 这是 Day 4 那句"Agent 的能力边界就是这个接口的实现类集合"的直接应用。

### 8.6 hook 的形态（Day 14 起）

一次工具调用前后，hook 看到的数据：

```
PreToolUse（进 stdin 的 JSON）
  {"event":"PreToolUse","toolName":"write_file",
   "arguments":{"path":"a.txt","content":"..."}}

  ← 退出码 0：放行（stdout = 给用户看的附注）
  ← 退出码 2：拦截（stderr = 拦截原因，回传模型）
  ← 其他/超时/起不来：fault → 按事件裁定（Pre 拦 / Post 放）

PostToolUse（工具跑完后）
  {"event":"PostToolUse","toolName":"write_file",
   "arguments":{...},"toolResult":"成功写入 3 行"}

  ← 拦截时原因【追加】进 ToolResult（不改写成败）
```

**数据只进不出"半个"**：stdin 一行 JSON 是唯一的输入通道，
裁决只从退出码和两条流出来 —— 没有第三条路（临时文件、环境变量传结果）。

### 8.7 技能的形态（Day 14 起）

```
.clicoding/skills/commit-style.md        ← 磁盘上的数据（Markdown）
  ┌─────────────────────────┐
  │ ---                     │
  │ name: commit-style      │  ← frontmatter：给程序（命令名、一行描述）
  │ description: 写提交信息时用│
  │ ---                     │
  │ 提交信息格式是 ……         │  ← 正文：给模型（触发时才进上下文）
  └─────────────────────────┘

人触发 /commit-style
  → pendingSkills 排队
  → 下一条用户消息变成：
    【技能指南 · commit-style】
    提交信息格式是 ……
    ————————
    帮我提交今天的改动            ← composeMessage 的拼接

模型触发 skill{name="commit-style"}
  → ToolResult.ok(正文)          ← 原样返回，模型自己决定怎么用
```

**常驻成本只有 name + description**，正文按需加载 —— 和 8.3 的压缩
是同一个问题的两面：**别让用不着的文本进上下文**。

---

## 九、面试怎么讲这个项目

**30 秒版本**：

> 我用 Java 21 从零实现了一个终端里的 Coding Agent，对标 Claude Code。
> 核心是 Agent Loop：调用模型 → 模型请求工具 → 执行 → **把结果喂回模型** → 循环，
> 直到模型给出最终回答。
> 目前实现了 10 个工具：文件读/写/编辑/移动、列目录、按名查找、按内容搜索、
> 执行 shell 命令、派子 Agent、按需加载技能。
> 所有有副作用的操作都要经过权限审批（ask / auto / read-only 三种模式）。
> 架构上是单向依赖链 `Main → cli → agent → llm/tool`，
> LLM 和工具都抽象成接口，所以核心逻辑能脱离网络和终端做单元测试。
> 扩展性上有三件事：斜杠命令是对象（加命令=注册一行）、
> hook 是用户配置的外部命令（工具前后可拦截/增强）、
> 技能是 Markdown 文件（丢进目录就多一个能力包）。

**2 分钟版本**——按这条线讲：

1. **入口**：`Main` 是组合根，只做依赖组装，业务逻辑一行没有
2. **配置**：四层合并（默认值 < 配置文件 < 环境变量 < 命令行），12-Factor 思路
3. **协议层**：`LlmProvider` 接口 + OpenAI 兼容实现，适配器模式 + 依赖倒置
4. **流式**：`BodyHandlers.ofInputStream()` 而非 `ofString()`，手写 SSE 解析
5. **工具系统**：`Tool` 契约 + 注册表，工具描述是提示词工程，失败返回 error 而非抛异常
6. **文件写入**：原子写（临时文件 + `ATOMIC_MOVE`）；编辑用**唯一性检查**防呆
7. **命令执行**：合并双流 + 虚拟线程读流（防死锁）、超时杀整棵进程树、清理敏感环境变量
8. **Agent 循环**：ReAct 模式，四条终止条件（正常完成 / 轮数上限 / 重复检测 / 上下文耗尽）
9. **会话状态**：`Conversation` 是充血模型，自己保证消息配对不变量
10. **子 Agent 与并发**：只读工具并发（虚拟线程 + 切连续段），子 Agent 上下文隔离
11. **可扩展性**（Day 14）：命令对象化 / hook 配置驱动（三态裁决 + 失败方向）/ 技能按需加载

**最容易被追问的四个点**（准备好细节）：

| 追问 | 你的答案抓手 |
|---|---|
| "你怎么处理流式下的工具调用？" | 分片按 `index` 分组累积，`id`/`name` 只在首片，`arguments` 要拼接；用 TreeMap 固定顺序 |
| "Agent 死循环怎么办？" | 连续 3 次「工具名+参数」完全一致就中断；检测要在**写入历史之前**，否则残留无结果的 tool_calls |
| "模型读了真实文件，说的就都对吗？" | **不是**。实测发现它会编造"动机归因"（问"为什么"时答案不在数据里）。要区分逻辑推论和动机归因 |
| "Agent 改文件改错了怎么办？" | 改之前就防：`edit_file` 要求原文**唯一匹配**，多于一处的直接报错而不是猜一处改；写入用原子写，只有"全成功"和"没变"两种状态 |
| "hook 崩了你拦还是放？"（Day 14） | 看事件语义：`PreToolUse` 是把关人，故障 fail-closed（关卡坏了≠关卡撤了）；`PostToolUse` 是通知，故障 fail-open。`HookDecision` 三态区分"说不行"和"坏了" |
