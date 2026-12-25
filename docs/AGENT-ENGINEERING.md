# Agent 工程扩展：使用、架构与验证

更新日期：2026-11-04。本轮在原有上下文修复基础上收敛执行缺陷，并依次落地评测与追踪、历史输出检索、MCP 工具接入。

## 1. 已修复的执行问题

| 原审查项 | 当前处理 |
|---|---|
| OPT-01 真实路径 | 工作区边界解析真实目标；待创建文件解析最近存在的祖先，覆盖链接父目录。解析失败不按内部路径免审。 |
| OPT-02 项目 Hook 信任 | 默认禁用项目 Hook。审阅配置后用 `--trust-project-hooks=HASH` 批准本次启动；指纹包含真实工作区和配置字节，加载同一份已校验字节。`--no-hooks` 可禁用两层 Hook。 |
| OPT-03 不完整响应 | 主循环在写入调用历史前检查 incomplete / length，返回 INCOMPLETE，相关工具执行数为 0。 |
| OPT-04 Hook 总期限 | 输入、双流和进程等待并行执行，共用期限；超时、中断会清理管道和进程，另有有限清理宽限。 |
| OPT-05 null 参数 | Hook 快照容纳 JSON null，根参数 null 与非对象返回参数错误，工具按字段契约处理缺失值。 |
| OPT-06 通道缓冲 | Hook 使用有界首尾缓冲；普通 HTTP 正文最多 4 MiB，错误正文限量读取，SSE 单行/正文/工具参数有分别及总量上限；正文读取覆盖期限和任务中断。 |
| OPT-07 请求预算 | 保留消息 + 工具定义 + 回复预留的完整估算，并继续使用先瘦身再摘要的流程。 |
| OPT-08 搜索预算 | walkFileTree 真正剪枝，不跟随目录内链接；达到结果额度后停止扫描，文件内逐行搜索。 |
| OPT-09 搜索完整性 | 非法 glob 返回错误，不扩大范围；IO 失败与长行裁剪标记部分结果。 |
| OPT-10 取消与清理 | 增加 CANCELLED，终端运行期间 Ctrl+C 传播任务中断；覆盖模型等待、协作式工具、Future 与进程 IO，取消后不启动后续工具，保留调用配对。 |
| OPT-11 分页读取 | 默认页只读 limit+1 行，不额外扫描总行数；单行缓存有上限，越界时的行数统计也不保留整条长行。 |
| OPT-12 启动参数 | 没有 jar 时先 package，再把原应用参数传给 jar，避免被 Maven 当作自身参数。 |
| OPT-13 验证流程 | 增加 Windows/Linux 的 CI 配置，执行 clean verify、版本检查与离线评测并保存报告；本地验证与远端 CI 状态分别说明。 |

另外修复：环境变量缺省时覆盖文件中的数值配置、非有限 temperature 值、空/非对象配置和模型响应的错误分类；模型在已执行工具后失败时补充收尾消息，保留实际结果。

## 2. 架构与执行链路

```text
Main：组装依赖、绑定追踪和历史仓库、按显式配置连接 MCP
  └─ Repl：用户输入、审批、Ctrl+C、/trace、会话切换
       └─ AgentLoop：agent 作用域 → 预算/压缩 → 请求模型 → 执行工具 → 反馈
            ├─ TracingProvider → LlmProvider：记录每一次主/子/摘要模型调用
            └─ ToolRegistry：tool 作用域 → Hook → 权限 → Tool
                 ├─ 普通 ToolResult：截断前保存快照 → 有界正文附历史 ID
                 ├─ Bash → ProcessIO：有界展示缓存 + 原始文本 tee → 快照
                 ├─ read_artifact / search_artifact：读取当前会话或恢复祖先的快照
                 └─ McpTool → StdioMcpClient → 已配置的本地 MCP Server

EvalCli → EvaluationRunner：新建试验工作区 → 相同 AgentLoop → 独立验收 → 报告
```

`trace` 只负责元数据和作用域；`artifact` 只负责快照、额度与检索；`mcp` 负责协议适配；`eval` 负责工作区、试验和验收。核心 `agent` 仍不依赖 `cli`。所有运行时依赖在 Main 装配；虚拟线程继承绑定的不可变追踪父上下文和仓库引用，嵌套工具作用域关闭后恢复父现场。

## 3. 评测与追踪

### 长日志快照对照

```powershell
.\run.cmd eval --suite=evals/long-log.json --compare=artifacts --repeats=3
```

这组实验包含应用重试次数、Java 并发容量和发布标签三个用例。每次试验生成 1,200 行日志，唯一错误位于普通工具结果省略的中段。两个配置共享初始文件、日志、提示、期限与验收条件，分别使用全新的工作区。旧 `smoke.json` 清单及 `script` 格式仍受支持。

离线回放先执行一次宽范围读取，关闭组用 `grep` 回查文件，开启组使用首次结果中的 `artifact_id` 搜索快照。脚本从第二次工具结果提取值再修改文件，缺少证据会终止。Java 用例由独立程序编译和检查边界行为，其他用例按最终文件内容验收。

`--artifacts=on|off` 可单独运行一组，默认开启。`--compare=artifacts` 顺序执行关闭组和开启组，各自保留 `report.json`，并在开启组目录生成 `comparison.json`。对照按任务 ID 与重复序号配对，环境故障单列。在两组都通过的试验上比较开销，报告仍保留全部通过与失败数据。实测 Token 用量只在对应调用提供完整用量时比较，输入估算包含消息及工具定义。

对照命令在开启组全通过且没有环境故障时返回 0。单独运行时，失败或环境故障使退出码为 1。报告中的 `gains` 指关闭组失败而开启组通过，`losses` 指相反情况。差值按开启组减关闭组计算，未知用量不会记成实测零值。

在同一命令追加 `--live`，真实模型会收到同一任务提示并自行选择工具。对照反映整组功能开关的效果，包含工具定义、快照保存与检索的影响。离线路径的动作由脚本指定，适合验证检索正确性和报告口径。正式比较耗时时需增加重复次数，并考虑执行先后和运行环境的影响。

### 离线运行

```powershell
.\run.cmd eval --help
.\run.cmd eval --suite=evals/smoke.json --repeats=3
```

默认 `scripted` 模式无需 API Key，使用脚本响应驱动真实 AgentLoop 和文件工具。初始清单覆盖 20 类场景：算术修复、空指针、配置、日志级别、文档、移动、新建、批量替换、中文、CRLF、删除片段、grep、glob、多文件、并发读取、歧义替换错误恢复、缺失文件、分页、读写顺序和目录边界。

其中两个 Java 修复任务通过 `javac` 编译，再运行独立行为断言；验收程序位于 `evals/graders/`，不会复制进模型工作区。清单的 script、checks 和验收源码不进入模型输入。每个任务和重复试验都有独立工作区；模型工具限制在该工作区，默认不提供 Shell 和子任务工具。

这套样本用于建立初始回归流程，难度与真实仓库开发存在差距。离线通过率只代表回放、工具与验收链路正确，不能充当真实模型编码成功率。

### 真实模型运行

在已配置模型与 API Key 的环境中显式选择：

```powershell
.\run.cmd eval --suite=evals/smoke.json --live --repeats=3 --compact=rule
```

可设置 `--out`、`--max-rounds`、`--timeout-seconds`，以及原有模型配置参数。报告记录模式、模型、温度、回复上限、清单哈希、提示词版本、轮次和期限，便于对照。API 调用、超时和验收失败计入失败；初始工作区创建失败单列环境故障。每个试验保留文件和轨迹，不能只保留成功尝试。

独立验收支持 `file_equals`、`file_contains`、`file_absent`、`command`。命令参数是数组，支持 `{workspace}` 与 `{suite}` 路径替换；验收命令在本机执行，应使用自己审阅过的清单。当前没有容器级执行隔离。

报告写入 `target/evals/run-*/report.json`，旁边保存元数据 `traces/`、消息与工具结果 `trajectories/`、输出快照 `artifacts/` 和 `workspaces/`。评测试验复用 Transcript 记录已接受的对话轨迹；正文与文件内容只在本地试验产物保存，追踪事件本身仍不含正文。每次命令创建新目录，不覆盖旧试验。

### 日常任务追踪

```text
/trace
/trace <完整 runId>
```

每条事件包含 runId、spanId、parentSpanId、类型、开始/结束、耗时与状态。模型事件记录 model、调用类型和可用 usage；工具事件记录名称、调用 ID、输出长度和耗时。默认不记录提示词、参数或结果正文。

同一主任务的子 Agent 和摘要调用共享 runId。`/trace` 按模型调用结束事件去重汇总，区分已知输入/输出 Token 与 usage 未知的调用；不能将未知当作已知零成本。限额调用中包含摘要请求。

有会话时保存到项目会话存储旁的 `traces/`；`--no-trace` 或 `--no-session` 不保存追踪文件。内存保留最近 10,000 条，单份轨迹文件上限 16 MiB；发生淘汰或保存故障时统计可能不完整。首版使用本地 JSONL，尚未接入 OpenTelemetry 或远端观测服务。

## 4. 历史输出检索

普通工具在 ToolResult 截断之前保存结果文本；Bash 在排空输出流时另一路保存原始解码文本。返回正文带 `artifact_id` 和完整性说明，后续压缩保留该引用。

模型可调用：

```json
{"name":"read_artifact","arguments":{"artifact_id":"<32位ID>","offset":1,"limit":30}}
{"name":"search_artifact","arguments":{"artifact_id":"<32位ID>","query":"BUILD FAILURE","limit":10}}
```

检索是历史快照读取，不会执行原命令，也不依赖当前文件是否已改变。搜索使用不区分大小写的文本匹配；长行返回命中附近的有限摘录。检索工具自身的结果不会继续归档，避免引用递归。

保存位置为项目会话存储旁 `artifacts/<sessionId>/`。元数据包含来源工具与调用 ID、时间、完整性、字符数和 SHA-256；读取时检查 ID、所属会话、文件类型、体积和哈希。恢复后的派生会话通过受校验的会话头继承祖先访问权，无关会话的 ID 不能直接读取；祖先会话头或快照被删除后会拒绝相应读取。

额度：单份最多 262,144 个 Java 字符，会话总量最多 2,097,152 个字符，最多 512 份；并发调用先预留额度。重启时依据磁盘体积保守扣减，可用额度可能更少。超额仍排空管道并标记不完整；保存失败不会把已执行的工具伪装为未执行。

`--no-session` 仅使用有界内存，进程结束后不可恢复。工具自身未读取的文件区域、已在工具内部省略的内容以及达到快照额度后的文本，都不能从快照补回。Bash tee 能取回展示缓存所省略的中段，但仍受快照额度限制。首版未提供自动过期清理。

## 5. MCP 使用与支持范围

先打包，再显式选择配置：

```powershell
mvn package
.\run.cmd --mcp-config=examples/mcp.json
```

示例启动同一个 jar 的 `mcp-demo-server` 模式，提供 echo 和 add，不需要 API Key；正常 Agent 对话仍使用原有模型配置。进程的 stdout 仅传输 UTF-8 JSON-RPC 行，stderr 单独限量排空。

支持 MCP **2025-06-18** 的 stdio 子集：initialize、initialized、tools/list 分页、tools/call、ping 和错误响应。客户端只接受约定版本，并检查工具能力。实现依据固定版的 [生命周期](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)、[传输](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports) 与 [工具规范](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)。

外部工具名增加 Server 命名空间，必要时附哈希，长度不超过 64。所有调用经过 ToolRegistry，复用权限、Hook、追踪和快照机制。默认按有副作用处理；只有本地配置的 `readOnlyTools` 名称可按只读调度，忽略 Server 自报的 readOnlyHint。只读模式不启动外部 MCP 进程。

配置仅从 `--mcp-config` 指定文件读取，包含 command、args、可选 env、timeoutSeconds 和 readOnlyTools。它会启动所配置的程序，因此不自动发现或执行仓库内配置。默认清除已有敏感模型环境变量；显式 env 由用户配置决定。

读写分别执行，等待响应的期限包含输入写入；并发响应按 JSON-RPC ID 关联。超时后关闭连接，错误说明调用结果可能未知，不自动重试副作用。收到工具列表变更后拒绝后续调用并要求重启审阅，避免继续使用旧 Schema。

当前没有 Streamable HTTP、OAuth、resources、prompts、sampling、elicitation、自动重连或完整动态刷新。这里的 Server 是本机进程，尚未提供远程多用户服务。

## 6. 验证与能力边界

验证入口：`mvn clean verify`；离线命令运行使用真实打包 jar。本轮回归覆盖执行边界、空参数、Hook 输入阻塞、长行、目录剪枝、取消与进程存活、评测假阳性、试验隔离、主子任务用量去重、历史快照中段、恢复链、篡改检查、MCP 握手/分页/错误/超时/并发关联。

本机 Windows 验证结果与实际试跑报告见 [本轮审查记录](CODE-REVIEW.md)。新增的 CI 是配置交付，本次未在远端执行，也未宣称 Linux 已验证。本次没有调用真实模型 API，真实任务效果需要通过 live 模式另行测量。

最终结果：457 项测试，455 通过、2 项平台跳过；最终 jar 的 20 类任务各回放 3 次，共 60 次独立验收全部通过，生成 60 份消息轨迹与 138 份工具输出快照。MCP 打包试跑通过初始化、工具发现与调用。可保存核对的汇总见 [验证数据](verification/2026-11-04-engineering.json)。

真实路径检查仍存在检查与执行间的竞态；中断依赖工具实现配合，不能强制终止任意第三方 Java 代码；有副作用的操作在取消前可能已完成。会话恢复不构成跨副作用的精确断点续执行，权限审批也不构成操作系统沙箱。
