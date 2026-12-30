# CliCoding

一个用 **Java 21 从零实现**的终端编程智能体（Coding Agent），对标 Claude Code 的核心能力。
目标不是"再做一个聊天框"，而是把 **Agent Loop、工具调用、权限、会话、上下文工程** 这一整套机制
亲手写一遍 —— 每一行都能讲清楚**为什么这么做**。

## 能力清单

| 类别 | 能力 |
|---|---|
| 核心循环 | ReAct 循环（用户 → 上下文 → LLM → 工具 → 回喂 → 直到模型不再要工具） |
| 内置工具（默认 14） | 文件与搜索、Shell、skill、task、历史输出检索，以及 `search_memory` / `save_memory`；关闭记忆时保留原 12 个 |
| 权限系统 | ask / auto / read-only 三模式；只读免审、写操作逐次确认；**路径越界单独把关**；失败方向倒向安全 |
| 命令沙箱 | 普通 Shell、工作流命令步骤和命令验收共用 Docker 后端，保留审批和超时，禁网且只共享工作区 |
| 会话持久化 | JSONL transcript、崩溃恢复、`/sessions` 列表、`/resume`、`--no-session`、`/sessions --clean` |
| 上下文工程 | 完整请求预算估算、输出瘦身、摘要降级、工具调用配对保护、历史快照按需检索 |
| 长时记忆 | 项目级跨对话知识库、中英文检索、预算内自动参考、修订冲突检查、更新与遗忘、--no-memory |
| 评测与追踪 | 20 类冒烟任务、3 个长日志修复用例、快照开关对照、独立验收、scripted / live、主子任务追踪和 `/trace` 统计 |
| Plan 与工作流 | 只读规划、依赖校验、审阅后执行、每步独立验收、一次修正、JSONL 状态保存与显式恢复重试 |
| 工作流整合 | 角色与技能绑定、独立子任务预算、生命周期 Hook、命令步骤、参数化模板、工作流级离线/live 评测入口 |
| MCP | 显式配置本地 stdio Server，支持 2025-06-18 的工具接入子集，复用权限、追踪与快照 |
| 提示词 | 系统提示词分层组装（稳定性递减、缓存友好）、CLAUDE.md 项目指令向上查找 |
| 子 Agent | `task` 工具、独立上下文、只读并发分批、旁路记录 `sub/<父id>/` |
| 可扩展性 | 斜杠命令对象化、Hook（外部命令 + 三态裁决）、Skill（Markdown 技能按需加载） |
| 终端体验 | SSE 流式输出、JLine 行编辑/历史/补全、ANSI 色彩、Windows 中文编码适配 |

## 快速开始

### 1. 配置 API Key（二选一）

```bash
# 方式一：环境变量（推荐，密钥不落盘）
export CLICODING_API_KEY=sk-xxxx

# 方式二：配置文件 ~/.clicoding/config.json
# { "apiKey": "sk-xxxx", "baseUrl": "https://api.deepseek.com/v1", "model": "deepseek-chat" }
```

兼容 OpenAI 兼容协议（DeepSeek / Kimi / 通义等），用 `--base-url` / `--model` 切换。

### 2. 运行

```cmd
run.cmd            :: Windows cmd / PowerShell（自动切 UTF-8 代码页）
```

```bash
./run.sh           # Git Bash / macOS / Linux
```

脚本优先跑已打包的 fat jar（`mvn package` 之后），没有 jar 时先打包，再将原参数传给 jar。

也可以直接：

```bash
mvn package
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar target/clicoding.jar
```

> **Windows 注意**：不要在 cmd 里裸跑 `mvn exec:java` —— Maven JVM 输出 UTF-8，
> 而 cmd 默认 GBK(936)，中文会乱码。用 `run.cmd`，或先 `chcp 65001`。
> 原理见 [day01-bootstrap.md](docs/day01-bootstrap.md)。

### 命令沙箱

启动本机 Docker Linux 引擎后，先准备默认镜像，再运行 CliCoding。

```bash
docker pull eclipse-temurin:21-jdk
```

交互 CLI 默认使用 `--sandbox=docker`。Windows 使用 Docker Desktop 的 Linux 引擎，Linux/macOS 使用 `/var/run/docker.sock`。Docker Engine 需支持 `bind-recursive=disabled`（25.0 起）。命令在容器内的 `/workspace` 用 `/bin/sh` 执行，挂载的是本次命令的独立工作区副本。容器禁网，本地镜像由用户提前准备，超时和取消都会尝试强制删除该次容器。

命令执行前保存完整文件快照，包含未提交文件和 Git 元数据。退出码为 0 才把副本中的改动应用到原工作区，非零退出、超时和取消会保留原文件。应用前检查原工作区是否被其他编辑器修改，冲突时停止合并并保留副本。每条命令有独立快照，验收失败会丢弃该验收命令的改动。

启动时持有当前项目的跨进程锁，清理精确挂载该项目或其快照副本的遗留沙箱容器。进程在命令执行期间被强制结束时，原工作区保持原状；在合并途中中断时，下次启动回滚到合并前版本。恢复时遇到后续编辑冲突会停止启动并报告快照路径。Docker 不可用或恢复失败时也会停止启动。

成功命令的输出包含快照 ID。手动回滚使用 `java -jar target/clicoding.jar --rollback=<ID>`，回滚前检查当前文件是否存在后续修改。该命令无需 API Key。历史快照和失败副本保存在 `~/.clicoding/snapshots/<项目摘要>/`，位于挂载范围之外。可在操作前备份或归档该目录。

首版单份工作区上限 512 MiB、50000 个条目，历史目录达到 2 GiB 后停止创建新快照。符号链接和特殊文件、同一路径的文件与目录互换会阻止执行或合并。快照与合并会增加磁盘和时间开销。基线检查与逐文件应用之间仍有短暂竞态，应用变更时应暂停编辑同一项目。显式 `--sandbox=host` 继续采用宿主机执行方式。

用 `--sandbox-image=IMAGE` 选用其他已安装的 Linux 镜像，镜像需提供 `/bin/sh` 且不能声明额外的 `VOLUME`。默认镜像提供 JDK 21。需要 Maven 等依赖时，在镜像里提前准备工具和离线依赖。需要执行原生 Windows 命令时，可以显式使用 `--sandbox=host`。引擎或镜像不可用时，命令会报错。

文件工具和文件验收直接访问工作区，Hook、MCP 和独立评测有各自的宿主机进程入口。

### 3. 三十秒上手

```
> 读一下 pom.xml，告诉我用了哪些依赖
> 把 README 里所有"测试"出现的地方找出来
> /help
> /sessions
```

常用斜杠命令：`/help` `/context` `/compact` `/tools` `/permissions` `/config`
`/sessions` `/resume` `/skills` `/trace` `/plan` `/execute` `/workflow` `/memory`（每个技能还有一条同名命令）。

长任务可先 `/plan <任务>`，审阅步骤与验收命令后 `/execute`。也可 `/plan import examples/workflow-plan.json` 试用两步示例。进度与失败原因通过 `/workflow status` 查看，重启后 `/workflow resume <ID>`，检查修改后 `/workflow retry <步骤ID>` 再继续。详见 [Plan 与工作流](docs/PLAN-WORKFLOW.md)。

默认普通任务及工作流每次步骤尝试最多 30 轮，规划调查最多 20 轮（含最后一轮无工具总结）。大型调查可启动 `.\run.cmd --max-rounds=60 --plan-max-rounds=40`，使用 `/config` 查看实际预算。也可在配置文件设置 `maxRounds`、`planMaxRounds`，或设置环境变量 `CLICODING_MAX_ROUNDS`、`CLICODING_PLAN_MAX_ROUNDS`。一轮是一次 Agent 模型请求，可包含多个工具调用。只想问代码实现时可直接普通输入；`/plan` 用于生成待执行计划。

离线验证和 MCP 演示：

```powershell
.\run.cmd eval --suite=evals/smoke.json --repeats=3
.\run.cmd eval --suite=evals/long-log.json --compare=artifacts --repeats=3
.\run.cmd --mcp-config=examples/mcp.json
```

评测默认 scripted，不调用模型；真实模型试验需显式 `--live`。使用、报告与支持边界见 [Agent 工程扩展](docs/AGENT-ENGINEERING.md)。

## 架构一览

```
Main（组合根）
  └─ Repl（终端层）── Output
       └─ AgentLoop（ReAct 循环）
            ├─ LlmProvider ← OpenAiCompatibleProvider   （llm 包，不依赖上层）
            ├─ ToolRegistry（执行必经之路 → 权限 + Hook 挂在这里）
            │    └─ 默认 14 个内置工具及可选 MCP 工具
            └─ ContextCompressor（llm / rule 两种实现）

横切：config / session / prompt / hook / skill / os
```

分层约定（写在 [CLAUDE.md](CLAUDE.md)）：

- `agent` 包不依赖 `cli` —— 核心逻辑不和终端绑死，靠 `AgentListener` / `MessageSink` 回调
- `llm` / `tool` 不依赖上层 —— 换协议、加工具都不该动底层
- 所有依赖在 `Main` 里组装；**想知道"谁用了谁"，看 Main 就够**
- 加工具有在 `Main` 注册一行

细节见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 三个扩展点

**加斜杠命令** = 实现 `Command` 接口 + 在 `Main` 注册一行。
命令对象无状态，帮助文本自动生成。

**挂 Hook** = 写 `hooks.json`（用户级 `~/.clicoding/hooks.json` + 项目级 `.clicoding/hooks.json`）。
外部命令收到 stdin JSON，退出码 `0` = allow、`2` = block、其他 = fault。
PreToolUse 失败**拦截**（fail-closed），PostToolUse 失败**放行**（fail-open）。

**加技能** = 丢一个 `.md` 文件到 `.clicoding/skills/`（项目级覆盖用户级）。
frontmatter 写名字和描述，正文是给模型看的操作指南；启动只扫清单，用到才加载正文。

## 15 天学习路径

| Day | 主题 | 面试考点 | 笔记 |
|---|---|---|---|
| 1 | 项目骨架与首次对话 | 分层、适配器模式、配置优先级、HttpClient | [day01](docs/day01-bootstrap.md) |
| 2 | SSE 流式输出 | SSE 协议、流式 vs 轮询、IO 阻塞 | [day02](docs/day02-streaming.md) |
| 3 | 消息模型与多轮对话 | 无状态协议、上下文窗口、Token 计费 | [day03](docs/day03-conversation.md) |
| 4 | 工具抽象与函数调用协议 | 函数调用原理、JSON Schema、为什么不用反射 | [day04](docs/day04-tools.md) |
| 5 | ★ Agent 循环 | **ReAct、循环终止条件** | [day05](docs/day05-agent-loop.md) |
| 6 | 文件工具 read/write/edit | 文件 IO、原子写、diff | [day06](docs/day06-file-tools.md) |
| 7 | Bash 工具 | ProcessBuilder、虚拟线程、超时、命令注入 | [day07](docs/day07-bash.md) |
| 8 | 搜索工具 + 工具生态 | 目录遍历、glob 语义、正则 | [day08](docs/day08-search-tools.md) |
| 9 | 权限系统 | 最小权限、安全设计、失败方向 | [day09](docs/day09-permissions.md) |
| 10 | 会话持久化 | JSONL、崩溃恢复、追加写 | [day10](docs/day10-sessions.md) |
| 11 | 上下文压缩 | **上下文工程、有损压缩、局部性** | [day11](docs/day11-compaction.md) |
| 12 | 系统提示词工程 | 提示词工程、分层配置、缓存友好 | [day12](docs/day12-system-prompt.md) |
| 13 | 子 Agent 与并行工具 | **虚拟线程、上下文隔离、结构性防御** | [day13](docs/day13-subagent-parallel.md) |
| 14 | 斜杠命令 + Hook + Skill | **命令模式、fail-closed/open、按需加载** | [day14](docs/day14-commands-hooks-skills.md) |
| 15 | 测试 + 打包 + 复盘 | 测试策略、项目讲述 | [day15](docs/day15-testing-packaging.md) |

面试前看 [docs/INTERVIEW.md](docs/INTERVIEW.md)：30 秒 / 3 分钟讲法 + 跨天高频题 + 深挖地图。

## 测试与构建

```bash
mvn clean test-compile   # 必须 clean：增量编译会掩盖测试编译错误
mvn test                 # 2026-12-16 验证：545 项，0 失败/错误，2 项平台相关测试在 Windows 上 skip
mvn package              # 产出 target/clicoding.jar（可 java -jar 直接跑）
```

测试分四层：纯逻辑单测 / `@TempDir` 文件系统 / 真起进程 / ScriptedProvider 假 LLM 走真链路。
策略与手法清单见 [day15 笔记](docs/day15-testing-packaging.md)。

## 项目结构

```
CliCoding/
├── src/main/java/com/clicoding/
│   ├── Main.java              组合根：解析配置 → 组装依赖 → 启动 REPL
│   ├── agent/                 ReAct 循环、上下文压缩、子 Agent
│   ├── workflow/              只读规划、依赖状态机、独立验收、恢复与重试
│   ├── artifact/              历史输出快照、会话隔离与额度
│   ├── memory/                项目跨对话记忆、关键词检索、修订与遗忘
│   ├── trace/                 主子任务及模型/工具步骤追踪
│   ├── eval/                  固定任务、独立验收与报告
│   ├── mcp/                   stdio 客户端、工具适配与演示 Server
│   ├── cli/                   Repl / Output；cli/command/ 斜杠命令
│   ├── config/                四层配置合并（默认 < 文件 < 环境变量 < 参数）
│   ├── hook/                  Hook 接口、外部命令实现、调度、装载
│   ├── llm/                   LlmProvider 抽象；llm/openai/ 协议实现
│   ├── os/                    子进程、本地编码（起进程的脏活）
│   ├── prompt/                系统提示词分层组装、CLAUDE.md 加载
│   ├── session/               JSONL transcript、会话仓库、子 Agent 旁路记录
│   ├── skill/                 技能模型与两层仓库
│   └── tool/                  工具契约、注册表、权限；tool/impl/ 默认 14 个内置工具
├── src/test/java/             45 个测试类 + 离线终端/进程样例入口（2026-12-16）
├── evals/                     20 类任务清单与独立验收程序
├── examples/mcp.json          本地 MCP 演示配置
├── docs/                      15 篇日笔记 + ARCHITECTURE + INTERVIEW + CODE-REVIEW + ROADMAP
├── run.cmd / run.sh           启动脚本（优先 fat jar）
└── pom.xml                    Java 21 + Jackson + JLine；shade 打包
```

## 学习资料导航

- [docs/AGENT-ENGINEERING.md](docs/AGENT-ENGINEERING.md) —— 本轮执行修复、评测、追踪、历史检索与 MCP 使用
- [docs/PLAN-WORKFLOW.md](docs/PLAN-WORKFLOW.md) —— Plan 和工作流使用、状态机、持久化与手动验证
- [docs/WORKFLOW-INTEGRATION.md](docs/WORKFLOW-INTEGRATION.md) —— 角色/技能绑定、工作流 Hook、命令步骤、模板及十场景评测
- [docs/PLAN-WORKFLOW-CHECKLIST.md](docs/PLAN-WORKFLOW-CHECKLIST.md) —— 工作流终端可视化、离线预览、成功/失败/循环依赖样例和恢复验证
- [docs/RESUME-AGENT.md](docs/RESUME-AGENT.md) —— Agent 岗位简历模板、技能表述与面试追问
- [docs/AGENT-EXTENSIONS.md](docs/AGENT-EXTENSIONS.md) —— 技术深度评估、任务评测及 Agent 能力扩展路线
- [docs/RESUME.md](docs/RESUME.md) —— Java 后端简历文案、项目讲述与追问准备
- [docs/CONTEXT-MANAGEMENT.md](docs/CONTEXT-MANAGEMENT.md) —— 上下文预算、工具专项压缩、摘要与会话重放修复
- [docs/LONG-TERM-MEMORY.md](docs/LONG-TERM-MEMORY.md) —— 跨对话记忆、管理命令、检索注入、权限和手动验证
- [docs/TERMINAL-UI.md](docs/TERMINAL-UI.md) —— 终端新布局、权限编号选项、工具详情及离线预览
- [docs/OPTIMIZATION-REVIEW.md](docs/OPTIMIZATION-REVIEW.md) —— 优化审查：13 项改进、证据、复现与验收条件
- [docs/OPTIMIZATION-PLAN.md](docs/OPTIMIZATION-PLAN.md) —— 分批实施计划与完成标准
- [docs/ROADMAP.md](docs/ROADMAP.md) —— 15 天计划书与里程碑（M1–M5）
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) —— 分层、依赖图、类职责速查
- [docs/INTERVIEW.md](docs/INTERVIEW.md) —— 面试题汇总
- [docs/CODE-REVIEW.md](docs/CODE-REVIEW.md) —— 七轮代码审查记录与缺陷修复
- [CLAUDE.md](CLAUDE.md) —— 项目约定（注释讲为什么、分层铁律、构建命令）
