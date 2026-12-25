# CliCoding 优化审查报告

2026-11-04 状态更新：本文件保留原始诊断与复现口径；执行入口、Hook 信任和期限、真实路径、通道缓冲、搜索、取消和启动参数等已有新实现。逐项处理及限制见 [工程扩展记录](AGENT-ENGINEERING.md)，本轮测试结果见 [代码审查记录](CODE-REVIEW.md)，不以历史诊断直接判断新版本状态。

审查日期：2026-10-26（Asia/Shanghai）  
范围：当前工作区的生产代码、测试、启动脚本、构建配置与现有审查记录。  
交付边界：本次生成审查与实施文档、离线诊断程序，同步 README；未修复生产代码。

## 1. 结论与证据口径

当前项目已具备完整的 Agent 执行链路。下一轮应优先补齐路径、响应完整性和 Hook 的执行边界，再优化请求预算、搜索和进程生命周期。没有必要为此引入大型框架或重写现有分层。

本报告区分三种证据：

- **已复现**：运行离线诊断或等价启动命令，实际观察到问题。
- **代码确认**：调用链明确存在缺口，但本次没有执行对应故障场景；不声称已测得事故或性能收益。
- **条件触发**：例如主动取消机制尚未接入，问题需要外部中断或未来功能启用后触发。

优先级含义：P1 应优先处理的安全或执行正确性问题；P2 可靠性、资源预算和常用功能问题；P3 文档与工程流程改进。优先级结合本项目的学习定位，不等同于生产安全漏洞评级。

### 基线验证

| 项目 | 本次结果 |
|---|---|
| Java | OpenJDK 21 |
| 测试命令 | `mvn test` |
| 测试结果 | 395 项，Failures=0，Errors=0，Skipped=1 |
| 测试套件 | 28 个，与当前测试源码文件数一致 |
| 环境差异 | 首次沙箱内运行：8 个失败、8 个错误；经授权在沙箱外重跑通过 |
| 诊断范围 | 本地假模型、内存计数器、测试文件和有限时长子进程；未调用真实模型 API |

首次运行中的文件移动 `AccessDeniedException` 和基于 `ping` 的超时测试失败，在沙箱外重跑后消失，不能将它们记为项目已确认缺陷。上述测试结果来自普通 `mvn test`，并非本次执行了 `mvn clean test`，也不证明下列未覆盖边界正确。

## 2. 优先级总表

| ID | 优先级 | 优化项 | 证据 | 建议批次 |
|---|---|---|---|---|
| OPT-01 | P1 | 真实路径与链接边界检查 | 已复现 | A |
| OPT-02 | P1 | 项目级 Hook 的信任入口 | 代码确认；涉及不可信项目时成立 | A |
| OPT-03 | P1 | 不完整响应禁止执行工具 | 已复现 | A |
| OPT-04 | P1 | Hook 输入写入纳入总超时 | 已复现 | A |
| OPT-05 | P2 | 含 null 参数的异常隔离 | 已复现 | A |
| OPT-06 | P2 | Hook / HTTP 输出的有界缓冲 | 代码确认 | B |
| OPT-07 | P2 | 按完整请求计算上下文预算 | 代码确认 | B |
| OPT-08 | P2 | 搜索剪枝与文件内提前停止 | 代码确认；收益待基准测量 | C |
| OPT-09 | P2 | 搜索参数校验与部分结果提示 | 无效 glob 已复现；错误提示缺口由代码确认 | B |
| OPT-10 | P2 | 取消、中断与子进程清理 | 条件触发；衔接原 R7-D-1 | D |
| OPT-11 | P2 | 分页读取避免重复扫描全文 | 代码确认；收益待基准测量 | C |
| OPT-12 | P2 | 启动脚本的 Maven 参数转发 | 等价分支命令已复现 | B |
| OPT-13 | P3 | 测试统计与文档、构建验证同步 | 数字漂移已确认；本次已同步 README | E |

实施顺序、拆分建议和统一完成标准见 [优化实施计划](OPTIMIZATION-PLAN.md)。

## 3. 安全边界与执行正确性

### OPT-01：工作区边界必须检查真实目标路径

**位置**：[Workspace.java](../src/main/java/com/clicoding/tool/Workspace.java) 的 `contains`（99 行）；[DefaultPermissionManager.java](../src/main/java/com/clicoding/tool/DefaultPermissionManager.java) 的 `outsidePaths`（300 行附近）；文件读取使用普通 `Files` API 跟随链接。

**触发**：工作区内存在一个指向工作区外的目录链接，通过 `linked/marker.txt` 访问它。`normalize().startsWith(root)` 只判断词法路径，不能发现真实目标位于外部。

**实测**：在 `target` 内创建两个互为兄弟的测试目录，以其中一个作为模拟工作区，使用 Windows Junction 指向另一个。只读取无敏感信息的测试标记文件，结果：

```text
LINK_BOUNDARY: lexical_inside=true, real_inside=false, read_only_success=true
```

这证明 `read-only` 模式可以读取模拟工作区之外的文件。这里不是历史上已修复的“字符串前缀误判兄弟目录”问题，使用 `Path.startsWith` 仍不能解析链接。

**建议**：存在的目标和工作区根均按真实路径判断；新建文件应解析最近存在的父目录，再拼接不存在的路径段；解析失败按保守策略拒绝或要求明确批准。确认界面同时展示用户输入路径和解析后的真实目标。对检查后链接被替换的竞态另外评估，单次 `toRealPath()` 检查不能宣称提供操作系统级沙箱。

**验收**：覆盖内部链接、指向外部的文件/目录链接、工作区根本身是链接、指向外部父目录的新文件和解析失败。Windows 与 POSIX 分别运行，无法创建链接的环境应明确标记 skip。

### OPT-02：执行项目级 Hook 前缺少信任决策

**位置**：[Main.java](../src/main/java/com/clicoding/Main.java) 134 行；[HookLoader.java](../src/main/java/com/clicoding/hook/HookLoader.java) 83–84 行；[Repl.java](../src/main/java/com/clicoding/cli/Repl.java) 545 行；[ToolRegistry.java](../src/main/java/com/clicoding/tool/ToolRegistry.java) 218 行。

**现状**：启动自动装载用户级和项目级 `hooks.json`。提交提问时可以直接执行 `UserPromptSubmit` 外部命令；`PreToolUse` 也位于工具权限检查之前。加载提示不包含信任批准机制，`read-only` 仅限制工具，不约束 Hook 外部命令。

**影响与前提**：如果用户进入带有非本人编写 Hook 配置的项目，提交一次提问就可能执行项目提供的命令。若项目始终由用户本人维护且明确视作可信，此项风险较低。本次未执行恶意 Hook，也不将“Hook 本来能执行命令”本身视作缺陷；缺口是项目内容跨入本地执行权限时没有显式信任入口。

**建议**：区分用户配置与项目配置，项目 Hook 首次执行前展示来源、命令和权限并建立工作区信任记录；配置内容变化使批准失效。提供禁用 Hook 的启动选项，并明确只读模式下 Hook 的策略。不要简单删除 Pre Hook 在工具审批之前的顺序，它仍承担拦截职责。

**验收**：未经信任的项目 Hook 在首次提问及工具前均不能启动进程；批准后可执行；配置变更后重新决策；拒绝或无交互终端时有明确行为；用户级 Hook 策略单独测试。

### OPT-03：已标记 incomplete 的响应仍可执行工具

**位置**：[OpenAiCompatibleProvider.java](../src/main/java/com/clicoding/llm/openai/OpenAiCompatibleProvider.java) 288–294 行；[ChatResponse.java](../src/main/java/com/clicoding/llm/ChatResponse.java) `wantsToolCall`（94 行附近）；[AgentLoop.java](../src/main/java/com/clicoding/agent/AgentLoop.java) 235–242 行。

**触发**：SSE 已收到一个参数完整的工具调用，随后直接 EOF，没有结束标记或 `finish_reason`。解析器正确返回 `incomplete`，但 `wantsToolCall()` 因工具列表非空返回 true，循环直接执行工具；完整性警告只在“不调用工具”的分支中检查。

**实测**：假模型返回上述解析结果，用内存计数器代替文件写入：

```text
INCOMPLETE_TOOL: incomplete=true, executed=1
```

**建议**：在写入工具调用历史和执行任何工具之前检查响应状态；传输不完整时保留已展示文本并说明原因，不执行这批调用。`length`、无可执行工具却声明 `tool_calls`、损坏 SSE 分片等状态也应形成明确契约。兼容厂商省略某些结束字段的策略应集中定义，不能与明显的传输不完整混为一谈。

**验收**：EOF 和 `length` 场景包含可解析写操作时，执行次数为 0；正常完整工具响应可执行；一次请求的工具配对不被破坏；后续轮次仍可继续。纯文本截断也应提示，不能静默表现为任务完整完成。

### OPT-04：Hook 的 stdin 写入绕过超时控制

**位置**：[CommandHook.java](../src/main/java/com/clicoding/hook/CommandHook.java) 136 行先写 stdin，143 行才启动输出读取，150 行才限时 `waitFor`。

**触发**：Hook 子进程不消费 stdin，传入较大的用户输入或 `write_file` 内容。主线程可能在写管道时阻塞，尚未走到 `waitFor(timeout)`；若子进程先大量输出再读 stdin，还存在双方等待的可能。

**实测**：发送 1 MiB JSON 内容，子进程不读 stdin、仅等待 4 秒后退出；Hook 配置超时为 1 秒：

```text
HOOK_STDIN: timeout_seconds=1, child_sleep_ms=4000, elapsed_ms=4190, allowed=true
```

**建议**：进程启动后立即并发处理 stdin/stdout/stderr；从统一起点计算绝对截止时间，写输入、等待进程和读取收尾均消耗同一预算。超时关闭管道并清理进程树；保留 Pre 故障拦截、Post 故障放行的既有语义。

**验收**：大输入且不读 stdin、先写大量 stdout 再读 stdin、正常双向交互均有测试。允许少量进程终止宽限，但不能把输入阶段排除在时间预算外；测试子进程自身设置有限退出时间，避免测试套件挂死。

## 4. 可靠性与资源预算

### OPT-05：合法 JSON 中的 null 导致异常逸出

**位置**：[HookContext.java](../src/main/java/com/clicoding/hook/HookContext.java) 29、35 行；[ToolRegistry.java](../src/main/java/com/clicoding/tool/ToolRegistry.java) 218 行；[Repl.java](../src/main/java/com/clicoding/cli/Repl.java) 的 `chat` 只捕获 `LlmException`。

**触发与实测**：`read_file` 参数为 `{"path":null}`。JSON 解析成功，但创建 Hook 上下文的 `Map.copyOf` 不接受 null 值，即使没有配置任何 Hook 仍然发生：

```text
NULL_ARGUMENT: escaped=NullPointerException
```

单工具分支会直接把异常传出调度器，可能结束 REPL；批量并发分支的异常包装行为又不同。

**建议**：明确工具参数的 null/类型校验规则，在 Hook 上下文构造前返回结构化参数错误；若上下文允许保留 JSON null，使用能表达此语义的不可变副本。工具执行入口应将预期输入错误隔离成 `ToolResult.error`；不要用宽泛捕获掩盖未知编程错误。

**验收**：必填字段 null、可选字段 null、参数根为 null、错误类型、嵌套 null；单工具和批量调用结果一致，后续有效请求仍可执行。

### OPT-06：展示截断不能替代读取阶段的内存限制

**位置**：[CommandHook.java](../src/main/java/com/clicoding/hook/CommandHook.java) 206 行；[OpenAiCompatibleProvider.java](../src/main/java/com/clicoding/llm/openai/OpenAiCompatibleProvider.java) 261、328、366 行；[ToolResult.java](../src/main/java/com/clicoding/tool/ToolResult.java) 的 `truncate`。

**代码确认**：Hook 的 stdout/stderr 持续追加到无上限的 `StringBuilder`；流式 HTTP 错误体使用 `readAllBytes()`，随后才截断成错误摘要；SSE 文本和工具参数也无接收端硬上限。即使最终只显示 512 或 30000 字符，读取阶段的内存已经分配。未在本次制造 OOM，也不声称正常服务一定会违反生成长度约束。

**建议**：按通道设置可配置的接收上限。Hook 日志超过展示额度后继续排空但停止保存；对模型工具参数超过硬限制的响应整体报错，不能截断后继续执行；HTTP 错误体只读取有界前缀后关闭。保留“发生截断”的元数据，注意不要把协议解析所需数据与纯日志使用同一丢弃策略。

**验收**：超长 stdout/stderr、单个 SSE 数据行、工具参数和错误响应体均有边界测试；缓冲大小可断言，不能仅检查最终字符串长度；达到限制后的进程和连接可关闭。

### OPT-07：上下文预算应包含工具定义和回复预留

**位置**：[Conversation.java](../src/main/java/com/clicoding/agent/Conversation.java) 520–531 行只估算消息；[AgentLoop.java](../src/main/java/com/clicoding/agent/AgentLoop.java) 158、230 行另行传递工具定义；[ChatRequest.java](../src/main/java/com/clicoding/llm/ChatRequest.java) 28、35 行分别携带 `max_tokens` 和 `tools`。

**代码确认**：当前 80%/90% 阈值基于 `messages`，不包含每次请求的工具说明及 Schema，也没有把配置的最大回复长度纳入请求前预算。小窗口、扩展工具或较大 `max_tokens` 时，单靠占用比例不能可靠决定能否发起请求。是否被具体厂商拒绝取决于模型的窗口规则，本次未连接厂商验证。

**建议**：增加位于请求准备层的预算计算，统一得到 `消息估算 + 工具定义估算 + 输出预留 + 安全余量`。输入窗口、输出上限和厂商差异分开配置；预算不足时压缩、收缩输出预算或明确拒绝。可先保留现有 Token 估算器，避免一开始就维护所有模型的精确 tokenizer。

**验收**：使用假 Provider 捕获实际请求；相同消息在工具描述增大、输出预算增大、小窗口三种情况下，预算决策均正确变化；估算值与 API usage 的偏差后续可观测。

### OPT-10：取消必须同时覆盖 future、进程和输出读取

**位置**：[BashTool.java](../src/main/java/com/clicoding/tool/impl/BashTool.java) 288–299 行；[ToolRunner.java](../src/main/java/com/clicoding/agent/ToolRunner.java) 的 `await`（261 行附近）；原 [CODE-REVIEW.md](CODE-REVIEW.md) 的 R7-D-1。

**条件触发**：`BashTool` 等待进程或 reader 时抛 `InterruptedException`，没有统一 finally 保证清理刚启动的进程。限时 `reader.join` 返回后也未确认 reader 已退出，就读取共享 `StringBuilder`；后台子进程持有输出管道时，读取收尾的状态需要明确。现有源码未提供完整主动取消入口，不能把这些条件路径描述成“当前 Ctrl+C 已稳定复现泄漏”。

**建议**：与取消机制一起设计，统一传播取消状态；保留已经完成的真实结果，取消未完成 future，并为尚未完成的 tool_call 补齐结果。进程生命周期放入 try/finally，关闭流、终止后代、等待有限收尾；输出采用同步快照或明确的 reader 完成协议。

**验收**：在线程等待期间主动中断、子进程继续持有输出、工具刚完成时取消等场景下，没有遗留后代进程，历史配对完整，不谎报已执行操作未执行。

## 5. 搜索、读取与启动体验

### OPT-08：忽略目录需要剪枝，结果上限需要传入文件内

**位置**：[GlobTool.java](../src/main/java/com/clicoding/tool/impl/GlobTool.java) 195–199 行；[GrepTool.java](../src/main/java/com/clicoding/tool/impl/GrepTool.java) 184–190、210–225 行。

**代码确认**：`Files.walk` 后的过滤只丢弃已遍历条目，不会阻止进入 `node_modules`、`target` 等子树。Grep 在一个文件内先 `readAllLines`、收集全部命中，再把 Stream 交给外层 `limit`；所以外层上限不能让当前文件在第 N 条命中时停止。已有 5 MiB 可搜索文件大小限制，不能把当前实现说成“会无上限读入任意大文件”。

**建议**：用 `walkFileTree` 的 `SKIP_SUBTREE` 提前跳过目录；用逐行读取和剩余命中预算，使单文件搜索也能提前停止。保留编码回退、行号和二进制过滤行为。是否增加 ripgrep 后端待基准证明必要后决定。

**验收**：测试中记录实际访问路径，确认未进入忽略子树；记录读取行数，确认命中额度用尽后提前停止。用相同目录树和查询做前后耗时、访问条目数及内存基准，不在缺少测量时宣称提升百分比。

### OPT-09：错误 glob 不应扩大范围，部分结果应有标记

**位置**：[GrepTool.java](../src/main/java/com/clicoding/tool/impl/GrepTool.java) 237–243 行；Grep/Glob 的遍历异常处理；Grep 的 `searchInFile` IO 异常直接返回空流。

**实测**：提供合法搜索词和非法 glob `[`，工具没有返回参数错误，而是取消文件类型过滤，匹配到测试文本文件：

```text
INVALID_GLOB: success=true, matched_txt=true
```

此外，遍历已经产生命中后再遇 IO 异常，当前可返回没有错误标记的部分命中；文件读取失败也会被当作无命中跳过。这是代码确认，未在本次人工制造权限故障。

**建议**：区分“未提供 glob”和“提供了非法 glob”，后者直接返回可修正错误；结果携带是否完整、跳过文件数及有上限的诊断信息。对因体积/二进制规则而主动跳过与因读取失败而遗漏分别计数，防止把部分搜索结果表现为完整结论。

**验收**：非法 glob 不扫描文件；正常 glob 不退化；单文件不可读、目录遍历中断时，保留已有命中且明确标记不完整；权限测试在支持的环境运行。

### OPT-11：分页读取仍会为了总行数扫描全文

**位置**：[ReadFileTool.java](../src/main/java/com/clicoding/tool/impl/ReadFileTool.java) 130、133、152 行；[FileSupport.java](../src/main/java/com/clicoding/tool/FileSupport.java) 的 `readLines` 和 `countLines`。

**代码确认**：获取 `limit+1` 行已经足以判断后面还有内容，但只要还有内容就再调用 `countLines`。因此，读取大日志第一页仍有一次全文件扫描；后续分页又从文件头跳过 offset。超长单行还会先被完整读入，再由 `clip` 截断展示。

**建议**：默认提示“后面还有内容，可继续 offset”并省略精确总行数；把总行数作为可选成本。必要时增加按文件大小/修改时间失效的索引，但先测量再决定；为单行或总读取量设资源上限。

**验收**：第一页默认只读取所需行数；末页与 offset 越界提示仍清楚；大日志及超长单行测试有有界读取证据；文件变更不能复用过期统计。

### OPT-12：无 jar 时启动脚本不能正确转发应用参数

**位置**：[run.cmd](../run.cmd) 30 行；[run.sh](../run.sh) 15 行。

**触发**：尚未打包时运行 `run.cmd --no-session` 或 `./run.sh --permission=read-only`。回退分支将原始参数直接追加在 Maven 命令后，Maven 会将其当作自己的选项，而不是传给 `Main`。

**等价分支命令实测**：

```text
mvn -q compile exec:java --no-session
Unable to parse command line options: Unrecognized option: --no-session
```

已有 jar 的 `java -jar ...` 分支不受此问题影响。`--help`、`--version` 还可能被 Maven 自身消费，表现为“有输出，但不是应用的输出”。

**建议**：统一两个分支的参数传递契约。可选择回退时先打包再使用相同的 `java -jar` 入口，或正确配置 exec 插件应用参数；需验证 Windows 和 Bash 对空格、引号的处理，避免简单拼接用户参数。

**验收**：在有 jar、无 jar 两种条件下，`--help`、`--version`、`--no-session`、`--permission=read-only` 和含空格参数均到达应用；退出码保持一致。版本/帮助测试不应需要 API Key。

## 6. 工程流程与后续增强

### OPT-13：将文档统计与可重复验证绑定

README 原记录 371 项测试、26 个测试类，当前本次执行为 395 项、28 个套件。本次已更新 README，并添加本报告入口；历史日记和审查记录中的数字保留其历史含义，不批量改写。

后续建议用 `mvn clean test` 作为交付检查，再执行 package 和 jar 的 `--help` / `--version` 冒烟；为 Windows 与 Linux 配置相同检查。测试数量标注验证日期，或仅描述覆盖范围；若自动汇总数量，应由 Surefire XML 生成。当前未见版本库内的 CI 配置，这属于流程增强，不是现有 395 项测试失败。

### 待验证或按需投入的增强项

这些建议尚不作为本轮已确认缺陷计算：

| 方向 | 现有依据与下一步 |
|---|---|
| 总调用预算与用量可见性 | 衔接 R7-D-2，汇总主 Agent、子 Agent 与压缩调用；先显示 Token/耗时，再决定是否引入费用估算和总预算硬停止 |
| HTTP 流读取期限与重试 | 当前存在请求 timeout，但读取流还应做本地慢流实验；测出真实边界后决定空闲/总截止时间。429/5xx 的重试需有上限，已经执行工具后不能自动重跑整个 Agent 轮次 |
| 会话恢复内存 | `Transcript.read` 298–299 行整体读入并 split；用大型、损坏尾行和多次 compact 的记录做基准，再考虑逐行事件重放，保留崩溃恢复语义 |
| 文件修改预览与并发保护 | 原子替换避免半写，仍可增加写入前 diff、内容哈希检查和恢复入口，以应对用户或外部程序同时编辑；需要明确冲突时的产品行为 |
| 配置能力 | 当前模型窗口和循环轮数较固定；先考虑可配置覆盖及诊断展示，不把随意增加开关作为优化目标 |

## 7. 离线诊断复现

源文件：[review/OptimizationProbe.java](review/OptimizationProbe.java)。它用于记录当前行为，没有将缺陷行为写成应永久通过的断言；正式修复时应将对应验收场景加入 JUnit 回归测试。

在项目根目录的 PowerShell 中运行，先构建出依赖齐全的 jar：

```powershell
mvn package
javac -encoding UTF-8 -cp 'target/classes;target/clicoding.jar' -d target/optimization-review docs/review/OptimizationProbe.java
java -cp 'target/optimization-review;target/classes;target/clicoding.jar' com.clicoding.llm.openai.OptimizationProbe
```

`target/classes` 放在 jar 前，确保使用当前编译出的生产类。程序不需要 API Key；`mvn package` 可能需要已有依赖缓存或联网下载。普通诊断约需等待 4 秒，其子进程自身有有限退出时间。程序会创建并删除 `target` 下自己的临时样本。

本次输出如下；耗时会随机器变化：

```text
NULL_ARGUMENT: escaped=NullPointerException
INCOMPLETE_TOOL: incomplete=true, executed=1
NULL_SSE: returned_response
INVALID_GLOB: success=true, matched_txt=true
HOOK_STDIN: timeout_seconds=1, child_sleep_ms=4000, elapsed_ms=4190, allowed=true
```

其中 `NULL_SSE` 是一个未抛异常的对照场景，不记为已确认问题。

Windows 链接边界实验另行执行；全部路径都位于项目的 `target` 内，以兄弟目录模拟工作区外部，不读取任何真实外部数据：

```powershell
$probeBase = Join-Path (Get-Location).Path ('target/optimization-review/boundary-' + [guid]::NewGuid().ToString('N'))
$probeInside = Join-Path $probeBase 'inside'
$probeOutside = Join-Path $probeBase 'outside'
New-Item -ItemType Directory -Path $probeInside,$probeOutside | Out-Null
Set-Content -LiteralPath (Join-Path $probeOutside 'marker.txt') -Value 'harmless-review-marker'
New-Item -ItemType Junction -Path (Join-Path $probeInside 'linked') -Value $probeOutside | Out-Null
java -cp 'target/optimization-review;target/classes;target/clicoding.jar' com.clicoding.llm.openai.OptimizationProbe --boundary $probeInside
```

受限环境可能禁止创建 Junction。本次经授权在沙箱外完成链接创建与验证。该步骤留下少量诊断文件于 `target`，不用递归删除链接；不会修改生产源码、用户配置或真实项目外文件。
