# CliCoding 项目计划书

> 一个用 Java 从零实现的 CLI Coding Agent（对标 Claude Code）
> 目标：15 天完成主体，边写边学，产出可讲给面试官的项目 + 一套复习笔记

---

## 一、项目定位

CliCoding 是一个运行在终端里的**编程智能体（Coding Agent）**。用户用自然语言描述需求，
它通过调用工具（读写文件、执行命令、搜索代码）自主完成编程任务。

它不是一个"聊天机器人"，核心区别在于 **Agent Loop（智能体循环）**：

```
用户输入 → 组装上下文 → 调用 LLM → 模型返回工具调用请求
              ↑                              ↓
              └──── 执行工具，把结果喂回 ─────┘
                        （循环直到模型不再请求工具）
```

## 二、技术选型与理由

| 技术点 | 选型 | 理由（面试可讲） |
|---|---|---|
| 语言 | Java 21 | record / sealed interface / switch 模式匹配 / 虚拟线程 |
| 构建 | Maven | 生态标准 |
| HTTP | JDK 原生 `java.net.http.HttpClient` | 零依赖；支持 HTTP/2、异步、SSE 流式读取 |
| JSON | Jackson | 生态标准，树模型 + 数据绑定 |
| 终端 | JLine3 | 行编辑、命令历史、Tab 补全、ANSI 色彩 |
| LLM 协议 | OpenAI 兼容（DeepSeek/Kimi/通义等） | 国内直连；通过 Provider 抽象层可切换任意厂商 |
| 日志 | 自研轻量 Output | 避免依赖膨胀，同时讲清楚"为什么要日志分级" |

**关键架构决策：Provider 抽象层。**
`LlmProvider` 接口 + `OpenAiCompatibleProvider` 实现 = 适配器模式（Adapter Pattern）。
新增 Anthropic 支持只需写一个新实现类，核心 Agent 逻辑零改动 → 这也是依赖倒置原则（DIP）的实践。

## 三、包结构规划

```
com.clicoding
├── Main.java                    程序入口
├── cli/                         终端交互层
│   ├── Repl.java                交互式主循环
│   └── Output.java              统一输出（颜色/格式化）
├── config/                      配置管理
│   ├── AppConfig.java           配置数据模型
│   └── ConfigLoader.java        多来源配置加载
├── llm/                         LLM 抽象层
│   ├── LlmProvider.java         接口（依赖倒置的关键）
│   ├── ChatMessage.java         消息模型
│   ├── ChatRequest.java         请求模型
│   ├── ChatResponse.java        响应模型
│   ├── StreamCallback.java      流式回调
│   └── openai/                  OpenAI 兼容协议实现
│       └── OpenAiCompatibleProvider.java
├── agent/                       ★ 核心：智能体循环
│   ├── AgentLoop.java           ReAct 循环
│   ├── Conversation.java        会话状态
│   ├── ContextBuilder.java      上下文组装
│   └── Compactor.java           上下文压缩
├── tool/                        工具系统
│   ├── Tool.java                工具接口
│   ├── ToolRegistry.java        工具注册中心
│   ├── ToolResult.java          执行结果
│   ├── PermissionManager.java   权限审批
│   └── impl/                    具体工具
│       ├── ReadFileTool.java
│       ├── WriteFileTool.java
│       ├── EditFileTool.java
│       ├── BashTool.java
│       ├── GlobTool.java
│       └── GrepTool.java
├── session/                     会话持久化
│   ├── Transcript.java          JSONL 记录
│   └── SessionStore.java        会话存储
└── prompt/                      提示词工程
    └── SystemPromptBuilder.java
```

## 四、15 天进度表

### 第一阶段：地基（Day 1-3）—— 让程序能"说话"

| Day | 主题 | 产出 | 面试考点 |
|---|---|---|---|
| **1** | 骨架 + 配置 + 首次真实对话 | pom、Config、LlmProvider、OpenAI 实现、REPL | 项目分层、适配器模式、配置优先级、HttpClient |
| **2** | SSE 流式输出 | 流式解析、打字机效果 | SSE 协议、流式 vs 轮询、背压、IO 阻塞 |
| **3** | 消息模型与多轮对话 | Role/Message、历史管理、Token 估算 | 无状态协议、上下文窗口、Token 计费 |

### 第二阶段：工具系统（Day 4-8）—— 让程序能"动手"

| Day | 主题 | 产出 | 面试考点 |
|---|---|---|---|
| **4** | 工具抽象 + JSON Schema | Tool 接口、ToolRegistry、Schema 生成 | 函数调用原理、JSON Schema、为什么不用反射 |
| **5** | ★ Agent 循环（里程碑） | ReAct 循环、工具调用编排 | **Agent 核心原理、ReAct 论文、循环终止条件** |
| **6** | 文件工具 | read/write/edit | 文件 IO、NIO、原子写、diff 算法 |
| **7** | Bash 工具 | 进程管理、超时、输出截断 | ProcessBuilder、虚拟线程、超时控制、命令注入 |
| **8** | 搜索工具 + 工具生态 | list_dir / glob / grep / move_file | 目录遍历、glob 语义、正则引擎、工具设计权衡 |

### 第三阶段：工程化（Day 9-12）—— 让它"能用"

| Day | 主题 | 产出 | 面试考点 |
|---|---|---|---|
| **9** | 权限系统 | 审批模式、危险操作拦截 | 最小权限原则、安全设计、命令注入防御 |
| **10** | 会话持久化 | JSONL transcript、--resume | 追加写、崩溃恢复、序列化 |
| **11** | 上下文压缩 | 模型摘要 + 工具瘦身 + 降级链 | **上下文工程、有损压缩、局部性原理** |
| **12** | 系统提示词工程 | CLAUDE.md 加载、提示组装 | 提示词工程、分层配置、缓存友好性 |

### 第四阶段：进阶与收尾（Day 13-15）

| Day | 主题 | 产出 | 面试考点 |
|---|---|---|---|
| **13** | 子 Agent 与并行工具 | Task 工具、分批并发、旁路记录 | **虚拟线程、上下文隔离、结构性防御、审批责任下沉** |
| **14** | 斜杠命令 + Hook + Skill | 命令对象化、hooks.json、技能 Markdown | **命令模式、失败方向（fail-closed/open）、三态裁决、按需加载** |
| **15** | 测试 + 打包 + 复盘 | 单测、shade 打包、README、面试题汇总 | 测试策略、项目讲述技巧 |

## 五、每日交付物（固定约定）

每天结束时我会给你：

1. **代码**：可直接运行的增量实现（每天控制在 2-3 小时消化量）
2. **讲解**：今天做了什么、每个文件干什么、为什么这么设计
3. **笔记**：`docs/dayNN-<主题>.md`
   - 今日知识点（原理级，不是 API 手册）
   - 面试问答（Q&A 形式，可直接背诵）
   - 设计决策与权衡（为什么选 A 不选 B）

## 六、里程碑验收标准

| 里程碑 | 验收方式 |
|---|---|
| M1（Day 3） | 能和模型连续对话，回复流式打印 |
| M2（Day 5） | 说"读一下 pom.xml 并告诉我用了哪些依赖"，模型自主调用工具完成 |
| M3（Day 8） | 说"找出项目里所有 TODO 并总结"，模型组合使用 grep + read 完成 |
| M4（Day 12） | 能中断、能恢复会话，长对话不爆上下文（✅ 达成） |
| M5（Day 15） | `mvn package` 出一个可执行 jar，别人能直接跑（✅ 达成） |

## 七、运行方式（贯穿全程）

**第一步：配置 API Key（二选一）**

```bash
# 方式一：环境变量（推荐，密钥不会落盘）
export CLICODING_API_KEY=sk-xxxx

# 方式二：配置文件 ~/.clicoding/config.json
```

**第二步：运行**

```cmd
run.cmd            :: Windows cmd/PowerShell —— 自动切 UTF-8 代码页后启动
```

```bash
./run.sh           # Git Bash / macOS / Linux
```

> **⚠️ Windows 用户注意**
> 不要在 cmd.exe 里直接跑 `mvn -q exec:java`，中文会乱码。
> 原因是 `mvn exec:java` 在 Maven 的 JVM 内执行，输出 UTF-8，
> 而 cmd 默认 GBK(936) 代码页，两者不匹配。
> 用 `run.cmd`，或先执行 `chcp 65001`，或改用 VSCode 集成终端。
> 详细原理见 [day01-bootstrap.md](day01-bootstrap.md#六windows-中文乱码排查重点案例)。

**手动方式（等价于 run.cmd 做的事）**

```bash
mvn -q compile
mvn -q exec:java
```

---

---

## 八、进度追踪

| Day | 主题 | 状态 | 笔记 |
|---|---|---|---|
| 1 | 项目骨架与首次对话 | ✅ 完成 | [day01-bootstrap.md](day01-bootstrap.md) |
| 2 | SSE 流式输出 | ✅ 完成 | [day02-streaming.md](day02-streaming.md) |
| 3 | 会话状态封装与 Token 估算 | ✅ 完成 | [day03-conversation.md](day03-conversation.md) |
| 4 | 工具抽象与函数调用协议 | ✅ 完成 | [day04-tools.md](day04-tools.md) |
| 5 | ★ Agent 循环（里程碑 M2 ✅） | ✅ 完成 | [day05-agent-loop.md](day05-agent-loop.md) |
| 6 | 文件工具 read/write/edit | ✅ 完成 | [day06-file-tools.md](day06-file-tools.md) |
| 7 | Bash 工具（进程管理/超时/限流） | ✅ 完成 | [day07-bash.md](day07-bash.md) |
| 8 | 搜索工具 + 工具生态（里程碑 M3 ✅） | ✅ 完成 | [day08-search-tools.md](day08-search-tools.md) |
| 9 | 权限系统（审批模式 / 危险拦截） | ✅ 完成 | [day09-permissions.md](day09-permissions.md) |
| 10 | 会话持久化（JSONL / 崩溃恢复 / --resume） | ✅ 完成 | [day10-sessions.md](day10-sessions.md) |
| 11 | 上下文压缩（模型摘要 / 工具瘦身 / 降级链） | ✅ 完成 | [day11-compaction.md](day11-compaction.md) |
| 12 | 系统提示词工程（CLAUDE.md / 分层组装 / 缓存友好） | ✅ 完成 | [day12-system-prompt.md](day12-system-prompt.md) |
| 13 | 子 Agent 与并行工具（只读并发 / 上下文隔离 / 旁路记录） | ✅ 完成 | [day13-subagent-parallel.md](day13-subagent-parallel.md) |
| 14 | 斜杠命令 + Hook + Skill（命令模式 / 配置驱动 / 按需加载） | ✅ 完成 | [day14-commands-hooks-skills.md](day14-commands-hooks-skills.md) |
| 15 | 测试 + 打包 + 复盘 | ✅ 完成 | [day15-testing-packaging.md](day15-testing-packaging.md) |

**当前进度：15 / 15 收官 ✅** —— M1–M5 全部达成，`mvn package` 可直接 `java -jar` 运行。

> 从 Day 9 到 Day 15，程序从"能干活"一路走到"能交付"：
>
> ```
> Day 9   权限系统    —— 破坏性操作要先问过用户
> Day 10  会话持久化  —— 关掉终端还能接着干
> Day 11  上下文压缩  —— 长对话不会撑爆
> Day 12  提示词工程  —— 项目知识不用每次口头交代
> Day 13  子 Agent    —— 探索过程不再污染主线，且只读操作能同时跑
> Day 14  可扩展性    —— 加命令=注册一行，挂动作=改配置，加能力=丢文件
> Day 15  收尾交付    —— 会话可清理、jar 可直跑、测试策略与面试材料齐备
> ```
>
> 面试前看 [INTERVIEW.md](INTERVIEW.md)；想复盘每个决定，看 15 篇 day 笔记。
