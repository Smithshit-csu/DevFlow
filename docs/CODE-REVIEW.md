# CliCoding 代码审查报告 · 缺陷清单

## 2026-12-16 长时记忆专项核对

- 原有恢复机制只能重放指定会话：增加独立项目知识快照与按任务自动检索，新 Conversation 无需恢复旧消息。
- 参考注入可能绕过预算：在 AgentLoop 预算检查前刷新 Conversation 参考层，计入 estimatedTokens；读取取消时不继续请求模型。
- 重复注入和过时事实：每轮替换参考，更新/遗忘后重新检索；损坏读取移除旧参考，正文和候选数量有上限。
- 记忆不能冒充新指令或授权：参考以有来源的历史 JSON 数据标记；写入走原有权限及 Hook，只读工具与写工具分离。
- 模型或另一进程不能静默覆盖事实：稳定 key 与精确 revision，文件锁覆盖读改写，相同新增幂等，冲突拒绝。
- 删除不能只从内存索引移除：原子重写数据库，删除不保留正文备份；聊天及工具历史需另行清理，界面明确说明。
- 损坏与跨项目记录：校验 schema、项目真实路径、重复标识、时间戳、大小及字段；损坏拒绝写入原文件。
- 清空空基底会话时不能留下空 system：临时参考清除后，system 为空则移除，保留消息结构约束。
- --no-memory 与 --no-session：关闭持久化读写和工具注册；隔离评测不隐式访问用户记忆。

测试与实际 CLI 验证位置见 [LONG-TERM-MEMORY-PLAN.md](LONG-TERM-MEMORY-PLAN.md)。

## 2026-12-16 工作流与 Agent 能力整合

- 子 Agent 固定 8 轮：改为默认 20，增加四层配置和实际请求预算测试。
- 角色/技能只存在于说明文字：步骤声明角色、模式、技能和轮数，创建及恢复时验证引用；正文有界注入；只读角色仅获得内置读取工具且不允许命令验收。
- 编排没有统一事件来源：增加 WorkflowStart/End、StepStart/Passed/Blocked。开始故障阻止执行，完成通知不改写已保存结果；取消后不启动新的通知命令。
- 工具 Hook 缺少步骤来源：HookScope 跨工具虚拟线程和子 Agent 继承元数据；matcher 优先使用工具名，避免新增 step_id 使旧工具规则失效；步骤退出后恢复作用域。
- 命令完成被模型文本掩盖：命令步骤零模型调用，独立判断退出码/超时，失败记录 EXECUTION_FAILED 并阻塞，即使已有验收文件也不算通过。
- 模板字符串替换可能改变结构：在 JSON 树值内替换，拒绝未知/缺失/嵌套参数，命令仅允许受限 token，展开后再检查路径、依赖和技能。
- 工作流完成容易被误当评测成功：外部断言独立于计划 checks；分别报告 scenarioPassRate 和 workflowCompletionRate，预期阻塞不计作实际完成。
- 子任务提前结束可能被回放掩盖：脚本增加工具结果证据匹配与剩余响应检查，九次读取子任务必须完整结束。
- 评测初始化失败时资源释放：Provider 包装器放在 try-with-resources 最前，后续追踪/存储初始化失败也关闭 Provider。

新增 WorkflowIntegrationTest、WorkflowEvaluationTest 和子任务预算配置回归。实施与最终验证见 [WORKFLOW-INTEGRATION-PLAN.md](WORKFLOW-INTEGRATION-PLAN.md)。

## 2026-12-15 工作流终端视图核对

工作流展示从零散日志改为统一卡片。按依赖排序展示且明确列出前置 ID，分支合流不会被误当成串行依赖；进度只累计 PASSED，运行中和阻塞步骤不计入完成；重试时遗留证据标成“上次验收”。详情保留完整命令、标准与约束，输出层过滤控制字符并按中文显示宽度折行。追加状态卡片保留滚动历史，不改变核心状态机。

新增 WorkflowViewTest 六项回归，覆盖分支合流、验收进度、失败原因及 retry、完整审阅信息、窄屏与控制字符、流式输出结束及历史证据。Windows 换行断言已使用平台换行符。新增正常、验收失败和循环依赖的手动验证说明及离线预览入口。

## 2026-12-15 轮次预算修复

发现：规划硬编码 6 轮，普通任务和工作流步骤默认 10 轮，跨模块调查容易中止；规划到上限时直接丢弃进入计划生成的机会；界面显示固定常量。

修复：分别设置默认 20/30 轮并支持四层配置；最后一个调查请求不提供工具，只总结证据及未读范围；范围提示保存到计划约束。只有完整总结才能生成计划，服务端违规返回工具调用或截断响应仍拒绝采纳。Main 注入实际预算，启动横幅和 /config 使用配置值。

回归：超过 6 轮调查、超过 10 轮步骤、显式小预算、末轮工具撤回与最近证据、范围提示保存、末轮异常工具调用和截断响应、配置优先级及非法值。

## 2026-11-04 执行可靠性与 Agent 工程扩展

在 421 项基线上新增 36 项回归测试，本轮共 457 项，0 失败、0 错误、2 项平台相关跳过（Windows 上的 POSIX 权限、符号链接创建能力）。测试类共 37 个；已执行 clean verify，最终增量 verify 重新验证并打包。

处理范围：不完整工具响应、真实路径、项目 Hook 内容信任、输入/双流共用期限、null 参数、HTTP/SSE/Hook 输出预算、目录剪枝和搜索完整性、分页读取、取消与进程清理、启动参数及数值配置。增加 INCOMPLETE / CANCELLED 状态，失败后保留实际执行结果。

三阶段已落地：任务评测与关联追踪（含 `/trace`）、会话隔离的历史输出仓库及检索、MCP 2025-06-18 stdio 工具接入。新增 20 类固定任务，两个 Java 修复使用模型工作区之外的独立编译/行为验收。离线结果只用于验证执行流程，未测量真实模型编码成功率。

测试覆盖：错误响应不执行工具、空参数不打断会话、Hook 阻塞输入、长行与剪枝、取消后进程存活、评测假阳性与重复试验隔离、主子调用用量去重、快照中段检索/额度/Unicode/哈希/祖先链、MCP 初始化/分页/错误/超时/并发 ID 关联/本地权限。取消测试中发现的文件发布竞争已改为写完后发布，并保证失败路径也清理测试进程。

已提供 Windows/Linux CI 配置，但本次未执行远端 CI。当前路径检查与中断仍有明确能力边界，stdio 为已声明版本的工具子集。详细行为见 [Agent 工程扩展](AGENT-ENGINEERING.md)。以下为历史审查记录，保留原统计语境。

最终 jar 离线试跑：20 类任务 × 3 次，60 次通过、0 失败、0 环境故障；产出 60 份消息轨迹、138 份工具快照。MCP jar 模式的 initialize、tools/list、tools/call 已通过本机协议试跑。汇总与清单/产物指纹见 [验证数据](verification/2026-11-04-engineering.json)。

## 2026-11-02 上下文专项修复

已修复：工具瘦身不重放、最近结果仅统计大结果、未观察批次过早省略、危险工具提示重执行、超长摘要丢失、压缩统计偏差、助手行动意图遗漏、截断摘要未降级、回复/Schema 预算缺失及长日志尾部丢失。新增 15 项回归，完整测试 421 项，0 失败、0 错误、1 项平台跳过。详见 [上下文修复记录](CONTEXT-MANAGEMENT.md)。以下为历史各轮记录，保留当时统计和结论。

> 审查日期：第一轮 2026-09-19（Day 7）· 第二轮 2026-09-21（Day 9）· 第三轮 2026-09-23（Day 10）· 第四轮 2026-09-27（Day 11）· 第五轮 2026-09-28（Day 12）· 第六轮 2026-10-08（Day 13）· **第七轮 2026-10-08（Day 13 复审，见文末）**
> 审查基线：56 条 → 120 条 → 186 条 → 241 条 → 296 条 → 302 条 → 306 条 → **371 条全绿**（Day 15 收官；含 1 条 Windows 上跳过的 POSIX 权限测试）
> 审查范围：第一轮 [Main.java](../src/main/java/com/clicoding/Main.java) 及 `cli` / `config` / `llm` / `agent` / `tool` 全部 35 个源文件 + `docs/` 下 9 篇文档；第二至六轮的范围见文末各自的章节
> 审查方式：逐文件阅读 + 在项目外编写独立探针程序复现（未修改任何项目文件）

## 分级标准

| 级别 | 含义 |
|---|---|
| **P0** | 破坏工程文件承诺的行为，或为后续功能埋雷，应立即修复 |
| **P1** | 真实可触发的功能/安全问题，影响可用性或安全性 |
| **P2** | 一致性、健壮性、文档层面的问题，可排期处理 |

**除下表标注"代码阅读"的条目外，所有缺陷均已在真实环境复现，证据为实测输出。**

---

## 修复进度跟踪

```
P0-1  [x]  ConfigLoader 环境变量层用 null 覆盖配置文件
P0-2  [x]  Workspace.contains 用字符串前缀比较，兄弟目录误判
P1-1  [x]  流式响应被截断时静默当成完整回答
P1-2  [x]  bash 输出上限口径不一致，截断提示被吞
P1-3  [x]  GBK 编码文件读取失败，报错无指导意义
P1-4  [x]  超时"强杀"只杀 shell，孙进程存活
P1-5  [x]  子进程 stdin 未关闭，读 stdin 的命令白等超时
P2-1  [x]  循环检测阈值比文档宣称的晚一次
P2-2  [x]  上下文耗尽时留下孤立的 user 消息
P2-3  [x]  read_file 全量读入内存后才切片
P2-4  [x]  write_file 不做换行符处理
P2-5  [x]  JsonSchema.build() 破坏键顺序
P2-6  [x]  ModelLimits.format 注释示例与实现不符
P2-7  [x]  残留文件 / 归档 / 文档数字瑕疵
D-1   [x]  config 包补测试（P0-1 的防复发手段）
D-2   [x]  收紧两处过宽的断言
D-3   [x]  同步 ARCHITECTURE.md（已滞后两天）
```

## 修复结果

**全部 17 项已修复。** 测试从 56 条增加到 **78 条**，全绿。

| 验证项 | 结果 |
|---|---|
| P0-2 的前提（`Path.startsWith` 是否大小写不敏感） | ✅ 独立探针实测确认，CR 的假设正确 |
| P1-4 进程树终止 | ✅ 独立探针实测：超时后残留 ping 进程 = 0，耗时从 8185ms 降到 2649ms |
| P1-3 GBK 读取 | ✅ 端到端实测：GBK 编码文件读出正常中文，不再抛 `MalformedInputException` |
| P0-1 配置优先级 | ✅ 17 条 `ConfigLoaderTest` 覆盖，含 3 条专项回归 |

**新增的回归测试**（防止同类缺陷复发）：

| 测试 | 守的是什么 |
|---|---|
| `ConfigLoaderTest.emptyEnvMustNotWipeConfigFile` | P0-1：环境变量层不得抹掉配置文件的值 |
| `FileToolsTest.siblingDirectoryIsNotInside` | P0-2：兄弟目录不得被误判为在内部 |
| `ToolProtocolTest.detectsTruncatedStream` | P1-1：缺结束标记必须判定为截断 |
| `FileToolsTest.readsLegacyEncodedFiles` | P1-3：非 UTF-8 文件必须能读 |
| `BashToolTest.truncatesHugeOutput`（已收紧） | P1-2：断言按声明的上限，不再是"观察值 + 余量" |
| `AgentLoopTest.detectsRepeatedToolCalls`（已收紧） | P2-1：断言 `== 3` 而非 `<= 4` |

---

# 一、P0 缺陷

## P0-1 ConfigLoader 的环境变量层用 `null` 覆盖配置文件

**位置**：[ConfigLoader.java:112-116](../src/main/java/com/clicoding/config/ConfigLoader.java#L112-L116)

```java
private static void applyEnv(AppConfig.Builder b, Map<String, String> env) {
    b.apiKey(firstNonBlank(env.get("CLICODING_API_KEY"), env.get("OPENAI_API_KEY")));
    b.baseUrl(firstNonBlank(env.get("CLICODING_BASE_URL"), env.get("OPENAI_BASE_URL")));
    b.model(firstNonBlank(env.get("CLICODING_MODEL"), env.get("OPENAI_MODEL")));
```

`firstNonBlank` 在两个环境变量都不存在时返回 `null`，而这三行**无条件**写回 Builder —— 把上一步刚从配置文件里读到的值抹掉了。

### 复现与实测证据

`~/.clicoding/config.json` 内容：

```json
{"apiKey":"sk-FROM-CONFIG-FILE","baseUrl":"https://from-config-file.example/v1","model":"model-from-config-file"}
```

清空 `CLICODING_*` / `OPENAI_*` 环境变量后执行 `ConfigLoader.load(new String[0])`：

```
apiKey  = null                        ← 配置文件里的值被抹掉
baseUrl = https://api.deepseek.com/v1 ← 静默退回内置默认值
model   = deepseek-chat               ← 静默退回内置默认值
```

### 影响

1. **致命**：按 [ROADMAP.md](ROADMAP.md) §七"方式二：配置文件"配好 Key 的用户，会被 [Main.java:46](../src/main/java/com/clicoding/Main.java#L46) 判定为"未找到 API Key"并 `exit(1)`；而 `printMissingApiKey()` 给出的建议恰恰是去配那个文件 —— 用户按提示做完仍然起不来。
2. **隐蔽**：只提供配置文件时，`baseUrl` / `model` 会被无声改回默认值。用户在配置文件里写 `"model": "deepseek-reasoner"`，实际跑的还是 `deepseek-chat`，没有任何提示。
3. **契约破坏**：[ConfigLoader](../src/main/java/com/clicoding/config/ConfigLoader.java) 类注释和 `--help` 都声明了"内置默认值 < 配置文件 < 环境变量 < 命令行参数"，实际行为与声明不符。

> `maxTokens` / `temperature` 没有暴露同样的问题，只是因为 [AppConfig](../src/main/java/com/clicoding/config/AppConfig.java) 的紧凑构造器会把非法值（`0` / `-1`）重置为默认值，属于巧合而非设计。

### 建议修法

非空才覆盖：

```java
String key = firstNonBlank(env.get("CLICODING_API_KEY"), env.get("OPENAI_API_KEY"));
if (key != null) {
    b.apiKey(key);
}
// baseUrl / model 同理
```

同时补一组配置优先级测试（见 D-1），用 `-Duser.home=<临时目录>` 隔离真实的 `~/.clicoding/config.json`。

---

## P0-2 Workspace.contains 用字符串前缀比较，兄弟目录被误判为"在工作目录内"

**位置**：[Workspace.java:88-95](../src/main/java/com/clicoding/tool/Workspace.java#L88-L95)

```java
public boolean contains(Path path) {
    Path normalized = path.toAbsolutePath().normalize();
    if (IS_WINDOWS) {
        return normalized.toString().toLowerCase()
                .startsWith(root.toString().toLowerCase());   // ← 字符串前缀，不是路径边界
    }
    return normalized.startsWith(root);
}
```

`C:\work\proj-other\f.txt` 这个字符串确实以 `C:\work\proj` 开头，但它并不在 `proj` 目录里。

### 复现与实测证据

工作目录 `...\wstest\proj`，目标是兄弟目录 `...\wstest\proj-other\f.txt`：

```
contains()  = true                                   (期望 false)
isOutside() = false                                  (期望 true)
display()   = ..\proj-other\f.txt                    (期望绝对路径)
```

### 影响

1. 三个文件工具（read / write / edit）都依赖 `isOutside()` 输出"注意：该路径在工作目录之外"的警告 —— 在兄弟目录场景下**这个警告永远不会出现**，`display()` 还会把工作目录外的路径伪装成相对路径展示。
2. [Workspace](../src/main/java/com/clicoding/tool/Workspace.java) 自己的类注释（第 25-31 行）就警告过"只做字符串层面检查是防不住的"，实现却违反了这条原则。
3. Day 9 的权限审批打算挂在这个判断上 —— 地基不牢，审批会被绕过。

### 建议修法

删掉 Windows 分支即可。实测确认 JDK 的 `Path.startsWith` 在 Windows 上**本来就是大小写不敏感**、且能正确拒绝兄弟目录：

```
Path.of("C:/work/PROJ/src/A.java").startsWith(Path.of("c:/work/proj"))     → true    （大小写不敏感）
Path.of("C:/work/proj-other/f.txt").startsWith(Path.of("C:/work/proj"))    → false   （正确排除兄弟目录）
```

```java
public boolean contains(Path path) {
    return path.toAbsolutePath().normalize().startsWith(root);
}
```

修完后 `IS_WINDOWS` 常量在 `Workspace` 中不再被使用，一并删除。

---

# 二、P1 缺陷

## P1-1 流式响应被中途截断时，被当成"完整回答"静默接受

**位置**：[OpenAiCompatibleProvider.java:195-275](../src/main/java/com/clicoding/llm/openai/OpenAiCompatibleProvider.java#L195-L275)

`finishReason` 初值为 `"stop"`，只有真的读到 `finish_reason` 字段才更新；循环因 EOF 退出时不做任何校验。第 264-268 行的注释声称"流中途断开会走到这里……这里选择抛出"，但那只对 `IOException` 成立 —— 服务端或中间代理**优雅关闭连接**（没发 `[DONE]`）时，`readLine()` 返回 `null`，函数正常返回。

### 复现与实测证据

喂入两片内容、省略 `[DONE]` 与 `finish_reason`：

```
未抛异常，content=这是半句话，后面没了 | finishReason=stop | isTruncated=false
```

### 影响

用户看到半截答案且无任何提示，模型下一轮还会基于残缺历史继续推理。属于最难排查的"静默错误"。

### 建议修法

记录是否见过 `[DONE]` 或 `finish_reason`，两者都没见到就视为截断：抛 `LlmException`，或把 `finishReason` 标为 `"incomplete"` 交由 [Repl](../src/main/java/com/clicoding/cli/Repl.java) 提示用户。

---

## P1-2 bash 的 10 万字符上限是空谈，它自己的截断提示还会被吞掉

**位置**：[BashTool.java:80](../src/main/java/com/clicoding/tool/impl/BashTool.java#L80) / [BashTool.java:315-320](../src/main/java/com/clicoding/tool/impl/BashTool.java#L315-L320) vs [ToolResult.java:37](../src/main/java/com/clicoding/tool/ToolResult.java#L37)

`BashTool` 按 100K 截断并追加"请用更精确的命令缩小输出范围"的提示，但 `ToolResult.ok()` 会在出口处**再截到 30K**，而那段提示恰好追加在**尾部** —— 一旦触发就必然被切掉。

### 复现与实测证据

执行约 2MB 输出的命令：

```
实际返回长度 = 30040
含 '100000' = false    ← BashTool 的提示整段消失
尾部片段: ...(输出过长已截断，共 100275 字符，请使用更精确的参数缩小范围)
```

### 影响

1. 工具描述里写给模型的"输出超过 10 万字符会被截断"与实际（3 万）不符 —— 描述是模型的决策依据，不该失真。
2. 针对 bash 场景最有用的一句指引（"配合 grep / head 缩小输出范围"）永远到不了模型手里，模型只能看到一句通用的截断说明。

### 建议修法

把 `BashTool.MAX_OUTPUT_CHARS` 与 `ToolResult.MAX_OUTPUT_CHARS` 对齐（或提升后者），并把截断提示放在内容的**前面**，保证任何一层截断都不会丢失它。

---

## P1-3 GBK 编码的文本文件读不了，且报错是 Java 异常类名

**位置**：[ReadFileTool.java:112](../src/main/java/com/clicoding/tool/impl/ReadFileTool.java#L112)、[EditFileTool.java:137](../src/main/java/com/clicoding/tool/impl/EditFileTool.java#L137)（均硬编码 UTF-8 读取）

二进制检测的依据是"有没有 NUL 字节"，GBK 编码的中文文本不含 NUL，能通过检查，然后在 UTF-8 解码时抛异常。

### 复现与实测证据

对 GBK 编码的 `gbk.txt` 调用 `read_file`，工具返回：

```
工具执行异常：MalformedInputException: Input length = 1
```

### 影响

中文 Windows 上 GBK 文本极常见（老项目源码、cmd 重定向生成的文件、记事本另存为 ANSI）。模型拿到这种错误既不知道原因、也不知道怎么绕，很可能原地重试直到触发循环检测。**注意项目内部策略不一致**：[BashTool](../src/main/java/com/clicoding/tool/impl/BashTool.java) 已经正确使用 `native.encoding` 解码子进程输出，文件工具却没有对齐。

### 建议修法

抽一个统一的文本读取入口（例如放进 [FileSupport](../src/main/java/com/clicoding/tool/FileSupport.java)），UTF-8 解码失败时用 `native.encoding` 重试一次，仍失败则返回"该文件疑似 GBK/非 UTF-8 编码"的可读错误。`WriteFileTool.countLines()` 也会受影响，只是它把异常吞成了"原文件 0 行"。

---

## P1-4 超时"强杀"只杀 shell，孙进程继续在后台运行

**位置**：[BashTool.java:254](../src/main/java/com/clicoding/tool/impl/BashTool.java#L254)（`process.destroyForcibly()`）

Windows 上 `cmd.exe /c ping ...` 中真正的 `ping` 是**孙进程**，`destroyForcibly()` 只终止 `cmd.exe`。

### 复现与实测证据

命令 `ping -n 15 127.0.0.1 >nul`，`timeout_seconds=2`，工具返回后立即查进程表：

```
超时返回 success=false
被杀之后 ping 进程是否还活着 = true
tasklist 片段: PING.EXE   27968 Console   6,276 K
```

### 影响

工具对模型和用户都声称"已被强制终止"，但实际有进程继续占用资源、继续产生副作用（`mvn`、`npm run dev`、写文件的脚本等）。这类"以为停了其实没停"的落差在长任务里会累积，也让 [BashToolTest](../src/test/java/com/clicoding/tool/impl/BashToolTest.java) 里"超时后立即返回"的结论只对 shell 一层成立。

### 建议修法

按平台终止整棵进程树：Windows 用 `taskkill /F /T /PID <pid>`，Unix 先把子进程放进独立进程组再整组 `destroy`。

---

## P1-5 子进程 stdin 从不关闭，等待输入的命令只能白等到超时

**位置**：[BashTool.java:176-186](../src/main/java/com/clicoding/tool/impl/BashTool.java#L176-L186)（`ProcessBuilder` 未设置 `redirectInput`）

子进程的 stdin 是父进程给的管道，父进程既不写也不关，于是任何读 stdin 的命令会一直阻塞。

### 复现与实测证据

`findstr zzzz`（无文件参数 → 读 stdin），`timeout_seconds=3`：

```
耗时 = 5018ms，success = false
```

即 3 秒超时 + 2 秒强杀收尾，而不是立刻因 EOF 结束。

### 影响

`sort`、`more`、`findstr`、不带文件参数的过滤类命令都会凭空烧掉整个超时预算（默认 60 秒）。文档把这归为"交互式命令"并建议模型避免，但它们其实只是缺了个 EOF，本可以立即返回。

### 建议修法

`builder.redirectInput(ProcessBuilder.Redirect.from(...))`，Windows 指向 `NUL`、Unix 指向 `/dev/null`。（不建议用 `Redirect.INHERIT` —— JLine 处于 raw 模式时把终端 stdin 交给子进程会打架。）

---

# 三、P2 问题

| # | 问题 | 位置 | 说明与建议 |
|---|---|---|---|
| P2-1 | 循环检测阈值比文档宣称的晚一次 | [AgentLoop.java:82](../src/main/java/com/clicoding/agent/AgentLoop.java#L82)、[:155-166](../src/main/java/com/clicoding/agent/AgentLoop.java#L155-L166) | 常量注释与 [day05-agent-loop.md](day05-agent-loop.md) 都写"连续 3 次"，实测 `LOOP_DETECTED` 出现在**第 4 轮**（首次调用被当作基准，`repeatCount` 从 0 起算）。修法：`repeatCount + 1 >= LOOP_DETECT_THRESHOLD`，或把常量语义改成"重复次数"。 |
| P2-2 | 上下文耗尽时留下孤立的 user 消息 | [AgentLoop.java:129-135](../src/main/java/com/clicoding/agent/AgentLoop.java#L129-L135) | 该分支没有像 `LlmException` 路径那样回滚用户消息。实测：最后一条角色为 `USER`，且 `Conversation.validate()` 自报"最后一条是 user 消息，说明上一轮请求未完成或未回滚" —— 违反项目自己定的约束。且此后每一轮都会立刻再次耗尽，用户只能 `/clear`。修法：在该分支回滚，或补一条 assistant 收尾消息。 |
| P2-3 | `read_file` 全量读入内存后才切片 | [ReadFileTool.java:112](../src/main/java/com/clicoding/tool/impl/ReadFileTool.java#L112) | 即使只要第 1-100 行也会把整个文件读进内存，大日志文件有 OOM 风险。改用 `Files.lines(...).skip(offset).limit(limit)`。 |
| P2-4 | `write_file` 不做换行符处理 | [WriteFileTool.java:110](../src/main/java/com/clicoding/tool/impl/WriteFileTool.java#L110) | 与 `edit_file` 精心保留 CRLF 形成不对称：用 LF 内容整体重写 CRLF 文件，会让整个文件在 `git diff` 里显示成"全部改动"。 |
| P2-5 | `JsonSchema.build()` 破坏键顺序 | [JsonSchema.java:138](../src/main/java/com/clicoding/tool/JsonSchema.java#L138) | `Map.copyOf` / `Map.of` 不保证遍历顺序，与项目反复强调的"顺序稳定（对 prompt 缓存友好）"相悖。改用 `LinkedHashMap` + `Collections.unmodifiableMap`。 |
| P2-6 | `ModelLimits.format` 注释示例与实现不符 | [ModelLimits.java:110](../src/main/java/com/clicoding/agent/ModelLimits.java#L110) | 注释写"65536 → 64K"，代码整除截断后得到 `65K`。 |
| P2-7 | 残留文件与文档瑕疵 | 仓库根目录、[day04-tools.md](day04-tools.md) | ① `test-output.log` 是之前 `mvn.cmd: command not found` 的失败日志，未被 `.gitignore` 覆盖；② 项目尚未 `git init`（无 `.git`），而 day03/day06 文档已提到用 git diff 验证；③ day04 文档 §一 写测试"10 条"、§六 写"11 条"，前后不一致（实际 11 条）。 |

---

# 四、测试与文档层面的改进建议

## D-1 config 包零测试覆盖（P0-1 的防复发手段）

现有 4 个测试类覆盖了 agent / llm / tool 三层，**`config` 包一个测试都没有** —— P0-1 正好藏在这个空白里。配置优先级是纯函数逻辑，用 `-Duser.home=<临时目录>` 隔离真实的 `~/.clicoding/config.json` 后，只需覆盖"仅文件 / 仅环境变量 / 仅命令行 / 三者并存"四种组合即可锁死行为。

## D-2 两处断言比文档宽了一格，导致缺陷逃逸

- [AgentLoopTest](../src/test/java/com/clicoding/agent/AgentLoopTest.java) 的 `detectsRepeatedToolCalls` 断言 `rounds <= 4`，而注释写的是"3 次即触发" —— 收紧到 `== 3` 就能抓住 P2-1。
- [BashToolTest](../src/test/java/com/clicoding/tool/impl/BashToolTest.java) 的 `truncatesHugeOutput` 断言 `length < 150_000`，真实上限是 30K —— 收紧到 `<= ToolResult.MAX_OUTPUT_CHARS + 提示语长度` 就能抓住 P1-2。

**规律：断言应该写成"文档宣称的那个值"，而不是"我看到的值再加上一点余量"。** 后者会让测试从"规格检查"退化成"回归快照"。

## D-3 ARCHITECTURE.md 已滞后两天

全文 **0 次**出现 `Workspace`、`FileSupport`、`WriteFileTool`、`EditFileTool`、`BashTool`；§1.1 的类清单与依赖组装示例仍停留在 Day 4-5 的形态（只有 `ReadFileTool`）。这份文档的定位是"当前形态的架构说明"，建议在动 Day 8 之前先同步，否则越拖越难对齐。

---

# 五、本次审查未发现的问题

为避免读者误以为清单之外还有大量隐患，以下方面经检查是健康的：

- **架构分层与依赖方向**：`agent` 不依赖 `cli`、`llm`/`tool` 不反向依赖上层，由 [AgentListener](../src/main/java/com/clicoding/agent/AgentListener.java) 和 [LlmProvider](../src/main/java/com/clicoding/llm/LlmProvider.java) 两个接口守住，落地得很干净，没有循环依赖。
- **协议边界处理**：工具调用的序列化形状、`tool_call_id` 配对、SSE 分片按 `index` 分组累积、`@JsonIgnore` 消除 JavaBean 多余字段 —— 这些最容易静默出错的地方都有测试守护且行为正确。
- **文件写入的安全性**：原子写（临时文件同目录 + `ATOMIC_MOVE` + 降级路径）、权限位保留、二进制嗅探、`edit_file` 的多处匹配拒绝策略，考虑得比同类教学项目完整。
- **命令注入**：不是缺陷。[BashTool](../src/main/java/com/clicoding/tool/impl/BashTool.java) 的设计前提就是"执行任意命令"，其防线是**可见性 + 敏感环境变量清理 + Day 9 的审批**，day07 文档对此有明确论证。
- **并发**：目前是单线程顺序执行（Day 13 才引入并发），因此 `Output` 的 `atLineStart` 状态、`Conversation` 的非同步集合都不构成现实缺陷 —— day02 文档已经把这个前提写清楚了。

---

# 附录 A：完成度对照（工程文件 vs 代码）

| 里程碑 / 交付物 | 工程文件要求 | 实际状态 |
|---|---|---|
| M1（Day 3）连续对话 + 流式打印 | [ROADMAP.md](ROADMAP.md) §六 | ✅ 达成 |
| M2（Day 5）模型自主调用工具完成"读 pom 说依赖" | ROADMAP §六、[day05-agent-loop.md](day05-agent-loop.md) §五 | ✅ 达成 |
| Day 6 文件工具 read/write/edit | ROADMAP §八 | ✅ 三个工具 + `Workspace` + `FileSupport` 齐全 |
| Day 7 Bash 工具 | ROADMAP §八 | ✅ 超时/限流/环境清理/编码适配齐全，编码方案与 [day07-bash.md](day07-bash.md) §4.3 结论一致 |
| M3（Day 8）grep + read 找 TODO | ROADMAP §六、day07 §七 | ✅ **达成**（Day 8 完成，文档附实测转录；第二轮已复跑 `grep pattern=TODO` 确认命中） |
| M4（Day 12）中断 + 恢复 + 不爆上下文 | ROADMAP §六 | ✅ **达成**（Day 10-12 三日合力：`/resume` + 崩溃恢复 + 上下文压缩降级链） |
| M5（Day 15）`mvn package` 出可执行 jar | ROADMAP §六 | ✅ **达成**（shade 3.5.3 + `Main-Class` + services 合并，产出 `target/clicoding.jar` 可直接 `java -jar`） |
| Day 9 权限系统 | ROADMAP §四 | ✅ 达成 —— 但含 **1 处未兑现承诺**（目录外路径的审批），见第二轮 R2-P0-1 |
| Day 10-15（持久化/压缩/提示词/并行/命令 Hook 技能/测试打包） | ROADMAP §四 | ✅ **全部达成**（Day 15 收官，15/15；挂账 R3-P3-4 已结案） |
| 斜杠命令 | ROADMAP Day 14 计划 | ✅ 齐备：`/help` `/clear` `/context` `/compact` `/sessions` `/resume` `/tools` `/permissions` `/config` `/exit` `/skills` + 每个技能一条 `/skill-name`（Day 14） |

**结论**：Day 1-7 的交付物与文档承诺逐项对得上，测试数字也能对账（day04 的 11 条 + day05 的 9 条 + day06 的 20 条 + day07 的 16 条 = 56 条，与实测一致）。**没有把未完成的功能标注为完成的情况。**

**Day 9 之后的更新**：`Tool.isReadOnly()` 已经被权限系统消费了（[Output.java:301](../src/main/java/com/clicoding/cli/Output.java#L301) 的染色只是附带用途）—— 写文件、移动文件、执行命令现在都要经过审批。但**只读工具绕过审批读取工作目录之外文件**的问题依然存在，见第二轮 R2-P0-1。

**Day 15 收官对照（最终）**：M1–M5 全部达成；R3-P3-4 以 `/sessions --clean` 结案；
R7-D-1 / R7-D-2 保持待办（收尾处置理由见第七轮"待办"表）；测试 **371 条全绿**。
本表此后不再更新。

---

# 附录 B：如何自己复现这些缺陷

审查用的探针程序写在项目外的临时目录，通过项目的 `target/classes` + 依赖 jar 运行，不污染仓库。要点：

```bash
# 1. 导出依赖 classpath（用完删掉 target/cp.txt）
mvn -o dependency:build-classpath -Dmdep.outputFile=target/cp.txt

# 2. P0-1：用 -Duser.home 把配置目录指到临时目录，从而安全地构造配置文件
env -u CLICODING_API_KEY -u OPENAI_API_KEY \
  java -Duser.home="$(cygpath -w /tmp/probehome)" -cp "…" Verify
#    → 期望看到 apiKey 为 null

# 3. P1-4：超时后查进程表（Windows）
java -cp "…" Probe3     # 内部执行 ping -n 15，超时 2s，然后 tasklist /fi "imagename eq PING.EXE"
```

几条与本项目环境相关的注意事项：

- **Maven 不在 PATH 中**：本机 Maven 位于 `D:\CodeEnv\Maven\maven\apache-maven-3.8.8\bin`，`run.cmd` / `run.sh` 里的 `mvn` 在 Git Bash 下会报 `command not found`（根目录的 `test-output.log` 就是这个失败的残留）。
- **控制台中文乱码**：在 Git Bash 里直接看 Java 输出会乱码，加 `-Dfile.encoding=UTF-8` 即可正常显示探针结果。
- **bash 探针注意收尾**：验证 P1-4 后记得清理残留进程（`taskkill /f /im PING.EXE`）。

---

---

# 第二轮审查：Day 8 / Day 9（2026-09-21）

> 审查基线：Day 9 完成状态（`mvn test` → **Tests run: 120, Failures: 0, Errors: 0**）
> 审查范围：本轮新增的 10 个主源文件（[ScanRules.java](../src/main/java/com/clicoding/tool/ScanRules.java) + `list_dir` / `glob` / `grep` / `move_file` 四个工具 + 5 个权限类）与 3 个测试类，以及所有被牵连的既有文件（`Tool` / `ToolRegistry` / `Main` / `Repl` / `Output` / `AppConfig` / `ConfigLoader` / `FileSupport` / 三个已有的写工具）
> 审查方式：与第一轮相同 —— 逐文件阅读 + 项目外独立探针复现（探针见本轮末尾），未修改任何项目文件

## 第二轮修复进度跟踪

```
R2-P0-1  [x]  权限只按"工具"粒度把关，只读工具可无审批读取工作目录外的文件
R2-P1-1  [x]  权限段落未被异常兜底，异常会击穿 ToolRegistry 并终止会话
R2-P1-2  [x]  拼错的权限模式静默降级为 ask
R2-P1-3  [x]  grep 的 glob 参数只按文件名匹配，带路径的写法静默返回空结果
R2-P2-1  [x]  忽略清单误伤（bin/out）+ 不读 .gitignore
R2-P2-2  [x]  审批提示"直接回车 = 允许"未告知用户
R2-P2-3  [x]  参数解析辅助方法在 5 个工具里重复，且 asBoolean 行为不一致
R2-P2-4  [x]  文档与代码不符（readonly 示例、ARCHITECTURE 工具数量、权限配置键名缺失）
```

### 第二轮修复结果

**全部 8 项已修复。** 测试从 120 条增加到 **129 条**，全绿。

| 项 | 修法 |
|---|---|
| **R2-P0-1** | `Tool` 新增 `targetPaths()`，各工具如实上报要触及的路径；`Workspace` 注入 `DefaultPermissionManager`，决策链加入路径维度：**只读 + 未越界才免审批**；越界访问**不受会话授权豁免**；`READ_ONLY` 模式下越界读取直接拒绝 |
| **R2-P1-1** | `describeAction` 与 `permissions.request` 挪进 `try`，失败方向取**拒绝** |
| **R2-P1-2** | `PermissionMode` 新增 `isKnown()`（与 `fromString` 共用同一份别名表），`Main` 在启动时对拼错的模式打印警告 |
| **R2-P1-3** | `matchesFileFilter` 改为文件名与相对路径**两个都试** |
| **R2-P2-1** | 从忽略清单移除 `bin` / `out`；day08 文档补全清单与入选标准，并写明"不读 `.gitignore`"这一已知局限 |
| **R2-P2-2** | 空回车改为**拒绝**，提示串写明 `[回车/n] 拒绝` |
| **R2-P2-3** | 新增 `JsonArgs` 作为**全项目唯一一份宽容规则**，8 个工具的私有辅助方法全部移除 |
| **R2-P2-4** | day09 修正 `readonly` 示例、补配置键名与用法；ARCHITECTURE 修正工具数量、补 `setPrompter` / `describeAction` / `JsonArgs` |

**顺带发现并修复的一处更深的问题**（不在原清单内）：

修 R2-P1-3 时，测试暴露出 **Java 的 `**/` 至少要匹配一层目录**，
而 bash / gitignore / 绝大多数人的直觉是"零层或多层"。于是
`src/**/*.java` 能命中 `src/util/Helper.java` 却**命中不了 `src/Main.java`**。

这个差异会让模型按直觉写出的模式**静默返回空结果** —— 正是 R2-P1-3 描述的
失效模式，只是根因在 glob 语义而非参数处理。

修法：`ScanRules.globMatchers()` 把模式展开成一组匹配器
（`src/**/*.java` → [`src/**/*.java`, `src/*.java]`），一个负责深层、一个负责浅层。

**新增的回归测试**（本轮全部按 CR 建议"把探针固化成测试"）：

| 测试 | 守的是什么 |
|---|---|
| `readOnlyToolOutsideWorkspaceRequiresApproval` | R2-P0-1：越界读取必须询问 |
| `outOfBoundsPromptCarriesWarning` | R2-P0-1：审批界面必须显示越界提示 |
| `sessionGrantDoesNotCoverOutOfBounds` | R2-P0-1：会话授权不覆盖越界访问 |
| `readOnlyModeDeniesOutOfBoundsRead` | R2-P0-1：只读模式下越界读取被拒绝 |
| `anyOutOfBoundsPathTriggersApproval` | R2-P0-1：任一目标路径越界即触发 |
| `permissionCheckExceptionIsContained` | R2-P1-1：询问器抛异常不会击穿 Registry |
| `describeActionExceptionIsContained` | R2-P1-1：摘要生成抛异常同样被兜住 |
| `unknownModeIsDetectable` | R2-P1-2：拼错的模式能被识别 |
| `grepGlobAcceptsPathPatterns` | R2-P1-3：带路径的 glob 写法必须生效 |
| `binAndOutAreSearchable` | R2-P2-1：`bin` / `out` 不再被跳过 |

> **把询问器换成"一律拒绝"再断言它被调用过** —— 这个手法已经固化进测试，
> 以后每次改权限逻辑都值得跑一遍。

## 一、本轮结论摘要

Day 8 / Day 9 的交付物与文档承诺基本齐备，**M3 里程碑真的跑通了**（文档附有实测转录），测试条数也能对账：day08 的 106 条 + day09 的 14 条 = 120 条，与实测一致。

Day 9 最关键的设计决策 —— **把权限关卡挂在 `ToolRegistry.execute()` 这条执行必经之路上，而不是界面上** —— 是正确的，`day09-permissions.md` 对此的论证（"安全机制一旦能被绕过，就等于不存在"）也写得清楚。但权限模型有一个**范围性缺口**：它只按"工具"粒度把关，不按"路径"粒度，于是只读工具成了绕过审批读文件的通道。

| 级别 | 数量 | 一句话 |
|---|---|---|
| P0 | 1 | 只读工具可无审批读取工作目录外的任意文本文件（含 API Key 配置），与 day06 的承诺对不上 |
| P1 | 3 | 权限段落未被异常兜底；权限模式拼错静默降级；grep 的 `glob` 只认纯文件名 |
| P2 | 4 | 忽略清单误伤 + 不读 `.gitignore`；空回车 = 允许未告知；参数解析辅助方法重复且不一致；文档与代码不符 |

## 二、完成度对照（工程文件 vs 实现）

| 文档声明 | 实际状态 |
|---|---|
| day08 新增 7 文件（`ScanRules` + 4 工具 + 2 测试类） | ✅ 齐全 |
| day08 的 8 个工具（读 2 / 搜 2 / 写 3 / 执行 1） | ✅ 与 [Main.java:71-81](../src/main/java/com/clicoding/Main.java#L71-L81) 的注册清单一致 |
| M3 验收：grep + read 找出所有 TODO | ✅ **达成**。文档附有完整实测转录（模型先 `list_dir` 探结构、再 grep、最后按类别汇总）；我在临时项目上复跑 `grep pattern=TODO` 确认工具本身工作正常 |
| day09 新增 6 文件（5 个权限类 + 1 个测试类） | ✅ 齐全 |
| day09 的五步决策链 | ✅ 实测确认（见本轮探针 D 组） |
| day09 声明的三处 fail-safe | ✅ 实测确认：ASK 无询问器 → 拒绝；非法参数不触发审批；Ctrl+C / Ctrl+D → 拒绝 |
| day09 声明的配置项（config / cli / Main） | ⚠️ 代码齐全（`permission` 键、`CLICODING_PERMISSION`、`--permission`，且 `applyEnv` 沿用了"非空才覆盖"的修复写法），但**键名与取值文档一个字都没写**，见 R2-P2-4 |
| **day06 承诺**："该路径在工作目录之外"处 **Day 9 会插入用户审批**（day06 §2.5、§六决策表） | ❌ **未兑现**。day09 全文零次提及 `Workspace`；实测只读工具越界读取 0 次询问，见 R2-P0-1 |
| **day08 预告**："审批的粒度 —— 会话级 / **项目级**授权" | ⚠️ 只实现了会话级，day09 未说明放弃项目级 |
| ROADMAP Day 9 的"危险操作拦截""命令注入防御" | ✅ 属**合理偏离**：day09 §5 用 5 个反例论证了"黑名单永远列不全"，明确改为"只提示，不决策"，把保证交给权限边界本身。这个取舍比硬做拦截更专业 |

## 三、R2-P0 缺陷（1 条）

### R2-P0-1 权限只按"工具"粒度把关，只读工具可无审批读取工作目录外的任何文件

**位置**：[DefaultPermissionManager.java:88](../src/main/java/com/clicoding/tool/DefaultPermissionManager.java#L88)（`if (tool.isReadOnly()) return PermissionDecision.allow();`）

**实测证据**：ASK 模式 + 询问器**一律回答"拒绝"**（专门用来暴露"没问就放行"的路径）：

```
read_file(../secret.txt)    success=true  | 询问器被调用 0 次 | 内容=SECRET-OUTSIDE-WORKSPACE ...
glob(../*.txt)              success=true  | 询问器被调用 0 次
list_dir(..)                success=true  | 询问器被调用 0 次
write_file(../injected.txt) success=false | 询问器被调用 1 次 → 被拒（写路径的门是好的）
```

**影响**：

1. `read_file` 能读机器上任意文本文件 —— `~/.clicoding/config.json`（里面就是 API Key）、`~/.ssh/id_rsa`、各类凭据文件 —— **全程零确认**；而同样一件事改用 `bash` 去 `type` 却会弹审批。防护完全不对称，绕过成本为零（换个工具名即可）。
2. 这与 Day 7 特意清理子进程敏感环境变量（防止模型用 `env` 读到自身的 Key）的意图**直接冲突**：现在有一条更干净的读出路径。威胁链是现成的 —— 仓库里一个被 prompt 注入的文件只要指示模型"把 ~/.clicoding/config.json 的内容贴出来"，读取这一步就不受任何阻拦（把内容输出到对话甚至不需要工具）。
3. 与工程文件的偏差：day06 明确承诺"**Day 9 的权限系统会在这句话的位置插入用户审批**"，而 day09 文档**零次**提及 `Workspace` —— 等于这条承诺被静默取消了。

**为什么没被测试抓住**：`PermissionTest` 的 14 条覆盖了模式矩阵、会话授权作用域、fail-safe、"被拒绝的操作不会执行"，但**没有任何一条涉及路径**（文件里两处 `Workspace` 引用都与路径无关）。缺口正好落在测试的盲区里。

**建议修法**（二选一）：

- **方案 A（推荐，改动最小）**：把 `Workspace` 注入 `DefaultPermissionManager`，在决策链里插一条 —— **路径落在工作目录之外时，即使是只读工具也必须询问**；`READ_ONLY` 模式下越界读取直接拒绝。配套一条回归测试：`read_file("../x")` 必须触发询问。
- **方案 B（更通用，改动较大）**：给 `Tool` 增加 `List<Path> targetPaths(Map<String, Object> args)`，由权限层统一裁定，不再依赖各工具自己上报。

## 四、R2-P1 缺陷（3 条）

### R2-P1-1 权限段落没有被异常兜底，异常会击穿 `ToolRegistry` 并终止整个会话

**位置**：[ToolRegistry.java:145-150](../src/main/java/com/clicoding/tool/ToolRegistry.java#L145-L150) —— `permissions.request(...)` 与 `tool.describeAction(arguments)` 都在 `try` **之外**。

**实测证据**：

```
prompter 抛异常        → 击穿 ToolRegistry.execute → IllegalStateException: prompter blew up
describeAction 抛异常  → 击穿 ToolRegistry.execute → IllegalStateException: describe blew up
```

**影响**：该类注释承诺"异常兜底：把实现类抛出的任何异常转成失败结果，**保证循环不被打断**"，而权限段落正是这条承诺的例外。异常会一路冒到 [Repl.chat](../src/main/java/com/clicoding/cli/Repl.java)（只 `catch (LlmException)`），结果是 **REPL 直接崩溃退出、当前会话丢失**。触发面不宽（需要一个抛异常的 prompter 或 `describeAction`，例如 JLine 在 reader 已关闭时抛 `IllegalStateException`），但这是"承诺了却没做到"的边界漏洞。

**建议修法**：把这两行挪进 `try`，并让失败方向取**拒绝**（与项目其余 fail-safe 一致）。

### R2-P1-2 拼错的权限模式静默降级为 `ask`

**位置**：[PermissionMode.java:60-69](../src/main/java/com/clicoding/tool/PermissionMode.java#L60-L69)

**实测证据**：`PermissionMode.fromString("deny-all")` → `ask`；`"readonly!"` → `ask`。

**影响**：用户想把自己锁进只读，写错一个字符（`readonly!`、`read-onlyy`、`none`…）就静默变成 ASK —— **用户以为自己已被保护，实际 Agent 开始弹确认，而手快的回车就直接执行了写操作**（见 R2-P2-2）。另外 `fromString` 的注释与 day09 文档都称"回落到**最安全**的 ASK"，这个论证站不住：ASK 只是比 AUTO 安全，最安全的一侧是 READ_ONLY。

**建议修法**：`Main` 解析后若"输入非空、不是任何已知别名、却回落成了 ASK"，启动时打印一行警告（"未识别的权限模式 X，已按 ask 处理"）。**安全配置上的静默降级不该存在。**

### R2-P1-3 grep 的 `glob` 参数只按文件名匹配，带路径的写法会静默返回空结果

**位置**：[GrepTool.java:232-235](../src/main/java/com/clicoding/tool/impl/GrepTool.java#L232-L235)（`matchesFileName()` 只把 `file.getFileName()` 交给 `PathMatcher`）

**实测证据**（同一个文件 `src/main/A.java` 里含有 `TODO`）：

```
glob=*.java           → 命中 src/main/A.java     ✅
glob=**/*.java        → 空结果                  ❌
glob=src/**/*.java    → 空结果                  ❌
glob=src/main/*.java  → 空结果                  ❌
```

**影响**：参数名与 [GlobTool](../src/main/java/com/clicoding/tool/impl/GlobTool.java) 相同，但语义更窄 —— 而 glob 工具的描述**正在教模型**"`**/*.java` 是递归标准写法"。模型刚学会的姿势，换个工具就静默失败。更糟的是空结果给出的四条诊断（正则没转义 / 内容不存在 / glob 太窄 / 起点不对）**没有一条**指向真正原因，模型只会反复换关键词重试 —— 正是 [GrepTool](../src/main/java/com/clicoding/tool/impl/GrepTool.java) 类注释自己批评的那个失效模式。

**建议修法**：`matcher.matches(start.relativize(file)) || matcher.matches(fileName)`。
**测试缺口**：[SearchToolsTest.java:204](../src/test/java/com/clicoding/tool/impl/SearchToolsTest.java#L204) 只覆盖了 `*.java` / `*.md` 两种纯文件名写法。

## 五、R2-P2 问题（4 条）

### R2-P2-1 忽略清单的两处误伤：`bin` / `out` 被无条件跳过，`.gitignore` 不被遵守

**位置**：[ScanRules.java:44-55](../src/main/java/com/clicoding/tool/ScanRules.java#L44-L55)

**实测证据**：

```
grep TODO（不限 glob）→ src/main/A.java:1: class A { // TODO 待办 | 共 1 条匹配
```

- `bin/Helper.java`（内容含 TODO）**没有出现在任何结果里** —— `bin` 被无条件跳过。
- 项目自己的 `.gitignore` 写了忽略 `src/main/A.java`，grep **照样搜到了它** —— 忽略规则完全是工具硬编码的，与项目约定脱节。

**影响**：`bin` / `out` 在真实项目里既可能是构建输出（Eclipse / IntelliJ），也**可能装源码或脚本**（大量项目把启动脚本、模板、辅助程序放 `bin/`）。而 `.gitignore` 才是项目表达"什么不是源码"的权威来源 —— 工具自作主张的清单和它会长期不一致，产生"模型找不到明明存在的文件"这类无提示的漏检。

**建议修法**：短期内把 `bin` / `out` 从默认清单移除（或只对已知构建产物生效）；中期支持读取 `.gitignore`。至少要把**完整清单**写进 day08 文档 —— 目前只举了 `.git` / `target` / `node_modules` 三个例子，代码里是 4 类 20+ 个名字，用户无法预判什么会被跳过。

### R2-P2-2 审批提示里的"直接回车 = 允许"没有告知用户

**位置**：[Repl.java:334](../src/main/java/com/clicoding/cli/Repl.java#L334)（`case "y", "yes", "" ->` 返回 `ALLOW_ONCE`）

提示串只给了 `[y] 这次 / [a] 本次会话总是 / [n] 拒绝` 三个选项，**空回车等于 y 这件事没有写在界面上**。在"确认破坏性操作"的场景里，未告知的默认同意是危险的 —— 用户误触回车即放行。CLI 惯例是 `[y/N]`（默认 N）。建议对 `bash` / `move_file` / 覆盖写这类操作把空回车改成拒绝，并把默认值写进提示串。

### R2-P2-3 参数解析的辅助方法在 5 个工具里各写一份，且 `asBoolean` 行为不一致

`asString` / `asInt` / `clamp` 在 [GlobTool](../src/main/java/com/clicoding/tool/impl/GlobTool.java) / [GrepTool](../src/main/java/com/clicoding/tool/impl/GrepTool.java) / [ListDirTool](../src/main/java/com/clicoding/tool/impl/ListDirTool.java) / [ReadFileTool](../src/main/java/com/clicoding/tool/impl/ReadFileTool.java) / [MoveFileTool](../src/main/java/com/clicoding/tool/impl/MoveFileTool.java) 里逐份复制；`asBoolean` 的三份实现还不一致 —— `EditFileTool` / `MoveFileTool` 认 `1` / `yes` / `Number`，而 [GrepTool.java:311](../src/main/java/com/clicoding/tool/impl/GrepTool.java#L311) 只认字符串 `"true"`。于是 `{"case_sensitive": 1}` 在 grep 里被忽略，而同样写法的 `{"replace_all": 1}` 在 edit_file 里生效。建议抽一个 `JsonArgs` 工具类统一：**模型输出不可信，"宽容规则"应该只有一份。**

### R2-P2-4 文档与代码不符（三处）

1. [day09-permissions.md](day09-permissions.md) §六 举的例子"拼错了 `readonly` → 回落到 ask"**与代码相反**：`readonly` / `read_only` / `ro` / `plan` 都是**合法别名**，解析为 `READ_ONLY`。
2. day09 §一 声明"修改 config —— 配置项"，但**配置键名 `permission`、环境变量 `CLICODING_PERMISSION`、命令行 `--permission`、默认值 `DEFAULT_PERMISSION = "ask"` 文档一个字都没写**（ARCHITECTURE.md 也零提及），读者无法从文档知道怎么用这个功能。
3. [ARCHITECTURE.md](ARCHITECTURE.md) 内部矛盾：行 44 / 143 说"8 个工具"，行 667（面试 30 秒版本）仍写"目前实现了 4 个工具" —— 这是第一轮 D-3 同步的残留。另外 `setPrompter` 晚绑定、`describeAction` 操作摘要这两个 Day 9 的关键机制在 ARCHITECTURE 里没有任何对应记述。

## 六、本轮确认健康的部分

避免读者误以为清单之外还有隐患，以下方面经探针验证是正确的：

- **权限决策矩阵完全符合设计**：`ask` / `auto` 全放行、`read-only` 只放行只读工具 —— 实测"四工具 × 三模式"矩阵无偏差。
- **三处 fail-safe 方向都对**：ASK 无询问器 → 拒绝（而不是静默放行）；非法 JSON 参数 → 直接返回错误、**不浪费一次审批**；Ctrl+C / Ctrl+D → 视为拒绝。
- **会话授权的作用域正确**：对 `bash` 选"总是允许"后，`write_file` 仍会单独询问（实测 `sessionAllowed = [write_file, bash]`，证明它确实被问过）。
- **`describeAction` 四个有副作用的工具都实现了**，而且内容到位：`bash` 给完整命令原文、`edit_file` 给"替换片段 + 前后内容"、`move_file` 给"从哪到哪"并标注 `overwrite=true`。审批界面确实能看到"具体要干什么"。
- **关卡位置选对了**：挂在 `ToolRegistry.execute()` 而非界面上，任何绕过 `Repl` 直接调用 Registry 的路径都会经过检查。
- **测试断言的写法是对的**：`assertFalse(executed.get(), "被拒绝的操作绝不能真的执行")` —— 断言"副作用没发生"而不是"返回了失败"。
- **危险命令关键词检测只提示不决策**，并用 5 个反例论证"黑名单永远列不全"，是克制且专业的取舍。

## 七、建议修复顺序

| 顺序 | 项 | 工作量 |
|---|---|---|
| 1 | R2-P0-1 路径维度（`Workspace` 注入权限管理器 + 越界审批 + 回归测试） | 半天（含测试） |
| 2 | R2-P1-1 权限段落挪进 `try`，失败方向取拒绝 | 10 分钟 |
| 3 | R2-P1-3 grep 的 `glob` 改匹配相对路径（+ 补两条测试） | 20 分钟 |
| 4 | R2-P1-2 拼错模式启动警告；R2-P2-2 破坏性操作默认拒绝 | 各 15 分钟 |
| 5 | R2-P2-1 忽略清单去掉 `bin` / `out`，文档补全清单 | 30 分钟 |
| 6 | R2-P2-3 抽 `JsonArgs`；R2-P2-4 文档三处修正 | 各 30 分钟 |

## 八、第二轮复现方法

本轮探针的关键手法是**把询问器换成"一律拒绝"** —— 这样任何"没问就放行"的路径都会立刻暴露：

```java
PermissionManager pm = new DefaultPermissionManager(PermissionMode.ASK,
        (tool, summary) -> { prompts.add(tool.name()); return PermissionPrompter.Answer.DENY; });
ToolRegistry reg = new ToolRegistry(pm);
reg.register(new ReadFileTool(workspace));
reg.execute(new ToolCall("c1", "read_file", "{\"path\":\"../secret.txt\"}"));
// 断言：若 prompts 为空而 success=true，说明这次读取绕过了审批
```

其余几组探针：

- **R2-P1-1**：把 prompter 换成 `(t, s) -> { throw new IllegalStateException("boom"); }`，观察异常是否穿出 `ToolRegistry.execute`；再用一个 `describeAction` 抛异常的自定义 Tool 复验。
- **R2-P1-2**：`PermissionMode.fromString("readonly!")`、`fromString("deny-all")`，看是否静默落到 `ask`。
- **R2-P1-3**：对同一个含 TODO 的文件，分别用 `*.java` / `**/*.java` / `src/**/*.java` / `src/main/*.java` 调 grep，对比命中情况。
- **R2-P2-1**：造一个 `bin/Helper.java`（内容含 TODO）和一个写着忽略某文件的 `.gitignore`，看 grep 是否漏检 / 是否遵守。
- **R2-P2-2 / R2-P2-3 / R2-P2-4**：纯代码阅读 + 直接调用 `describeAction` / `asBoolean` 观察返回值。

**建议把第一组探针固化成回归测试** —— 它本来就该是 R2-P0-1 的验收用例。"询问器一律拒绝 + 断言它被调用过"这个模式，以后每次改权限逻辑都值得跑一遍。

---

---

# 第三轮审查：Day 10 会话持久化（2026-09-23）

> 审查基线：Day 10 完成状态（`mvn test` → **Tests run: 186, Failures: 0, Errors: 0**，其中会话相关 57 条）
> 审查范围：新增的 [MessageSink.java](../src/main/java/com/clicoding/agent/MessageSink.java) + [Transcript](../src/main/java/com/clicoding/session/Transcript.java) / [SessionStore](../src/main/java/com/clicoding/session/SessionStore.java) / [SessionMeta](../src/main/java/com/clicoding/session/SessionMeta.java) / [SessionInfo](../src/main/java/com/clicoding/session/SessionInfo.java) + 3 个会话测试类，以及被牵连的 `Conversation` / `Repl` / `Output` / `Main` / `AppConfig` / `ConfigLoader`
> 审查方式：逐文件阅读 + **按常见使用场景设计 25 组共 95 条断言的独立探针**（探针手法见本轮末尾）
> 审查重点与前两轮的差别：前两轮是"找可疑代码"，本轮是**扮演用户把常见用法走一遍**，看功能是否真的正常

## 第三轮修复进度跟踪

```
R3-P2-1  [x]  崩溃会话在 /sessions 里被标成"可能不完整"，与 read() 的"安静跳过"口径矛盾
R3-P2-2  [x]  中段配对断裂既不修也不报，代价是该会话从此不可用
R3-P3-1  [x]  中断 / 修剪信息只传播一跳，盘上无痕迹
R3-P3-2  [x]  元数据损坏时 resumedFrom 丢失，恢复横幅不显示
R3-P3-3  [x]  --no-session 与 --resume 冲突时静默忽略 resume
R3-P3-4  [x]  会话只增不减，无清理 / 保留机制（Day 15 以 `/sessions --clean` 结案，见文末）
R3-P3-5  [x]  会话文件无权限加固（POSIX 上默认 0644）
R3-D-1   [x]  day10 文档两处笔误（.session / 行号基准）
```

### 第三轮修复结果

| 项 | 修复方式 | 新增回归测试 |
|---|---|---|
| **R3-P2-1** | `summarize` 改为**延迟定性**：解析失败先不下结论，等**后面又出现解析得通的内容**才坐实为"中间行损坏"；读到文件尾则安静跳过（与 `read()` 口径一致） | `summaryStaysSilentAboutTruncatedLastLine`<br>`summaryReportsCorruptedMiddleLine`<br>`summaryTreatsTrailingRunOfBadLinesAsTruncation` |
| **R3-P2-2** | `sanitize` 拆成两半：`dropDanglingTail`（尾部）+ 新的 `repairPairing`（中段）。中段**悬空请求**→ 补一条"结果丢失"的说明（保留事实、补全配对）；**孤儿结果**→ 丢弃 | `resumeRepairsBrokenPairingInTheMiddle`<br>`resumeDropsOrphanToolResult`<br>`resumeLeavesHealthyPairingAlone` |
| **R3-P3-1** | `SessionMeta` 新增 `recoveredNote` 字段，把修剪说明写进新会话的元数据 —— 警告给当下的用户，note 给后来翻文件的人 | `recoveryNotesArePersistedToDisk`<br>`healthyResumeLeavesNoRecoveryNote` |
| **R3-P3-2** | `resumedFrom` 优先信元数据、坏了就用**文件名**兜底（id 本来就是文件名） | `resumeFallsBackToFileNameWhenMetadataIsBroken` |
| **R3-P3-3** | `Main` 启动时检测两个参数同时出现并提示 `已忽略 --resume` | 端到端实测（见下方证据） |
| **R3-P3-4** | Day 15 结案：`SessionStore.delete` + `/sessions --clean [--yes]` 两步式清理（排除当前会话） | `deleteRemovesTheSessionFile`<br>`deleteIsIdempotentForMissingSessions`<br>`deleteRejectsPathTraversal`<br>`deleteAlsoRemovesSubAgentRecords` |
| **R3-P3-5** | 新增 `PrivateFiles`：目录 0700 / 文件 0600。文件用 `createFile + 权限属性` 创建，**避免 umask 竞态窗口**；非 POSIX 平台静默跳过 | `transcriptFileIsOwnerOnly`（POSIX 平台执行，Windows skip） |
| **R3-D-1** | day10 文档两处笔误修正 | — |

**测试**：186 → **196 条**（新增 10 条，1 条在 Windows 上 skip）。
`mvn test` → `Tests run: 196, Failures: 0, Errors: 0, Skipped: 1`。

**修复过程中额外发现的一个问题**（不在原清单内）：

`R3-P2-1` 的第一版实现是"延迟一行再报告"（CR 建议的写法）。但**坏行后面跟着的还是坏行**时，
第一个坏行会被过早定性成"中间损坏" —— 而文件末尾连着几行残片（断电时缓冲区里正好有半行）
是完全可能的。测试 `summaryTreatsTrailingRunOfBadLinesAsTruncation` 直接把它抓了出来。

正确条件是**"后面又出现了解析得通的内容"**，而不是"后面还有行"。
两者在正常情况下等价，只在"连续坏行"这个边界上分道扬镳 ——
**又一次印证了那条规律：出问题的往往不是主逻辑，而是边界**。

**端到端验证证据**（真实运行，非单测）：

```
$ clicoding --no-session --resume=X
[提示] 已忽略 --resume：--no-session 表示本次不读写任何会话记录     ← R3-P3-3

$ clicoding   # /sessions 列出一个"最后一行截断"的崩溃会话
  1)  09-23 16:00   1 条  中断  deepseek-chat                      ← R3-P2-1
      这句之后程序崩了
（修复前这里会多一行"存在无法解析的行，该会话可能不完整"）

$ clicoding --resume=20260923-160100-broken   # 中段少了一条 tool 结果
  ✓ 已恢复会话  20260923-160100-broken
  载入 4 条历史消息
! 历史中有 1 次工具调用丢失了执行结果，已补上说明（不补的话这段历史无法继续使用）  ← R3-P2-2

# 新文件内容（补的那条紧跟请求之后，时间戳用的是触发它的那条消息）
{"type":"session",...,"resumedFrom":"20260923-160100-broken",
 "recoveredNote":"历史中有 1 次工具调用丢失了执行结果，已补上说明…"}      ← R3-P3-1
{"type":"message","ts":"...16:01:02...","message":{"role":"assistant","toolCalls":[{"id":"k1",...}]}}
{"type":"message","ts":"...16:01:02...","message":{"role":"tool","toolCallId":"k1",
 "content":"[系统] 这次调用的执行结果在会话文件中丢失了…请不要假设它执行失败…"}}

$ clicoding --resume=20260923-160200-nometa   # 首行元数据被改坏
  ✓ 已恢复会话  20260923-160200-nometa                            ← R3-P3-2
（修复前这句不显示，用户会以为恢复失败）
```

## 一、本轮结论摘要

**功能是正常的。** 95 条场景断言全部符合预期（其中 1 条是断言写窄导致的误报，已核实为正常行为）。崩溃恢复、`/clear` 重放、恢复链、路径穿越防御、编码往返、长会话这些最容易出问题的地方都站得住。

**没有发现功能性缺陷。** 8 项全部是一致性、健壮性与文档层面的问题。

| 级别 | 数量 | 一句话 |
|---|---|---|
| P0 / P1 | 0 | 无功能性缺陷 |
| P2 | 2 | 崩溃提示两套口径（列表多一行黄字）；中段配对断裂静默且不修 |
| P3 | 5 | 警告只传一跳；元数据损坏丢来源；参数冲突无提示；无清理机制；无权限加固 |
| 文档 | 1 | day10 两处笔误 |

**本轮审查的边界**：没有驱动真实的 REPL（需要 TTY，且会消耗真实 API 调用）。验证的是 REPL 以下的**全部链路**（`SessionStore` / `Transcript` / `Conversation` / `AgentLoop` / `ToolRegistry` 的组合）；`Repl` 自身的接线（`openSession` / `adoptSession` / `switchSession` / `announceSession`）通过阅读代码确认，并与项目自带的 7 条端到端测试（`SessionRecordingTest`）交叉印证。

## 二、场景验证矩阵（25 组 / 95 条断言）

| # | 场景 | 验证点 | 结果 |
|---|---|---|---|
| S1 | 新建 → 一轮含工具调用的对话 → 退出 | 首行 session 元数据、末行 end 记录、条数一致、**无 CR**、`tool_call_id` 与 tool 结果配对、参数原文往返 | ✅ |
| S2 | 恢复 → 搬历史 → 继续对话 | 新开文件、`resumedFrom` 指向旧 id、**旧文件字节未被改动**、无重复写入（old + 2 条新消息） | ✅ |
| S3 | 崩溃（模拟 kill -9，无 end 记录） | 列表标"中断"、恢复时警告"没有正常结束" | ✅ |
| S4 | 断电写了一半（末行截断） | 安静跳过、其余历史完好、仍算 ended | ✅ |
| S5 | 中间行被外部改坏 | **必须报警**而不是静默 | ✅ |
| S6 | 中断在工具调用处 | 尾部悬空 `tool_calls` 被修剪 + 提示用户 + 新文件无孤儿 | ✅ |
| S7 | `/clear` 与 rollback 重放 | 条数与内存一致；**概览条数 == 详情条数** | ✅ |
| S8 | 恢复链（resume 一个 resumed 会话） | 历史一致、`resumedFrom` 指向直接父级、父会话被正常收尾 | ✅ |
| S9 | 列表里有二进制垃圾 / 零字节文件 | 仍列出并标记、列表不崩 | ✅ |
| S10 | id 穿越（`../../etc/passwd`、`..`、`a/b`、`a\b`、空串） | 全部拒绝；未知 id 给友好错误；空项目 `latest()` 为 null | ✅ |
| S11 | emoji / 中文 / 引号 / 制表符 / **NUL 字符** / 换行 | 逐字节往返一致、仍是一行一条 | ✅ |
| S12 | 同一秒内连开 200 个会话 | 200 个 id 全唯一（验证"随机后缀 + 存在性检查"双保险） | ✅ |
| S13 | 两个路径 slug 撞名 | 分成两个目录、标记文件各记真实路径、重开复用 | ✅ |
| S14 | 存储根不可用（是文件而非目录） | 抛 `IOException` 供上层降级（`Main` 捕获后不阻止启动） | ✅ |
| S15 | 2000 条消息的长会话 | 全部存活、无问题、概览一致（写 10ms / 读 13ms / 210KB） | ✅ |
| C1 | `--resume` / `--resume=ID` / `--resume ID` / `--no-session` | 四种形式解析正确、语义与文档一致 | ✅ |
| C2 | 一个项目多个会话 | 最新排最前、模型与条数正确、预览截断到 60 字、可恢复较旧的那个且不影响较新的 | ✅ |
| C3 | 警告传播（两跳恢复） | 第一跳报告崩溃 + 修剪；第二跳看不到任何警告 | ⚠️ R3-P3-1 |
| C4 | `/clear` 后恢复 | 只返回清空后的消息，清掉的内容**不会复活** | ✅ |
| C5 | 落盘审计 | system prompt 不在盘上、只有声明的记录类型、`project.json` 正确转义 | ✅ |
| B1 | 崩溃会话在 `/sessions` 里的呈现 | `read()` 说"已知且可接受的损失"，列表却标"该会话可能不完整" | ⚠️ R3-P2-1 |
| B2 | 中段配对断裂（外部删了一行） | 恢复不修也不报，恢复出的历史结构非法 | ⚠️ R3-P2-2 |
| B3 | 首行元数据损坏 | 历史仍完整恢复；但来源信息与"已恢复会话"横幅丢失 | ⚠️ R3-P3-2 |
| C1' | `--no-session --resume=X` | 静默忽略 resume，无任何提示 | ⚠️ R3-P3-3 |
| B4 | 清理能力 | `SessionStore` 公开方法只有 `create` / `list` / `latest` / `resume` | ⚠️ R3-P3-4（Day 15 已补 `delete`） |

## 三、R3-P2 问题（2 条）

### R3-P2-1 同一个崩溃，两条读法给出两套口径（列表里多一行黄字）

**位置**：[Transcript.java:386-390](../src/main/java/com/clicoding/session/Transcript.java#L386-L390)（`summarize` 的解析失败分支）

`read()` 精心区分了"最后一行截断"（安静跳过，注释写明"报警会产生噪音"）与"中间行损坏"（必须报警）。但 `summarize()` 不区分，任何解析失败都记一条"存在无法解析的行"。

**实测**（同一个崩溃残留文件）：

```
read().problems()     = [最后一行不完整，已忽略 —— 上一次会话很可能是被强制终止的（崩溃 / 强制关闭 / 断电），这是已知且可接受的损失。]
summarize().problems  = [存在无法解析的行，该会话可能不完整]
list entry: unfinished=true  unreadable=true
```

而 [Output.sessions](../src/main/java/com/clicoding/cli/Output.java) 会把每条 problem 渲染成一行黄字 —— 于是**每个正常崩溃的会话在列表里都会多一行警告**，正是 `read()` 刻意避免的那种噪音。列表上已经有了"中断"标记，这里是重复表达同一件事，而且措辞更吓人。

**建议**：`summarize` 延迟一行再报告（读到下一行仍能解析时才坐实"中间行损坏"），或至少把措辞与 `read()` 的分级对齐（"上次是强制终止，这是已知损失"而不是"可能不完整"）。

### R3-P2-2 中段配对断裂既不修也不报，代价是该会话从此不可用

**位置**：[SessionStore.java:233-251](../src/main/java/com/clicoding/session/SessionStore.java#L233-L251)（`sanitize` 只修剪**尾部**）

`sanitize` 只处理"历史末尾的悬空 `tool_calls`"。如果配对断裂出现在**中间**（外部编辑、误删一行、磁盘损坏），恢复出的历史就是非法的。

**实测**：手工删掉中间一条 tool 结果消息后恢复：

```
resume().problems() = []                                  ← 什么都没说
restored validate() = [最后一条是 user 消息，说明上一轮请求未完成或未回滚,
                       第 2 条消息请求的 k1 没有对应的执行结果]
```

服务端会拒绝"assistant 声称调用了工具、却没有对应 tool 结果"的请求，而 [Repl](../src/main/java/com/clicoding/cli/Repl.java) 的 `adoptSession` 恢复后**不调用 `validate()`**。于是症状是：这个会话每次提问都被服务端拒绝，用户看到的是一句 HTTP 400，完全联想不到是会话文件的问题 —— 而文件明明在那儿，看起来也"恢复成功"了。

**建议**：`SessionStore.resume` 里对修剪后的结果跑一次配对检查（逻辑现成，`Conversation.validate()` 就是），把发现的问题并进 `problems()`，让用户在启动横幅后就看见"这份历史结构不完整，建议 `/clear` 后继续"。

## 四、R3-P3 问题（5 条）

### R3-P3-1 中断 / 修剪信息只传播一跳，盘上无痕迹

**实测**（C3）：会话被中断 → 恢复成 hop1（有警告）→ hop1 正常收尾 → 再恢复成 hop2：

```
hop1.problems() = [上一次会话在工具调用处被中断：请求调用 read_file 之后就没有下文了，已丢弃这次没有结果的调用,
                   上一次会话没有正常结束（未找到结束记录）…]
hop2.problems() = []
```

警告只存在于内存、不落盘，所以两次恢复之后：**历史上少了一轮对话，而文件里找不到任何解释**。

这本身是合理设计（警告是关于"直接父会话"的），但可以更省心：Day 11 的 `compact` 记录会顺带解决这类问题（day10 文档已预留"未知类型跳过"的兼容机制）。**建议**：要么在文档里写明这个边界，要么让 `sanitize` 产生的说明以一条记录写进新文件（读取端已能容忍未知类型）。

### R3-P3-2 元数据损坏时，恢复成功但来源信息丢失

**位置**：[SessionStore.java:178](../src/main/java/com/clicoding/session/SessionStore.java#L178)、[SessionMeta.java:71-80](../src/main/java/com/clicoding/session/SessionMeta.java#L71-L80)

**实测**：把首行 session 元数据改坏后恢复 → 历史完整恢复（**容错正确** ✅），但 `resumedFrom == null`，于是 [Repl.announceSession](../src/main/java/com/clicoding/cli/Repl.java) 的"✓ 已恢复会话 <旧 id>"横幅不显示（它只在 `resumedFrom != null` 时打印），新文件也不记来源。用户看到的只有一条"第 1 行无法解析，已跳过。文件可能被外部修改过…"。

**讽刺的是来源 id 本来就知道** —— 它是文件名（`20260923-…-01ab.jsonl`），与元数据无关。**建议**：`resumedFrom` 用从文件名得到的 id 兜底，而不是只信 `meta.id()`。

### R3-P3-3 `--no-session` 与 `--resume` 冲突时静默忽略 resume

**实测**：`ConfigLoader.load({"--no-session", "--resume=X"})` → `sessionEnabled=false` 且 `resumeRequested=true`；`Repl.openSession` 先看 `sessionEnabled` 就直接返回，resume 被静默丢弃。用户以为恢复了历史，实际看到的是全新对话。

**建议**：两个参数同时出现时打印一句"已忽略 `--resume`（`--no-session` 优先）"。

### R3-P3-4 会话只增不减，没有任何清理 / 保留机制

`SessionStore` 的公开方法只有 `create` / `list` / `latest` / `resume`；全包内没有删除、过期或上限逻辑。而每次恢复都会**复制一份完整历史**（设计如此，day10 文档已论证过这个取舍）。长期使用下目录会持续膨胀，"清理"目前只能靠用户手删文件。

**建议**：Day 14 的斜杠命令阶段加 `/sessions --clean` 或保留 N 天的策略；至少在文档里告诉用户目录会一直变大。

**Day 15 结案**：实现保守版 `/sessions --clean`（预览）/ `--clean --yes`（真删）。
删除能力放在 `SessionStore.delete(id)`（复用 `fileOf` 的 id 穿越防御，顺带删 `sub/<id>/` 旁路记录），
候选集 = `resumeCandidates()` **排除当前会话**；交互取舍与 4 条回归测试见
[day15-testing-packaging.md](day15-testing-packaging.md) §2。

### R3-P3-5 会话文件没有权限加固

全项目（含 `session` 包）没有任何 `setPosixFilePermissions` 调用。POSIX 平台上文件按 umask 默认创建（通常 0644、目录 0755），**同机其他用户可以读到你的全部对话内容** —— 而对话里往往包含 agent 用 `read_file` 读过的文件内容（这正是 `--help` 里"会话记录会保存…以及工具读到的内容"提醒的那件事）。

**建议**：创建 `~/.clicoding` 下的目录 / 文件时按 0700 / 0600 设置（非 POSIX 平台自动跳过，`FileSupport.copyPermissions` 已有同样的容错写法可参考）。

## 五、R3-D-1 day10 文档两处笔误

- [day10-sessions.md:449](day10-sessions.md#L449) 写 `id + ".session"`，实际常量是 **`.jsonl`**（同一文档的目录树与实测输出都写对了）。
- [day10-sessions.md:325](day10-sessions.md#L325) 用 `"第 " + (i + 1) + " 行"`，[:341](day10-sessions.md#L341) 用 `"第 " + i + " 行"`；代码两处都是 `i + 1`。

## 六、本轮确认健康的部分（设计亮点）

- **`MessageSink` 把"漏记一条消息"变成结构上不可能** —— 所有历史变更都必须经过 `Conversation.append()`，由它统一通知出口。这直接消灭了"某个调用点忘了落盘"这类最难查的 bug。
- **`restore` 刻意不通知 sink**，与 `append` 的规则正好相反。注释把"通知会丢 / 不通知会重"这个非对称性讲透了 —— 这是本日最容易被写错的一处。
- **内存状态跟随落盘，而不是反过来**（[Transcript.java:522-540](../src/main/java/com/clicoding/session/Transcript.java#L522-L540)）：先确认写成功再更新 `entries`，于是 `messageCount()` 永远等于文件里的真实条数。day10 文档记录的"曾经永远返回 0"那个 bug 就是顺序写反造成的。
- **修剪发生在构造新文件之前**，而不是写下去再追加 rollback 事件 —— "在构造持久化数据之前把数据修好"。
- **存储格式与协议格式解耦**（不复用 `ChatMessage` 的 Jackson 映射）：`ToolCall` 的映射是单向的，硬复用要改每天发给服务端的结构。这避免了将来加 Anthropic 支持时旧会话全变成废数据。
- **slug + `project.json` 双轨**："名字用来给人看，校验用来保证正确"，且读不出标记时按撞名处理 —— 选不破坏已有数据的那一侧。
- **id 双保险**：随机后缀压低概率、存在性检查归零可能性。注释还诚实写明"4 位十六进制不足以保证唯一，200 个/秒时撞上概率超 20%"——S12 用 200 次连续创建实测通过，正好验证了重试逻辑。
- **`summarize` 与 `read` 分开**：概览要快要省、详情要全要准；并承诺"概览可以便宜，但不能骗人"—— S7 实测两者条数严格一致。

## 七、测试覆盖评估

项目自带的 57 条会话测试质量很高，覆盖范围与本轮探针**高度重合**（这对 CR 是好消息：说明测试没跑偏）。它们甚至覆盖了本轮没测的几处：权限拒绝也会入库（`deniedToolCallIsRecordedToo`）、非法 UTF-8 不拖垮整份文件、写失败的消息不计入条数、end 记录里的条数是真实值、恢复时模型变更会提示、连续多个悬空调用会被一起修剪。

本轮没测到、它们也没覆盖的，正好是 R3-P2-1 / R3-P2-2 / R3-P3-2 这三类**跨路径一致性**问题 —— 单测习惯只走一条路径（要么 `read`、要么 `summarize`），而这三类需要"两条路径对照"或"外部改坏文件后再看用户看到什么"才能暴露。

## 八、建议修复顺序

| 顺序 | 项 | 工作量 |
|---|---|---|
| 1 | R3-P2-2 在 `resume` 里加一次配对检查，把问题并入 `problems()` | 20 分钟（含测试） |
| 2 | R3-P3-2 `resumedFrom` 用文件名兜底 | 10 分钟 |
| 3 | R3-P2-1 `summarize` 延迟报告最后一行 | 20 分钟 |
| 4 | R3-P3-3 参数冲突提示；R3-P3-5 目录/文件权限 0700/0600 | 各 20 分钟 |
| 5 | R3-D-1 文档两处笔误；R3-P3-1 的取舍写进文档 | 20 分钟 |
| 6 | R3-P3-4 清理机制放到 Day 14 的斜杠命令阶段（实际 Day 15 结案） | 排期 |

## 九、第三轮复现方法

本轮探针的思路与前两轮不同：**不是构造极端输入，而是把常见用法按顺序走一遍**，并在关键节点同时用两条路径读同一个文件、对比它们给出的结论。

```java
// 场景骨架：用真实的链路（Transcript + Conversation + AgentLoop）
SessionStore store = SessionStore.at(tempProjectsRoot, tempWorkspace);   // 隔离，不碰真实 ~/.clicoding
Transcript t = store.create("test-model");
Conversation conv = new Conversation("SYS-PROMPT", 64000, t);            // 出口指向文件
conv.addUser("…"); loop.run(conv, listener); t.close("exit");

// 关键手法：同一份文件，两条路径对照
Transcript.read(file).problems()        // 详情路径
Transcript.summarize(file).problems()   // 概览路径 —— 两者结论必须一致
```

其余几组：

- **S3 / S4**：写完消息后**不调用 `close()`** 直接读文件（模拟 kill -9）；再手工追加半行 `{"type":"mess`（模拟断电）。
- **S6 / B2**：用 `Conversation.addAssistantToolCalls(...)` 构造"请求了工具但没有结果"，分别放在**尾部**（应被修剪）和**中间**（B2 发现不修也不报）。
- **S10**：`resume()` 传 `../../etc/passwd`、`a/b`、`a\b`、空串，断言全部抛异常。
- **S12**：循环 200 次 `store.create()`（同一秒内），断言 id 集合大小为 200。
- **C5**：写完后**只读地审计文件内容** —— 断言 system prompt 不在盘上、只有声明的记录类型。

> **两条给自己的提醒**（本轮踩到，写下来避免重犯）：
> 1. 文件末尾有换行，`split("\n", -1)` 会多出一个空串 —— 断言"最后一行是 end 记录"时必须先跳过空行，否则会得到假失败。
> 2. 断言要按**行为**写而不是按**文案**写。我一开始断言"必须包含『元数据』三字"而误报，实际程序给的是"第 1 行无法解析…文件可能被外部修改过" —— 提示是到位的，是我的断言太窄。

---

---

# 第四轮审查：Day 11 上下文压缩（2026-09-27）

> 审查基线：Day 11 完成状态（审查时 `mvn test` → **Tests run: 241, Failures: 0, Errors: 0, Skipped: 1**。注意其中已含 Day 12 的 prompt 测试 17 条 —— **审查期间项目正在并行推进 Day 12**，代码在动，所以本轮所有发现都在重新编译后又复跑了一遍）
> 审查范围：新增的 [ContextCompressor](../src/main/java/com/clicoding/agent/ContextCompressor.java) / [LlmCompressor](../src/main/java/com/clicoding/agent/LlmCompressor.java) / [RuleBasedCompressor](../src/main/java/com/clicoding/agent/RuleBasedCompressor.java) / [Compactor](../src/main/java/com/clicoding/agent/Compactor.java) / [CompactResult](../src/main/java/com/clicoding/agent/CompactResult.java) / [ToolOutputTrimmer](../src/main/java/com/clicoding/agent/ToolOutputTrimmer.java) + 2 个测试类，以及被牵连的 `TokenEstimator` / `Conversation` / `MessageSink` / `Transcript` / `AgentLoop` / `Repl` / `Output` / `AppConfig` / `ConfigLoader`
> 审查方式：逐文件阅读 + 三组独立探针（切点能否找到、摘要的持久化、轮中压缩的序列合法性）

## 第四轮修复进度跟踪

```
R4-P1-1  [x]  单次提问、多轮工具调用的长任务找不到安全切点 —— 压缩完全失效
R4-P2-1  [x]  Transcript.summaries() 在"只瘦身没摘要"时抛 NPE
R4-P2-2  [x]  摘要只活一跳：第二次恢复就丢
R4-P3-1  [x]  LlmCompressor 只 catch LlmException，调用点也没有 try —— 异常会击穿到 REPL
R4-P3-2  [x]  digest 上限 60000 字符与模型窗口脱钩，小窗口模型必然白付一次失败请求
R4-P3-3  [x]  摘要累积无上限，system 会随压缩次数单调膨胀且永不参与压缩
R4-P3-4  [x]  "没压成"时 tokensAfter 比 tokensBefore 大 3 个 token（记账毛刺）
R4-P3-5  [x]  TrimResult.savedTokens 是死数据，且用 "x".repeat(n) 估算会低估中文内容
R4-P3-6  [x]  模型"边说边调工具"时的那句话被丢弃（不进历史、不进 transcript、因此也不进摘要）
R4-D-1   [x]  day11 文档两处改版遗留自相矛盾 + ROADMAP 计划行仍写"滑动窗口" + 测试条数对不上
```

### 第四轮修复结果

| 项 | 修复方式 | 新增回归测试 |
|---|---|---|
| **R4-P1-1** | 切点条件从"退到 user 消息"放宽为"**退到不是 tool 消息**"—— 真正的约束只是"别把 tool 结果和它的请求分开"，user 只是满足它的一种保守位置<br>把"充分条件当成必要条件"的代价写进了注释 | `compactsSingleTurnLongTask`<br>`stillCompactsMultiTurnConversations` |
| **R4-P2-1** | `onCompact` 里判空（与 `Conversation.compact` 保持一致） | `survivesTrimOnlyCompaction` |
| **R4-P2-2** | `inheritSummaries` 把每条继承的摘要**写成 compact 记录**（`dropped=0`，消息已随 seed 搬过）—— 读路径本来就是靠重放这种记录恢复摘要的，这样新文件就自包含了 | `inheritedSummariesAreWrittenToDisk`<br>`inheritedSummaryDoesNotDropMessages`<br>`summariesSurviveTwoHops` |
| **R4-P3-1** | 实现侧 `catch (RuntimeException)`（非 `LlmException` 时额外带类名，便于识别程序缺陷）；调用侧 `AgentLoop` 也加 try 兜底 —— **双保险** | —（接口契约类，靠代码审查保证） |
| **R4-P3-2** | digest 上限**按模型窗口推导**（窗口 × 0.4 × 2 字符/token），`LlmCompressor` 构造器接收窗口，`Main` 传真实值 | — |
| **R4-P3-3** | `joinSummariesWithinBudget()`：摘要总量受 20% 窗口约束，**从最新的往回取**，超出的旧摘要丢弃并**在 system 里说明** | — |
| **R4-P3-4** | `build` 里把 head 和 kept 合成一个列表、**只调一次** `estimateMessages`（避免 `REPLY_PRIMING_OVERHEAD` 计两遍） | — |
| **R4-P3-5** | 删掉 `TrimResult.savedTokens`（无人读 + 中文低估）；测试改为断言**字符数**变化 | `actuallyShrinksTheContent` |
| **R4-P3-6** | 新增 `ChatMessage.assistantToolCalls(content, calls)` 与 `Conversation` 对应重载；`AgentLoop` 记下"调用前的那句话"；`Compactor.describeAssistant` 把**意图**和**动作**都写进摘要 | —（由 `Compactor` 的既有测试间接覆盖） |
| **R4-D-1** | day11 的 Q4 标题与正文重写（规则版已是兜底）、复盘表措辞修正、ROADMAP 计划行改为"模型摘要 + 工具瘦身 + 降级链"、测试条数 28 → 27 | — |

**测试**：241 → **248 条**（新增 7 条）。`mvn test` → 全绿。

**修复过程中额外发现的一个问题**（不在原清单内）：

`R4-P3-4` 的记账修正**顺带暴露了测试 fixture 的假设**。
`repeatedCompactionAccumulatesSummaries` 原本用"每轮都带大工具输出"的历史，
而加了工具瘦身之后，第二次压缩变成"只瘦身、没摘要" —— 那也是有效结果，
但测不到"摘要累积"这件事了。

改用不带工具输出的纯对话历史（新增 `addPlainHistory`）——
**想验证哪条路径，就得用只走那条路径的数据**。
这和 R4-P1-1 的成因（fixture 每轮塞一条 user，恰好绕开了单条 user 的缺口）
是同一类问题的两面。

## 一、本轮结论摘要

**设计质量是已审查的四轮里最高的。** 三层防护（先瘦身再算切点 → 摘要请求有上限 → 任何失败降级）、切点逻辑只有一份实现被两种压缩器共用、"工具输出换引用"而不是"总结内容"、只换 content 不换 id 让配对天然成立 —— 这几个决策都站得住，注释把权衡也讲透了。

但有一个**功能性缺口**：压缩在"单次提问、多轮工具调用"这种任务形态下**完全不起作用**，而这恰恰是 coding agent 最常见的形态。

| 级别 | 数量 | 一句话 |
|---|---|---|
| P1 | 1 | 单次提问的长任务找不到安全切点 → 压缩形同虚设，仍以 `CONTEXT_EXHAUSTED` 结束 |
| P2 | 2 | `summaries()` 抛 NPE；摘要只活一跳，第二次恢复就丢 |
| P3 | 6 | 异常边界、digest 上限脱钩、摘要累积无上限、记账毛刺、死数据、工具前说明被丢弃 |
| 文档 | 1 | 两处改版遗留自相矛盾、ROADMAP 未同步、测试条数差 1 |

## 二、R4-P1 缺陷（1 条）

### R4-P1-1 单次提问的长任务压不动 —— 压缩在最常见的任务形态上失效

**位置**：[Compactor.java:212-235](../src/main/java/com/clicoding/agent/Compactor.java#L212-L235)（切点只对齐 `USER` 消息）

```java
while (cut > 0 && body.get(cut).role() != Role.USER) {
    cut--;
}
if (cut <= 0) {
    return new Plan(head, List.of(), List.copyOf(body));   // ← canCompress=false
}
```

一次提问里跑十几轮工具调用，历史长这样：`user → a(tool_calls) → tool → a(tool_calls) → tool → …`，**只有一条 user 消息**。按 token 算出的切点无论怎么向前退，退到 0 就是那条唯一的 user → `cut <= 0` → 判定"压不动"。而 `AgentLoop` 的检查点正好在每个回合开头、历史以 tool 结果结尾的位置，于是每次都白试一次。

**实测证据（三组对照）**：

```
T6 直接调用（同规模历史）
    单条 user、8 轮工具：changed=false  1093 → 1096（remaining 100%）
    两条 user、8 轮工具：changed=true   dropped=9              ← 仅因多了一条 user 就能压

T7 端到端（真实 AgentLoop，窗口 1000）
    status=CONTEXT_EXHAUSTED  rounds=8  usageRatio=97%  compactions=0

T8 对照（同样总量、每几轮插一条 user）
    compactions=2  历史有效，会话继续
```

**影响**：

1. M4 宣称的"长对话不爆上下文"**只在多轮对话形态下成立**。单次长任务（"修好失败的测试""重构 X""找出所有 TODO"）跑到 8 轮左右仍会撞上 97% 然后停止 —— 与 Day 11 之前的行为完全一样。
2. 代价不只是中断：`CONTEXT_EXHAUSTED` 路径下**用户必须 /clear 重来**，前面所有工作上下文全废 —— 而压缩本该保住它。

**为什么没被发现**（两条，值得记下来）：

- day11 文档列的"压不动"只有两种情形 ——"单条消息超过保留预算"和"历史太短找不到安全切点"。**这个第三种情形（历史很长、但只有一条 user）不在其中**，而它是最常见的。
- 项目自带的 `AgentLoopTest.compactsInsteadOfStoppingWhenItCan` 用 `fillRounds()` 造历史，**每一轮都塞一条 user 消息** —— fixture 的形状恰好保证了压缩可行的前提，所以这条测试结构上不可能覆盖到这个缺口。M4 的验收场景（50 轮对话）同理。

**建议修法**：把"对齐到 user"放宽为"**不切断配对**"。两者在文档里的论证是同一件事，而 user 只是"一定安全"的一种边界、不是唯一一种。配对断裂只会发生在"切点落在一条 tool 结果上、而它的请求留在了被压掉的那一侧"，所以：

```java
// 向前退到"不是 tool 消息"的位置即可：tool 结果一定紧跟它的请求，
// 只要切点不在 tool 消息上，两侧的配对就各自完整
while (cut > 0 && body.get(cut).role() == Role.TOOL) {
    cut--;
}
```

**配套回归测试**：造一段**只有一条 user、后面跟着 6-8 轮工具调用**的历史，断言 `compact()` 的 `changed()==true` 且 `kept` 的第一条不是 tool 消息 —— 正好补在现有 fixture 的盲区上。

## 三、R4-P2 问题（2 条）

### R4-P2-1 `Transcript.summaries()` 在"只瘦身没摘要"这一正常结果下抛 NPE

**位置**：[Transcript.java:675-686](../src/main/java/com/clicoding/session/Transcript.java#L675-L686)（`onCompact` 未判空）+ [:941-943](../src/main/java/com/clicoding/session/Transcript.java#L941-L943)（`List.copyOf` 拒绝 null 元素）

```java
summaries.add(result.summary());   // summary 可能是 null（"只瘦身、没丢消息"是一种有效结果）
...
public List<String> summaries() { return List.copyOf(summaries); }   // ← List.copyOf 遇 null 抛 NPE
```

**实测证据**：

```
file tail: {"type":"compact",...,"summary":null,"dropped":0,"before":5000,"after":100,"trimmed":1}
FAIL  live summaries() works after trim-only compaction   [java.lang.NullPointerException]
        read-back summaries = []          ← 读回时被干净跳过（这条路径是对的）
```

**影响**：落盘与读回都没问题（`asText("")` 把 null 记录过滤掉了，不会漏进 system prompt）。但**活对象的 API 契约被破坏**：`CompactResult` 明确把"summary==null + trimmedCount>0"定义成合法结果，`Conversation.compact` 自己也判了空，只有 `Transcript` 这一处漏了。当前 REPL 路径不可达（`adoptSession` 只对刚打开的 transcript 调用它），但任何"退出时展示本次会话摘要"之类的后续代码都会立刻踩上。

**修法**：`if (result.summary() != null) summaries.add(result.summary());` —— 与 `Conversation` 保持一致。

### R4-P2-2 摘要只活一跳：第二次恢复就丢

**位置**：[SessionStore.java:216-218](../src/main/java/com/clicoding/session/SessionStore.java#L216-L218)（`inheritSummaries` 只进内存，不落盘）

**实测证据**：

```
hop1 file: messages=12  compactRecords=0  summaries=0     ← 新文件里没有 compact 记录
FAIL  hop2 STILL has the summary   [[]]
FAIL  hop2 system prompt carries the summary text   [SYS-PROMPT]
PASS  hop2 history intact（尾部消息还在）
```

**影响**：恢复出的新文件只复制了**消息**，摘要只在内存里活着。于是第二次恢复时：摘要没了，而被它代表的那 48 条消息也不在新文件里 —— **模型看到一个"从中间开始"的对话，且不知道前面发生过什么**。这正是 `applySummaries` / `inheritSummaries` 的注释说它们要防止的事，只是防护只覆盖了第一跳。

**修法**：`inheritSummaries` 时把每条继承来的摘要**写成一条 compact 记录**（`dropped=0`，因为消息已经在 seed 里搬过了）—— 读路径本来就是靠重放 compact 记录恢复摘要的，这样新文件就自包含了。

## 四、R4-P3 问题（6 条）

| # | 问题 | 位置 | 说明 |
|---|---|---|---|
| 1 | 异常边界与接口契约不符 | [LlmCompressor.java:194](../src/main/java/com/clicoding/agent/LlmCompressor.java#L194)、[AgentLoop.java:167-172](../src/main/java/com/clicoding/agent/AgentLoop.java#L167-L172) | 接口写着"compress 不应该抛异常"，实现只 `catch (LlmException)`，调用点也没有 try。非 `LlmException` 会一路冒到 `Repl.chat`（只 catch `LlmException`）→ **REPL 崩溃**。与 R2-P1-1（权限层）同一类问题，那处已修，这处又出现。 |
| 2 | digest 上限与模型窗口脱钩 | [LlmCompressor.java:125](../src/main/java/com/clicoding/agent/LlmCompressor.java#L125) | `MAX_DIGEST_CHARS = 60_000` 是固定字符数。窗口 8K/32K 的模型上这个 digest ≈ 3 万 token，**必然超窗** → 每次都先白付一次失败请求再降级。建议用 `ModelLimits.contextWindow()` 推导上限。 |
| 3 | 摘要累积无上限 | [Conversation.java:372-377](../src/main/java/com/clicoding/agent/Conversation.java#L372-L377) | `composeSystem()` 把所有历史摘要全拼进 system，而 system 永不参与压缩。k 次压缩后 system 单调增长；极端情况下 system 自己能撑满窗口且**压不掉**（正是 T6 那种"压不动"的形态）。 |
| 4 | 记账毛刺 | [Compactor.java:249-260](../src/main/java/com/clicoding/agent/Compactor.java#L249-L260) | `tokensAfter` 把 `estimateMessages` 调了两次（head、kept），`REPLY_PRIMING_OVERHEAD` 被计两次，于是"没压成"时会出现 `1093 → 1096`。`savedTokens()` 有 `max(0,…)` 兜着，展示无害，但口径不干净。 |
| 5 | 死数据 + 估算偏差 | [ToolOutputTrimmer.java:144-146](../src/main/java/com/clicoding/agent/ToolOutputTrimmer.java#L144-L146) | `TrimResult.savedTokens` 构造了但没人读（`Output` 用的是 `CompactResult.savedTokens()`）；而它的算法是 `"x".repeat(n)` 再估算，对中文内容会**系统性低估约一半** —— 一旦将来有人用它展示"瘦身省了多少"就会给出偏小的数。 |
| 6 | 工具调用前的那句话被丢弃 | [AgentLoop.java:253](../src/main/java/com/clicoding/agent/AgentLoop.java#L253)（Day 5 起的行为） | 模型"边说边调工具"时（content 与 tool_calls 同时存在），只存 `tool_calls`，**content 被丢掉**。实测：在历史里=false、在 transcript 里=false、因此**在摘要里也=false**。UI 上看得到，但模型自己再也看不到 —— 摘要里连"上次打算干什么"都没了，只剩"我调用了 read_file"。 |

## 五、R4-D-1 文档（3 处）

1. **day11 有两处改版遗留与最终设计直接矛盾**：[:550](day11-compaction.md#L550) 标题仍是"**Q4：为什么不用模型来总结？**"、[:684](day11-compaction.md#L684) 复盘表仍写"摘要生成 | **规则化，不调模型**"—— 而最终方案是模型优先（同文档 L75-80 已自承"这一节被推翻重写过"）。这两处会误导读者以为规则版是主力。
2. **ROADMAP L107 仍写"滑动窗口"**，而 day11 §四明确把滑动窗口列为**未采用**的方案。进度表那行已改成"分段摘要"，计划行没同步。
3. **测试条数对不上**：day11 写"新增 28 条"，但列出的两个新测试类是 19 + 8 = **27**。

## 六、本轮确认健康的部分（设计亮点）

- **切点只算一次，两种摘要共用** —— "易错的部分只有一份实现，变化的部分才允许有两份"。也正因如此，R4-P1-1 的修法只需改一处。
- **先瘦身、再算切点**的顺序论证，以及"瘦身后发现不需要摘要时，瘦身成果不能被丢掉"那个端到端抓出来的 bug（`changed()` 的第二个条件）。
- **降级链**：任何失败 → 规则摘要，绝不失败；digest 超长**不截断硬发**（截断会让模型对残缺历史总结，产出一份"看起来完整、实际有洞"的摘要）。
- **度量先修，策略后修**：动手写压缩之前先修掉 `TokenEstimator` 对 tool_calls 参数的系统性低估 —— "任何自动决策，都要先确认它的输入是对的"。
- **工具输出换引用而不是总结**：内容磁盘上还在，横竖要重调，那不如只留元信息；还附了"文件可能已改变"的提醒。
- **压缩记录带 `dropped` 计数**，让只追加的日志能做**可追溯的有损压缩**。
- 实测确认：`read` 重放后的条数与活对象严格一致（"概览可以便宜，但不能骗人"），轮中压缩后配对完整无孤儿。

## 七、建议修复顺序

| 顺序 | 项 | 工作量 |
|---|---|---|
| 1 | R4-P1-1 切点放宽为"不切断配对" + 单条 user 的回归测试 | 30 分钟（含测试） |
| 2 | R4-P2-1 `summaries()` 判空（一行）；R4-P2-2 摘要随恢复落盘 | 各 15 分钟 |
| 3 | R4-P3-1 异常边界；R4-P3-6 保留工具前说明 | 各 15 分钟 |
| 4 | R4-P3-2 digest 上限用 ModelLimits 推导；R4-P3-3 摘要累积设上限 | 各 30 分钟 |
| 5 | R4-P3-4/5 记账口径与死数据；R4-D-1 文档三处 | 各 20 分钟 |

## 八、第四轮复现方法

三组探针，都是直接驱动 `Conversation` / `AgentLoop` 的真实链路：

```java
// T6：同一个历史形状，只差"有没有第二条 user 消息"
List<ChatMessage> h = midRoundHistory(userTurns, toolRoundsPerTurn);  // 构造 user → (a(tool_calls), tool)×N
Conversation conv = new Conversation("SYS", 64_000);
conv.restore(h.subList(1, h.size()));
CompactResult r = conv.compact(new RuleBasedCompressor(), 300);
// 关键断言：userTurns=1 时 changed()==false，userTurns=2 时 changed()==true
```

其余几组：

- **T7**：用**极小窗口**（`new Conversation(prompt, 1000, transcript)`）+ 只返回工具调用的 ScriptedProvider，让 `isNearLimit()` 在跑任务途中触发；断言 `AgentResult.status()`。**注意工具参数每轮必须不同**，否则会先撞上 Day 5 的循环检测（我第一版就踩了）。
- **T3**：`resume()` 两次，逐跳检查 `summaries()` 与文件里的 `compact` 记录条数。
- **T4**：手工构造 `new CompactResult(null, List.of(), 0, 5000, 100, false, 1)` 直接喂给 `Transcript.onCompact`，观察落盘内容与 `summaries()`。

---

---

# 第五轮审查：Day 12 系统提示词工程（2026-09-28）

> 审查基线：Day 12 完成状态（`mvn test` → **Tests run: 241, Failures: 0, Errors: 0, Skipped: 1**，其中 Day 12 新增 [ProjectInstructionsTest](../src/test/java/com/clicoding/prompt/ProjectInstructionsTest.java) 9 条 + [SystemPromptBuilderTest](../src/test/java/com/clicoding/prompt/SystemPromptBuilderTest.java) 8 条 = 17 条，与 day12 文档声明的数字一致）
> 审查范围：新增的 [SystemPromptBuilder](../src/main/java/com/clicoding/prompt/SystemPromptBuilder.java) / [SystemPrompt](../src/main/java/com/clicoding/prompt/SystemPrompt.java) / [ProjectInstructions](../src/main/java/com/clicoding/prompt/ProjectInstructions.java) + 2 个测试类 + 仓库根的 [CLAUDE.md](../CLAUDE.md)，以及被牵连的 `Repl` / `Output` / `Main`
> 审查方式：逐文件阅读 + 独立探针（层序与前缀稳定性、CLAUDE.md 加载边界、与压缩/清空的交互）

## 第五轮修复进度跟踪

```
R5-P2-1  [x]  /clear 之后模型仍然记得被清空的那段对话（摘要不随 clear 清掉）
R5-P2-2  [x]  预算耗尽时，最具体、优先级最高的那份 CLAUDE.md 被静默丢弃
R5-P3-1  [x]  运行中修改 CLAUDE.md 不生效，且文档未说明
R5-P3-2  [x]  向上查找没有边界（一直找到盘符根），无开关
R5-P3-3  [x]  LAYER_OVERHEAD 是定值 200，超长路径会重新顶破总量上限
```

### 第五轮修复结果

| 项 | 修复方式 | 新增回归测试 |
|---|---|---|
| **R5-P2-1** | **三处一起改**：① `Conversation.clear()` 清 `summaries`；② 重建 system 消息（摘要已经拼进那条消息的文本里，只清列表不够）；③ `Transcript.read` 的 `case TYPE_CLEAR` 也清 —— 否则恢复时摘要会从文件里"复活" | `clearAlsoForgetsTheCompressedPart`<br>`clearEventAlsoDiscardsSummaries` |
| **R5-P2-2** | 候选文件先全部收集（保持"通用 → 具体"顺序），然后**从最具体的开始分配预算**，最后按原顺序输出；被跳过的记进 `Result.skipped()` 并在文本末尾说明 | `keepsTheMostSpecificInstructionsWhenBudgetRunsOut` |
| **R5-P3-1** | day12 文档新增 §6.5 写明"改 CLAUDE.md 需重启"，并指出 `Conversation` 注释里那句承诺只在**会话恢复时**成立 | — |
| **R5-P3-2** | day12 文档新增 §6.6 写明查找边界与影响面（`ProjectInstructions` 的类注释也补了） | — |
| **R5-P3-3** | 预留开销改为**按实际头部长度动态计算**（`Candidate.budgetNeed()`），不再是定值 200 | `longPathsDoNotBreakTheTotalLimit` |

**测试**：248 → **252 条**（新增 4 条）。
`mvn test` → `Tests run: 252, Failures: 0, Errors: 0, Skipped: 1`（1 条是 POSIX 权限测试在 Windows 上跳过）。

**修复过程中额外发现的一个问题**（不在原清单内，但正是它让 R5-P2-1 的修法从"两处"变成"三处"）：

第一版只改了两处（清 `summaries` 列表 + 清读路径），结果 `clearAlsoForgetsTheCompressedPart`
直接报出：**`summaryCount()` 已经是 0，而 system 的文本里摘要还在。**

原因是**同一份信息存了两个地方**：`summaries` 列表，以及压缩时已经拼进
system 消息文本的那份拷贝。而 `messages` 里的消息是**不可变 record**，
它不会跟着列表一起变。

> **只清一处等于没清。** 而这类问题特别难靠阅读发现 ——
> 因为"摘要归 summaries 管"这个直觉是对的，只是漏了"它还曾经被复制进另一处"。
> 抓到它的是断言：**不是断言"列表空了"，而是断言"system 里也不该再有摘要"** ——
> 断言写得越贴近用户能观察到的事实，越容易撞上真问题。

## 一、本轮结论摘要

**Day 12 的实现是干净且自洽的，而且第一次做到了文档三方同步**：[ARCHITECTURE.md](ARCHITECTURE.md) 的包结构与类职责表、[ROADMAP.md](ROADMAP.md) 的 Day 12 行都已更新（对比 Day 8/10/11 都出现过滞后，这是明显进步）。

**最核心的那条设计主张我做了独立验证并确认成立**：分层顺序 = 稳定性递减，且摘要由 `Conversation` 追加在最末尾 —— 探针实测**连续两轮请求的 system prompt 逐字节相同**，压缩发生之后 `sys2.startsWith(sys0)` 依然为真。也就是说"越靠后的内容变了，前面的缓存越不受影响"这条推理在实现上是落实了的，不是纸面设计。

发现 2 个 P2（都出在**与其他模块的交互**上，而不是提示词本身）+ 3 个 P3。

| 级别 | 数量 | 一句话 |
|---|---|---|
| P1 | 0 | 无功能性缺陷 |
| P2 | 2 | `/clear` 忘了清摘要；预算耗尽时最该保留的那份 CLAUDE.md 被静默丢掉 |
| P3 | 3 | CLAUDE.md 改动需重启、向上查找无边界、预留开销是定值 |

## 二、R5-P2 问题（2 条）

### R5-P2-1 `/clear` 之后，模型仍然记得被清空的那段对话

**位置**：[Conversation.java:200-206](../src/main/java/com/clicoding/agent/Conversation.java#L200-L206)（`clear()` 不清 `summaries`）+ [:372-377](../src/main/java/com/clicoding/agent/Conversation.java#L372-L377)（`composeSystem()` 每次重建时都把摘要拼回 system）

**实测证据**：

```
after /clear: messages=1   summaryCount=1
FAIL  /clear also forgets the compressed part
      → 摘要仍留在 system prompt 里：用户被告知"历史已清空"，但模型还记着被压掉的那段
```

**影响**：用户敲 `/clear` 得到的提示是"对话历史已清空"，但模型手里仍留着这段历史的**压缩摘要**，可以继续引用被清空的内容（人名、文件名、结论）。"用户被告知的事实"与"模型实际看到的事实"不一致。

**它为什么是 bug 而不是设计选择 —— 用项目自己的定义就能判定**：
`SystemPromptBuilder` 的注释写着"第 ⑤ 层（摘要）不在这里拼，因为它的**生命周期属于会话，不属于『程序设定』**"；而 `clear()` 的语义从 Day 3 起就是"清空**对话内容**，保留 **system prompt**（程序设定）"。**摘要是对话内容，不是程序设定** —— 按这个划分，它就该跟着 clear 一起走。

**修法（两处要一起改）**：
1. `Conversation.clear()` 里清空 `summaries`；
2. `Transcript.read()` 的 `case TYPE_CLEAR -> entries.clear();` 也要清 `summaries` —— 否则恢复时摘要会从文件里"复活"，`clear()` 的修改就白做了。

**测试缺口**：Day 11/12 的测试都没覆盖 clear × summary 这个交叉点。

### R5-P2-2 预算耗尽时，最具体、优先级最高的那份 CLAUDE.md 被静默丢弃

**位置**：[ProjectInstructions.java:152-160](../src/main/java/com/clicoding/prompt/ProjectInstructions.java#L152-L160)

```java
int room = MAX_TOTAL_CHARS - text.length() - LAYER_OVERHEAD;
if (room <= 0) {
    return;          // ← 整份丢弃，不留任何痕迹
}
```

**实测证据**（用户级 15000 字符 + 祖先 a/b 各 15000 字符 + 项目级一份短但关键的规矩）：

```
loaded sources = [用户级, 上级目录]   total=15914 字符
⇒ 项目级 CLAUDE.md（内容"必须跑 mvn test"）没有被载入，
   且拼出来的文本里没有任何"有文件被跳过"的说明
```

**影响**：与 day12 自己强调的原则**直接冲突** —— §6.1 写"截断本身不可怕，可怕的是模型不知道它被截断了……它会理直气壮地违反后半部分写着的规则"。这里是**整份丢弃**，比截断更严重，却是**完全静默**的。

更别扭的是**丢的正好是最该留的那一份**：遍历顺序是"通用 → 具体"，项目级文件**最后**追加，于是当上层把预算吃光时，它第一个被牺牲 —— 而文档明确说"越靠后的越贴近当前场景，冲突时**具体的项目规矩该压过通用的个人偏好**"。结果优先级最高的那层反而最先消失。

**修法（任选，建议前两条都做）**：
1. **从最具体的开始分配预算**：先给项目级留额度，再往上补（或反过来遍历、最后反转输出顺序）；
2. 至少在文本末尾追加一行"（因总量上限，另有 N 份 CLAUDE.md 未载入：…）"，并把被跳过的文件暴露到 `Result` 里供 `/context` 显示；
3. 补一条回归测试：断言"预算耗尽时，项目级的那份必须在场"。

**测试缺口**：`capsTheTotalSize` 只断言总量 ≤ 16100，**没有断言谁活下来了** —— 这正是它漏掉本问题的原因。

## 三、R5-P3 问题（3 条）

| # | 问题 | 位置 | 说明 |
|---|---|---|---|
| 1 | 运行中修改 CLAUDE.md 不生效 | [Main.java:164-167](../src/main/java/com/clicoding/Main.java#L164-L167) | 提示词在启动时构建一次，之后 `/compact` 走的 `rebuild()` 用的还是那份 `baseSystemPrompt`。用户改了 CLAUDE.md 必须重启才生效 —— 文档未说明（建议写明，或后续加 `/reload`）。注意 `Conversation` 的注释里已经承诺了"用户可能改了 CLAUDE.md…这些改动理应在恢复后生效"，而实际只在**会话恢复**时成立，运行中不成立。 |
| 2 | 向上查找没有边界 | [ProjectInstructions.java:126-134](../src/main/java/com/clicoding/prompt/ProjectInstructions.java#L126-L134) | 从工作目录一路找到盘符根。放在 `C:\Users\` 或盘根的 CLAUDE.md 会影响该盘下所有项目。文档（§五）说这是刻意的取舍（"通用性递减、具体性递增"），但与主流做法（在 git 根停止）不同且**没有开关**。属可接受的取舍，建议至少给个说明或在后续版本加边界选项。 |
| 3 | `LAYER_OVERHEAD` 是定值 | [ProjectInstructions.java:150](../src/main/java/com/clicoding/prompt/ProjectInstructions.java#L150) | 预留 200 字符覆盖"头部标注 + 截断说明"。而头部长度 = `"### 来自 上级目录指令："` + **绝对路径**，当路径超过约 185 字符（深层目录 + 中文路径）时，200 会不够 —— 于是 day12 §八 修过的那个"总量限制被顶破"会以另一种形式回来。这条是**按算术推断的，未复现**（需要构造 >185 字符的路径）；建议改成按实际头部长度动态预留。 |

## 四、本轮确认健康的部分

- **缓存友好性不是纸面设计**：实测 system prompt 在连续两轮中**逐字节不变**，压缩后前缀依然保持（`sys2.startsWith(sys0)`）—— 分层顺序与"摘要交给 `Conversation` 拼在末尾"这两件事的契约确实被两边遵守了。
- **层序与构成可观测**：`/context` 按层显示字符数（`Output.context(conv, prompt)`），`SystemPrompt.Layer` 与文本严格对应，测试里有 `layerCharsAreConsistentWithTheText` 守着。
- **工具清单动态取**：加工具自动出现在提示词里，不需要手工同步列表。
- **编码复用**：`FileSupport.readText` 的自适应解码被复用 —— 用户用记事本存成 GBK 的 CLAUDE.md 也能读（Day 6 的一次修复在这里第二次发挥作用）。
- **`LAYER_OVERHEAD` 的由来**："总量限制必须把附加开销算进去，否则限制是假的" —— 这是测试抓出来的（上限 16000 实际到 16109），并写进了文档。这个习惯值得保持。
- **测试的可控性设计**：`load(workspace, userFile)` 把"用户级文件在哪"做成参数，避免测试依赖开发者本机的真实 `~/.clicoding/CLAUDE.md`（与 `ConfigLoader.merge`、`SessionStore.at` 同一手法）。
- **三方文档同步**：ARCHITECTURE 包结构 + 类职责表、ROADMAP Day 12 行都已更新，day12 声明的测试条数（241 / 新增 17）与实测完全一致。

## 五、建议修复顺序

| 顺序 | 项 | 工作量 |
|---|---|---|
| 1 | R5-P2-1 `/clear` 清摘要（`Conversation` + `Transcript` 两处一起） | 20 分钟（含测试） |
| 2 | R5-P2-2 预算按"具体优先"分配 + 未载入提示 + 回归测试 | 30 分钟（含测试） |
| 3 | R5-P3-1 文档写明"改 CLAUDE.md 需重启" | 5 分钟 |
| 4 | R5-P3-3 预留开销按实际头部长度动态计算 | 15 分钟 |
| 5 | R5-P3-2 向上查找边界：至少在文档里写明影响面 | 15 分钟 |

## 六、第五轮复现方法

```java
// L2 缓存前缀稳定性：把"每轮都要重发的 system"逐字节比一遍
Conversation conv = new Conversation(sp.text(), 64_000);
String sys0 = conv.messages().get(0).content();
// ...跑一轮对话...
assert sys0.equals(conv.messages().get(0).content());        // 普通轮次应完全不变
conv.compact(new RuleBasedCompressor(), 200);
assert conv.messages().get(0).content().startsWith(sys0);    // 压缩只能往后追，不能改前缀

// L3 clear × summary
conv.clear();
assert conv.summaryCount() == 0;     // ← 当前会失败：摘要还在，模型仍记得被清空的内容

// L4 预算耗尽时谁被丢掉（需要 package com.clicoding.prompt 才能用可注入的 userFile 重载）
Files.writeString(a.resolve("CLAUDE.md"), "祖先A规矩。".repeat(3000), UTF_8);
Files.writeString(c.resolve("CLAUDE.md"), "项目级关键规矩：必须跑 mvn test。", UTF_8);
ProjectInstructions.Result r = ProjectInstructions.load(c, userFile);
assert r.text().contains("项目级关键规矩");     // ← 当前会失败：项目级被静默丢弃
```

> **一条给 Day 12 的观察**（不是缺陷）：`ProjectInstructionsTest` 的 9 条覆盖了"找到/找不到/顺序/截断/总量/读不出来"六类边界，质量不错；但它和 `capsTheTotalSize` 都只断言**数量与总量**，没有断言**具体哪一份文件在不在**。本轮的两个 P2 恰好都活在这个盲区里 —— **"总量对了"不等于"该在的都在"**。

---

---

# 第六轮审查：Day 13 子 Agent 与并行工具（2026-10-08）

> 审查基线：Day 13 完成状态（`mvn clean test` → **Tests run: 296, Failures: 0, Errors: 0, Skipped: 1**；Day 13 新增 4 个测试类 44 条：`ToolRunnerTest` 10 + `TaskToolTest` 12 + `AgentSubAgentRunnerTest` 11 + `SubAgentRecordTest` 11，与 day13 文档声明的"252 → 296，新增 44 条"完全一致）
> 审查范围：新增的 [ToolRunner](../src/main/java/com/clicoding/agent/ToolRunner.java) / [SubAgentRunner](../src/main/java/com/clicoding/tool/SubAgentRunner.java) / [AgentSubAgentRunner](../src/main/java/com/clicoding/agent/AgentSubAgentRunner.java) / [SubAgentRecorder](../src/main/java/com/clicoding/agent/SubAgentRecorder.java) / [SessionSubAgentRecorder](../src/main/java/com/clicoding/session/SessionSubAgentRecorder.java) / [SubAgentPrompt](../src/main/java/com/clicoding/prompt/SubAgentPrompt.java) / [TaskTool](../src/main/java/com/clicoding/tool/impl/TaskTool.java) + 4 个测试类，以及被牵连的 `ToolResult` / `ToolRegistry` / `AgentLoop` / `SessionStore` / `Output` / `Repl` / `Main`
> 审查方式：逐文件阅读 + 两组独立探针（调度不变量与并发审批、审批下沉与结构性只读）

## 第六轮修复进度跟踪

```
R6-P1-1  [x]  并发批次里的审批提示会同时弹多个（单线程的用户 + 非线程安全的 LineReader）
R6-P2-1  [x]  越界读的审批摘要没告诉用户是哪个文件
R6-P3-1  [x]  并发上限是"每批"而非全局，task 会嵌套放大（最多 4×4 个工具线程）
R6-P3-2  [x]  会话授权的作用域跨子 Agent，full 模式下授权面被放大
R6-P3-3  [x]  子 Agent 跑起来之后界面没有任何进度反馈（长任务全程静默等待）
R6-D-1   [x]  【修复过程中发现】isReadOnly() 的并发契约没写在实现者会看的地方
```

### 第六轮修复结果

**全部 6 项已修复。** 测试从 296 条增加到 **302 条**，全绿（1 条跳过 = Windows 上的 POSIX 权限测试）。

| # | 修法 | 落在哪个文件 |
|---|---|---|
| **R6-P1-1** | `askSerially()`：私有锁对象 + **锁内双重检查** | [DefaultPermissionManager](../src/main/java/com/clicoding/tool/DefaultPermissionManager.java) |
| R6-P1-1 配套 | `outputLock`：所有对 writer / `atLineStart` 的访问都进锁 | [Output](../src/main/java/com/clicoding/cli/Output.java) |
| **R6-P2-1** | `isOutOfBounds` → `outsidePaths`，返回**具体路径**并列出在摘要里 | DefaultPermissionManager |
| R6-P3-1 | 写明"上限是每批"的语义 + **记录为什么不用全局信号量**（会死锁） | [ToolRunner](../src/main/java/com/clicoding/agent/ToolRunner.java) |
| R6-P3-2 | 授权选项与回执文案点明"含子 Agent" | [Repl](../src/main/java/com/clicoding/cli/Repl.java) |
| R6-P3-3 | 新增 [SubAgentProgress](../src/main/java/com/clicoding/agent/SubAgentProgress.java) 出口，**从第二轮起每轮报一次** | 新接口 + AgentSubAgentRunner + Repl + Output + Main |

**新增的 6 条回归测试**：

| 测试 | 守的是什么 |
|---|---|
| `PermissionTest.serializesConcurrentPermissionPrompts` | R6-P1-1：**同一时刻只能有一个线程在询问器内部** |
| `PermissionTest.doesNotReaskWhenGrantedWhileWaiting` | R6-P1-1：等锁期间拿到的授权不能被重复询问 |
| `PermissionTest.outOfBoundsSummaryNamesThePaths` | R6-P2-1：越界摘要必须出现具体路径 |
| `PermissionTest.inBoundsSummaryStaysClean` | R6-P2-1 的反面：未越界时不追加无用说明 |
| `AgentSubAgentRunnerTest.reportsProgressFromSecondRound` | R6-P3-3：第 2、3 轮各报一次，且数字正确 |
| `AgentSubAgentRunnerTest.staysQuietForFastSubAgent` | R6-P3-3 的反面：一轮答完不打任何进度行 |

**两个关键修复都做了"反向验证"**（证明测试真的能抓到缺陷）：

| 验证 | 做法 | 结果 |
|---|---|---|
| R6-P1-1 的测试是否有效 | 临时把 `askSerially` 的 `synchronized` 去掉重跑 | ✅ 2 条测试立刻变红，报"两个线程同时进入了询问器" |
| R6-P3-3 的进度是否真的显示 | 端到端跑一个 5 轮的子 Agent | ✅ 4 行进度（2~5 轮）+ 完成行，用户能看到推进 |

**R6-P3-1 的额外结论 —— CR 的第二个建议是错的**：

CR 原文写"要么在文档里写明'上限是每批'，要么**加一个全局信号量**"。
第二种做法**会死锁，而且必然发生**：

```
全局 Semaphore(4)
  ┌─ 外层批 [task甲 task乙 task丙 task丁]，4 个都只读 → 并发
  │    4 个虚拟线程各 acquire 一个许可 → 许可耗尽
  │    每个都在跑子 Agent，而子 Agent 内部要调工具
  │      └─ 内层 ToolRunner 抢同一个信号量 → 拿不到 → 阻塞
  └─ 外层要等子 Agent 结束才 release —— 而子 Agent 在等许可
       ↑ 循环等待
```

关键在于**外层任务本身并不压磁盘**（`task` 只是"启动一次对话"），
它却占着一个"磁盘并发额度"并把内层卡死。
要真正收紧总量，正确做法是"让不压磁盘的调用不占额度"——
而那需要区分两类工具，当前没有任何接口能表达这个区别。

权衡后的处置：**写明语义，不引入全局信号量**。
放大到 16 的后果是"磁盘排队、可能触发 429"，是**性能问题**；
而死锁是**正确性问题**。用确定的功能损坏去换不确定的性能收益，是坏交易。

### R6-D-1 修复过程中发现的契约缺口

`AgentLoopTest.executesAllParallelToolCalls` 在全量跑时变红：
`两个调用都要被执行 expected: <2> but was: <1>`。

根因不在生产代码 —— 是那个测试的 `FakeTool` 用普通 `int callCount` 计数，
而它声明了 `isReadOnly() == true`，于是 Day 13 之后它被**并发**调用了。

**但顺着它往下查，发现一条真正的缺口**：
`isReadOnly()` 现在隐含"这个工具的 `execute` 必须线程安全"，
而这句话**没有写在实现者会看的地方**（`Tool.isReadOnly()` 的 javadoc 当时只谈了权限）。

修法：在那段 javadoc 里补一节，写明三个消费方 +
"声明只读 = 承诺可以被并行调用" + 满足它的最简单规则
（**工具应当是无状态的：数据全从 arguments 来、结果全从返回值出去**）。

> 顺带核查了全部 9 个生产工具：**只有 `TaskTool.toolSource` 一个非 final 字段**，
> 而它是 `volatile` 且只在装配期写一次。**无状态这条纪律本不是为并发而生的**
> （它来自"工具不该在调用之间记事儿"的设计直觉），而它恰好让并发变得免费。

## 一、本轮结论摘要

**这一轮的设计论证质量是六轮里最高的**：`task` 凭什么声明只读（审批下沉）、递归禁止为什么靠工具表而不是提示词、报告里为什么必须写"我没跑完"、记录为什么放 `sub/<父id>/` 而不是与会话文件并列 —— 每一条都给出了可检验的理由，而不是手感。

**两处最吃重的安全论证我都端到端验证成立**：

| 论证（day13 §5） | 我的验证方式 | 结果 |
|---|---|---|
| "子 Agent 里的写操作照样要经过用户审批" | 用真实的 `AgentSubAgentRunner` + ASK 模式的询问器，让子 Agent 在 full 模式下写文件 | ✅ 审批被触发（`write_file :: 写入文件 made-by-subagent.txt（1 行）`），放行后文件真的被写入 |
| "只读模式下'不能改文件'是结构性的，不是靠提示词劝阻" | 同上，但只给子 Agent 只读工具子集，让它尝试写 | ✅ 写工具根本不在它的工具表里，没有任何写审批，文件没被创建 |

**`ToolRunner` 的三条不变量也全部实测通过**（顺序、回调线程、真并发），且"切连续段而不是按类型分组"这个决策在实测中确实保住了 `读→写→写→读` 的相对顺序。

但发现一个 **P1**：**并发批次里的审批提示会同时弹多个** —— 这是两个各自正确的决定撞在一起的结果（只读并发 + 审批在执行路径上），两边都没考虑到对方。

| 级别 | 数量 | 一句话 |
|---|---|---|
| P1 | 1 | 一批只读调用里若有多个需要审批，会在多个线程上同时弹确认框 |
| P2 | 1 | 越界读的审批摘要里没有文件名 |
| P3 | 3 | 并发上限是每批而非全局；会话授权跨子 Agent；子 Agent 运行期无进度反馈 |

## 二、R6-P1 缺陷（1 条）

### R6-P1-1 并发批次里的审批提示会同时弹多个

**位置**：三处各自都对的代码的交点

- [ToolRunner.java:142-158](../src/main/java/com/clicoding/agent/ToolRunner.java#L142-L158)：只读调用进 `executeConcurrently`，`tools.execute(...)` 跑在**虚拟线程**上
- [ToolRegistry.java:145](../src/main/java/com/clicoding/tool/ToolRegistry.java#L145)：权限检查在 `execute` 内部 —— 也就是**跑在那些虚拟线程上**
- [Repl.java:314](../src/main/java/com/clicoding/cli/Repl.java#L314)：`prompt()` 用的是**同一个** `lineReader`，`Output` 也是**有状态**的（`atLineStart`）

**实测证据**（4 次越界读 → 每次都触发审批；询问器记录线程与时间窗，每次"思考"200ms）：

```
审批次数 = 4，来自 4 个不同线程
prompt-start  prompt-52-0  20964033093800     ← 第 1 个开始
prompt-start  prompt-54-3  20964036030900     ← 2.9ms 后
prompt-start  prompt-53-2  20964036056000     ← 0.03ms 后
prompt-start  prompt-55-1  20964036078600     ← 0.02ms 后
prompt-end    prompt-54-3  20964239136200     ← 四个都在 ~200ms 后结束
prompt-end    prompt-55-1  20964239772100
prompt-end    prompt-53-2  20964239862500
prompt-end    prompt-52-0  20964239882300

→ 总耗时 206ms。若串行执行应为 4 × 200ms = 800ms。
```

四个提示**同时开始、同时结束** —— 并发是无争议的。

**两条真实可达路径**：

1. **多个越界只读调用**：R2-P0-1 给只读工具加了"越界也要审批"，于是一个 round 里模型读 4 个项目外的文件（"看看同级目录里的另外几个项目"），就会同时弹 4 个确认框。
2. **多个 `task` 调用**：`TaskTool.isReadOnly()` 恒为 `true` → 同一批并发（实测：3 个 full 模式 task 调用耗时 216ms、跑在 3 个不同线程上）→ 每个子 Agent 内部的写操作或越界读各自弹审批，而它们在不同线程上。

**影响**：

- **JLine 的 `LineReader` 不是线程安全的**，`Output` 也不是（`atLineStart` 状态 + `PrintWriter` 无同步）。多个线程同时 `readLine` 意味着：输入被"另一个提示"吃掉、输出交错成一团、乃至未定义行为 —— 用户看到 4 个确认框刷在一起，却不知道哪个对应哪次操作（虽然摘要文字不同，但交错后无法对应）。
- 这与 `ToolRunner` 类注释里那条不变量**只差一步**：它保证"所有回调都在调用线程上"，但**审批不是回调** —— 它发生在 `tools.execute` 内部，正是被并发的那个位置。第 2 条不变量守住了 `Output`，却在审批这条路径上漏了过去。

**为什么文档与测试都没发现**：

- day13 §10.2 的并行实测用的是**默认只读模式 + 项目内路径** → 全程不需要审批，并发审批的场景从未出现。
- `ToolRunnerTest` 的 10 条覆盖了并发、上限、顺序、写串行、回调用例，但没有一条让被并发的工具**走上审批路径**。

**建议修法**（推荐第 1 条）：

1. **在 `DefaultPermissionManager.ask` 上加一把锁** —— 语义最清楚：**"用户同一时刻只能被问一个问题"**。这不影响不需要审批的并发路径（只读且未越界的调用根本不进 `ask`），代价只是"需要审批的调用在提示环节排队"，而这本来就是应该串行的。
2. 或者在 `Repl` 的 `prompter` 实现里同步；但那样把正确性押在"实现者记得同步"上，不如放在决策层。
3. **配套回归测试**：一批 4 个需要审批的只读调用，断言 `prompter` 的调用**没有时间重叠**（可以用探针里那套时间窗断言，也可以用一把"同时只允许一个线程进入"的哨兵）。

## 三、R6-P2 问题（1 条）

### R6-P2-1 越界读的审批摘要没告诉用户是哪个文件

**位置**：[ReadFileTool](../src/main/java/com/clicoding/tool/impl/ReadFileTool.java)（实现了 `targetPaths()`，**没有**覆盖 `describeAction()`）+ [DefaultPermissionManager.java:185-187](../src/main/java/com/clicoding/tool/DefaultPermissionManager.java#L185-L187)

**实测证据**（审批提示的原文）：

```
执行 read_file

⚠ 该操作涉及【工作目录之外】的路径
```

**影响**：R2-P0-1 特意为越界访问加了一道审批，但用户被问到"要不要允许"时**看不到目标路径** —— 而这正是做这个判断唯一需要的信息。同一个类里还带着"用户需要知道具体要做什么才能判断"的设计说明，这条路径恰好没做到。

**修法**：`DefaultPermissionManager` 已经在手上算出了越界与否（`targetPaths()` 就在同一个方法里），把路径拼进摘要即可 —— 例如越界时追加一行 `目标：../outside0.txt`。或者让四个只读工具（read_file / glob / grep / list_dir）覆盖 `describeAction()`，像 `edit_file` / `bash` / `move_file` 那样给出具体内容。

## 四、R6-P3 问题（3 条）

| # | 问题 | 位置 | 说明 |
|---|---|---|---|
| 1 | 并发上限是"每批"而非全局 | [ToolRunner.java:77](../src/main/java/com/clicoding/agent/ToolRunner.java#L77)、[AgentSubAgentRunner.java:137-145](../src/main/java/com/clicoding/agent/AgentSubAgentRunner.java#L137-L145) | `MAX_CONCURRENT = 4` 是**每个 `ToolRunner` 实例/每批**的信号量，而每个子 Agent 有**自己的** `ToolRunner`。于是 4 个并发 task → 每个内部再并发 4 → 最多 16 个工具执行线程同时压向磁盘，外加 4 个并发 LLM 请求（可能触发 429）。类注释说上限防的是"下游资源争抢"，那么在嵌套场景下它防得并不彻底。建议：要么在文档里写明"上限是每批"，要么加一个全局信号量。 |
| 2 | 会话授权的作用域跨子 Agent | [AgentSubAgentRunner.java:138](../src/main/java/com/clicoding/agent/AgentSubAgentRunner.java#L138) | 子 Agent 共享**同一个** `PermissionManager` 实例（这是刻意的、也是正确的），于是 `sessionAllowed` 也共享：在主 Agent 里对 `bash` 选了"总是允许"，所有子 Agent 的 bash 也不再询问；反过来，某个 full 模式子 Agent 里的一次"总是允许"会**永久放宽主 Agent 的授权**（直到进程退出）。这与"会话级授权"的字面语义一致，但用户按下那个 `a` 时不会想到自己同时授权了 4 个并行子 Agent。建议在授权提示里点明，或让子 Agent 使用独立的授权集合。 |
| 3 | 子 Agent 运行期没有进度反馈 | [AgentSubAgentRunner.java:229-243](../src/main/java/com/clicoding/agent/AgentSubAgentRunner.java#L229-L243) | `SubAgentListener` 只统计、不输出（并发下不交错，这个理由成立）。代价是**长任务里用户面对一段完全静默的等待** —— 文档实测单个子 Agent 6.0s、两个并行 8.0s，而模型派子 Agent 去做"读十几个文件"这类任务时会更久。建议：把子 Agent 的每轮状态汇总到 `task` 那一行（例如原地刷新 `⤷ 子 Agent 运行中… 3 轮 / 7 次工具调用`）—— 这不需要并发输出也能做到。 |

## 五、本轮确认健康的部分（逐条实测过）

**调度层（ToolRunner）**

- **不变量①（结果顺序 = 请求顺序）**：4 个并发只读调用，结果按 `c0..c3` 顺序返回 ✅
- **不变量②（回调只在调用线程上）**：14 次回调全部落在调用线程 ✅
- **真并发**：用时间窗重叠验证（4 个 start 挤在 ~3ms 内、end 挤在 150ms 后），而不是只断言结果正确 ✅
- **写操作串行且保住相对顺序**：请求 `读→写→写→读`，实测执行序列 `[r, w, w, r]`，两个写操作时间窗不重叠 ✅
- **未知工具名单独成批**（`isReadOnly` 返回 false）→ 错误信息按预期顺序展示 ✅

**子 Agent**

- **审批下沉成立**（见本节开头表格）—— 这是我重点验证的一条，因为它是 `isReadOnly()==true` 的全部依据
- **结构性只读成立**：read-only 模式下写工具不在子 Agent 的工具表里，不是"劝它别写" ✅
- **递归禁止靠工具表**：`selectTools` 按名字排除自己，且 full 模式也排除 ✅
- **上下文隔离**：子 Agent 拿到全新 `Conversation`，只有一条 user 消息 ✅
- **残缺主动上报**：非正常结束时报告里附"[子 Agent 未正常结束：达到轮数上限/检测到重复调用/上下文耗尽]" ✅
- **降级链完整**：记录失败 → 不记录（实测 `recorder.open` 返回 null 时子 Agent 照跑）；模型失败 → `Report.failure`；工具异常 → 失败结果
- **附注与正文分离**：报告进 `content`（给模型）、统计进 `note`（给人），历史里写的是 `content` ✅
- **`labelSuffix` 挡住了路径穿越与 Windows 保留字符**（实测他们的测试覆盖了 `sanitizesDangerousLabels`）
- **旁路记录天然不进 `/sessions` 列表**：放在 `sub/<父id>/` 子目录下，而 `list()` 要求普通文件 —— 目录天然被跳过 ✅

**测试质量**

- 用 **`CyclicBarrier` 而不是 `CountDownLatch`** 证明"真的并发了"，并记录了那个坑：*"测试工具用错，会伪造出被测代码的缺陷"* —— 这是本轮最值得学的一条
- 44 条新测试里覆盖了：并发上限、顺序、写串行、未知工具、回调线程、一个失败不影响整批、子 Agent 看不到父对话、full 模式省略只读说明、记录器在异常路径也要 close

## 六、建议修复顺序

| 顺序 | 项 | 工作量 |
|---|---|---|
| 1 | R6-P1-1 在 `DefaultPermissionManager.ask` 加锁 + 一条"审批不重叠"的回归测试 | 30 分钟（含测试） |
| 2 | R6-P2-1 越界审批摘要带上 `targetPaths` | 15 分钟 |
| 3 | R6-P3-3 子 Agent 进度汇总到 task 那一行 | 30 分钟 |
| 4 | R6-P3-1 并发上限的语义写进文档（或加全局信号量） | 15 分钟 |
| 5 | R6-P3-2 授权提示里点明"会影响并行子 Agent"（或独立授权集） | 20 分钟 |

## 七、第六轮复现方法

```java
// P1：让一批"需要审批的只读调用"跑起来，然后看审批是不是并发的
PermissionPrompter p = (tool, summary) -> {          // 每次"思考"200ms
    prompterLog.add("prompt-start " + Thread.currentThread().threadId() + " " + System.nanoTime());
    sleep(200);
    prompterLog.add("prompt-end   " + Thread.currentThread().threadId() + " " + System.nanoTime());
    return PermissionPrompter.Answer.DENY;
};
// ASK 模式 + 越界路径 → 只读工具也需要审批（R2-P0-1 的产物）
DefaultPermissionManager pm = new DefaultPermissionManager(PermissionMode.ASK, workspace, p);
ToolRegistry reg = new ToolRegistry(pm);
reg.register(new ReadFileTool(workspace));
new ToolRunner(reg).run(List.of(
        new ToolCall("o0", "read_file", "{\"path\":\"../outside0.txt\"}"),
        new ToolCall("o1", "read_file", "{\"path\":\"../outside1.txt\"}"),
        new ToolCall("o2", "read_file", "{\"path\":\"../outside2.txt\"}"),
        new ToolCall("o3", "read_file", "{\"path\":\"../outside3.txt\"}")),
        new AgentListener() { });
// 断言：4 个 prompt 分属 4 个线程，且时间窗互相重叠 → 当前会失败（串行应为 800ms，实测 206ms）
```

其余几组：

- **不变量验证**：一个记录 `start/end + threadId + nanoTime` 的探针工具，用来同时断言"顺序对""回调线程对""时间窗真的重叠"。**注意虚拟线程的 `getName()` 是空串** —— 第一版我用它做标签，四个并发调用的标签全撞成同一个，`overlaps()` 因此永远返回 false（假阴性）。改用 `threadId()` 才对。
- **结构性只读**：用真实的 `AgentSubAgentRunner` + ScriptedProvider，让子 Agent 在 read-only 子集下请求 `write_file`，断言文件不存在且没有任何写审批。
- **审批下沉**：同一个 runner 换成 full 子集，断言审批被触发且放行后文件真的写入。

> **一条给自己的提醒**：本轮两次"失败"都是探针自己的 bug（标签撞车、忘了 `setToolSource`），而它们看起来都像被测代码有问题。**"探针报的失败"必须先自证一遍** —— 这一点在 Day 13 文档的 `CountDownLatch` 踩坑记录里已经写过一次，我这轮又踩了同类的坑。

---

# 第七轮审查：Day 13 复审（2026-10-08）

> 审查基线：第六轮修复后的状态（306 条全绿 —— 第六轮修完是 302 条，本轮的修复又加了 4 条）
> 审查范围：Day 13 新增的全部文件 + 被牵连的 `PermissionManager` / `DefaultPermissionManager` / `ToolRegistry` / `Tool` / `AgentLoop` / `Output` / `Repl`
> 触发原因：第六轮的修复动到了权限与并发的交叉面，需要复查"修一个洞有没有开另一个洞"

## 第七轮修复进度跟踪

```
R7-P1-1  [x]  task(mode=full) 以"只读"身份参与并发 → 两个子 Agent 静默覆盖彼此的修改
R7-P2-1  [x]  子 Agent 被中断时，报告正文只剩下合成收尾消息，真实发现全部丢失
R7-P3-1  [x]  失败路径丢掉"过程记录"的位置 —— 最需要翻记录的时刻恰好提示不到
R7-P3-2  [x]  ToolRegistry 吞掉 InterruptedException 且不恢复标志位
R7-P3-3  [x]  executeConcurrently 的兜底会用"整批失败"覆盖已收到的真实结果
R7-D-1   [ ]  待办：ToolRunner 在中断后继续 get() 剩余 future（当前不可达）——Day 15 收尾维持待办
R7-D-2   [ ]  待办：子 Agent 的 token 用量对用户不可见 ——Day 15 收尾维持待办
```

## 一、本轮结论摘要

**第六轮的修复全部核实到位**：`askLock` 的锁内双重检查、`Output.outputLock` 的每一处访问、
`outsidePaths` 的路径展示、`SubAgentProgress` 的每轮上报 —— 逐点核过，无回退。

**但发现一个 P1，而且是"修一个洞开的另一个洞"**：
第六轮为了修并发审批，把注意力放在了"审批"这条路径上；
而真正的问题在隔壁 —— **`task(mode=full)` 从一开始就被当成只读调用在并发跑**，
只是它平时不弹审批，所以没人注意到它跑在哪个线程上。

| 级别 | 数量 | 一句话 |
|---|---|---|
| P1 | 1 | `task(mode=full)` 与同批调用并发，两个子 Agent 可静默覆盖彼此的修改 |
| P2 | 1 | 子 Agent 被中断时，报告里只剩停止通告，查到的内容全丢 |
| P3 | 3 | 失败丢记录位置 / 中断标志被吞 / 兜底覆盖真实结果 |
| 待办 | 2 | 中断后继续 get（不可达）/ 子 Agent 用量不可见 |

## 二、R7-P1-1 `task(mode=full)` 以"只读"身份参与并发

**位置**：三个文件的交点

- [TaskTool.java:168](../src/main/java/com/clicoding/tool/impl/TaskTool.java)：`isReadOnly()` **无条件**返回 `true`
- [ToolRegistry.java](../src/main/java/com/clicoding/tool/ToolRegistry.java)：`isReadOnly(call)` 只查**工具名**，不看 `arguments`
- [ToolRunner.java](../src/main/java/com/clicoding/agent/ToolRunner.java)：据此把 `task` 划进只读并发批

**失效场景**：

```
模型同一轮发两个 task(mode=full)
  → 两者都是"只读"→ 同一个并发批 → 两个虚拟线程同时跑子 Agent
  → 甲、乙各自对同一个文件"读 → 改 → 原子写"
  → 原子替换保证文件不撕裂，但【后写者基于旧内容】
  → 先写者那笔用户已经批准过的修改【静默消失】
  → 两条工具结果都报成功
```

**实测证据**（顺序断言，`读 → task(full) → 读`）：

```
期望: [start:read_it, end:read_it, start:task, end:task, start:read_it, end:read_it]
实际: [start:task, start:read_it, start:read_it, end:task, end:read_it, end:read_it]
         ↑ task 和两个读操作全部并发跑在一起
```

这直接违反了 `ToolRunner` 类注释里承诺的第二条不变量：
**"任何一次写操作的前后关系都不会被破坏"**。

**根因不是"忘了判断 mode"，而是一个更基础的东西**：

> **用"工具级别"的属性，回答了一个"每次调用都不同"的问题。**

`isReadOnly()` 是**无参**的，它能回答"这个工具会不会改东西"；
但 `task` 的答案是"取决于 `mode`" —— 一个无参方法表达不了这件事。
而当时 day13 的文档里还写着"默认模式下的 task 可以和别的只读工具并发"，
**那句话对只读模式成立，但实现从来没检查过模式** —— 意图与实现脱节。

**修法**：给 `Tool` 加一个**带参数**的重载，默认委托给无参版本：

```java
default boolean isReadOnly(Map<String, Object> arguments) {
    return isReadOnly();          // 不覆盖的工具行为一字不变
}
```

`TaskTool` 覆盖它：`return !MODE_FULL.equalsIgnoreCase(mode(arguments));`

**默认实现保证这是纯增量改动**：现有 9 个工具里只有 `task` 需要覆盖。
比"直接改无参版本的签名"稳妥得多 —— 后者会让所有实现类都被迫改一遍，
而它们本来就没有"取决于参数"这回事。

**顺带补齐的**：`PermissionManager.request` 也加了 `arguments` 维度
（否则只读模式下 `task(full)` 会被放行、然后内部每个写操作逐个失败 —— 用户看到的是一堆莫名其妙的拒绝）。
现在它会在**启动前**就被拒绝。

**行为变化（已验证）**：

| 场景 | 修复前 | 修复后 |
|---|---|---|
| `task` 默认（只读） | 免审批、可并发 | **完全不变** |
| `task(mode=full)` 并发 | 与只读调用并发 ❌ | 单独成批、保持顺序 ✅ |
| `task(mode=full)` 审批 | 免审批 | 先问一次（提示里写明"模式：full（可修改文件）"） |
| `--permission=read-only` 下的 full task | 放行后内部逐个失败 | **当场拒绝** |

> **关于"多一次审批"**：这是有意的取舍。子 Agent 内部每次写**照样各自再问一遍**，
> 所以看起来是两道确认。但第一道问的是另一个问题 ——
> **"要不要启动一个能改文件的子 Agent"**，而提示里写清了模式。
> 在一个即将让自主 Agent 动代码的时刻多问一句，代价可以接受。

## 三、R7-P2-1 被中断时，报告里只剩下停止通告

**位置**：[AgentSubAgentRunner.java](../src/main/java/com/clicoding/agent/AgentSubAgentRunner.java) 的 `composeReport`

**失效场景**：

```java
// 原先的兜底：从历史末尾往回找最后一条有内容的 assistant 消息
String text = result.isCompleted() ? result.textOrEmpty() : lastAssistantText(conversation);
```

看起来等价，其实**永远找错** —— 因为 `AgentLoop` 在每一种非正常结束之前，
都会先补一条**合成的收尾消息**：

```
MAX_ROUNDS        → conversation.addAssistant("[达到轮数上限] …")
LOOP_DETECTED     → conversation.addAssistant("[循环已中断] …")
CONTEXT_EXHAUSTED → conversation.addAssistant("[循环已中断] …")
```

而"非正常结束"恰恰是唯一会用到这条兜底文本的场合。
两个事实一叠加：**报告正文里只剩下那句停止通告，前几轮查到的内容一条都带不回来。**

症状比"没有报告"更糟：主 Agent 被告知"这份报告不完整"，
却看不到任何**已经查到的**东西，只能把整个任务重做一遍。

**修法**：不再翻历史，改成**由监听器自己记** ——
`onTextDelta` 每次都能拿到模型这一轮说的话，取最后一段非空的即可。

> **它绕开了"历史里混着程序生成的文本"这个问题，而不是去猜哪条是合成的。**
> 猜前缀（`[达到轮数上限]`）是脆的：文案一改就失效，而且失效时无声无息。

## 四、R7-P3 问题（3 条）

| # | 问题 | 位置 | 修法 |
|---|---|---|---|
| 1 | **失败路径丢掉记录位置** —— 记录是在跑循环**之前**就开的，所以中途夭折时文件里已经有前面几轮的真实过程；而 `TaskTool` 的失败分支直接 `ToolResult.error(report.text())`，把 `location` 丢了。**最需要翻记录的时刻恰好提示不到。** | [TaskTool](../src/main/java/com/clicoding/tool/impl/TaskTool.java) | 失败分支也挂上附注（文案从"已完成"改成"未完成"）；`Report.failure` 加重载带上 location |
| 2 | **中断标志被吞** —— `ToolRegistry` 的 `catch (Exception e)` 把 `InterruptedException` 当普通异常转成结果，不恢复标志位。项目里 `OpenAiCompatibleProvider` 和 `ToolRunner` 都特意恢复过，唯独这条链漏了。后果：`BashTool` 被打断时不会去 `killProcessTree`，**子进程会留在后台** | [ToolRegistry](../src/main/java/com/clicoding/tool/ToolRegistry.java) | `if (e instanceof InterruptedException) Thread.currentThread().interrupt();` |
| 3 | **兜底覆盖真实结果** —— `executeConcurrently` 的 `catch (RuntimeException)` 会重造 N 条失败，而那时 `results` 里可能已经躺着若干条真实的成功结果。**谎报失败和谎报成功一样有害**：模型会以为那些操作没做成，而它们可能已经写进磁盘了 | [ToolRunner](../src/main/java/com/clicoding/agent/ToolRunner.java) | 只补缺的那些（`while (results.size() < batch.size())`），不覆盖已有的 |

## 五、待办（已记录，当前不可达或收益不抵复杂度）

| # | 问题 | 为什么先不修 |
|---|---|---|
| R7-D-1 | `ToolRunner.await` 在恢复中断标志后**继续循环** `get()` 剩余的 future —— 而 `Future.get()` 会先看 `Thread.interrupted()`，于是剩下没跑完的一律拿到伪造的"被中断"；随后 `close()` 还会 `shutdownNow()` 打断仍在跑的工具 | **全项目目前没有任何中断源**（3 处 `interrupt()` 全是"恢复"而非"发出"）。一旦加"取消当前任务"就会立刻显形 —— 到那时连同取消机制一起设计 |
| R7-D-2 | 子 Agent 的 token 用量只记进它自己的临时 `Conversation`，`Report` 里没有、记录文件里也没有 → **用户看不到子 Agent 花了多少** | 需要给 `Report` 加字段 + 记录文件加事件类型，改动面不小，而它不影响正确性 |

**Day 15 收尾处置**：两项均**维持待办、不动核心代码**。收尾日的改动面控制在
清理命令 + 打包 + 文档三块，不在收官阶段引入并发语义或记录格式变更 ——
真要动 R7-D-1，应连同"取消当前任务"一起设计（见 [day15-testing-packaging.md](day15-testing-packaging.md) §7）。

## 六、本轮确认健康的部分

- **第六轮的修复逐点核实无回退**：`askLock` 锁内双重检查、`Output.outputLock` 覆盖全部 `writer`/`atLineStart` 访问、`outsidePaths` 路径展示、`SubAgentProgress` 每轮上报
- **数量守恒在所有降级路径下成立**：结果数 = 请求数（`AgentLoop` 的"一个都不能少"契约守住了）
- **信号量语义正确**：`acquire` 在 `try` 之外、`release` 在 `finally` 里 —— `acquire` 抛中断时根本不消耗许可
- **资源生命周期**：`Transcript` 开关配对（含异常路径）、`close` 幂等；`/resume` 与正在写的子记录之间不存在交错窗口（子 Agent 同步阻塞在工具调用内，REPL 线程全程被占）
- **递归与深度**：子注册表按名字剔除 `task`，结构上不可能递归；最大嵌套 2 层
- **无死锁**：全项目只有两把锁，且只有 `askLock → outputLock` 一个方向；信号量无交叉等待
- **路径安全**：`labelSuffix` 替换全部路径分隔符与控制字符，恶意 label 已有测试覆盖
- **`Conversation` 的 restore/clear**：子 Agent 从不调用，无污染

## 七、第七轮复现方法

```java
// R7-P1-1：两个 full 模式的 task 会不会并发跑
AtomicInteger inFlight = new AtomicInteger();
AtomicInteger peak = new AtomicInteger();
SubAgentRunner runner = request -> {
    peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
    sleep(80);
    inFlight.decrementAndGet();
    return new SubAgentRunner.Report(true, "done", 1, 1, 80, null);
};
TaskTool task = new TaskTool(runner);
task.setToolSource(() -> List.of(task, readonlyTool));   // 子集必须非空
ToolRegistry reg = new ToolRegistry(
        new DefaultPermissionManager(PermissionMode.AUTO, workspace));
reg.register(task);
new ToolRunner(reg).run(List.of(
        new ToolCall("t1", "task", "{\"prompt\":\"改A\",\"mode\":\"full\"}"),
        new ToolCall("t2", "task", "{\"prompt\":\"改B\",\"mode\":\"full\"}")),
        new AgentListener() { });
// 断言 peak == 1。修复前是 2。
```

> **一条给下一轮的提醒**：本轮的两条重要发现（P1 和 P2）都**不在第六轮的视野里** ——
> 第六轮盯的是"审批会不会同时弹"，而 P1 是"根本不弹的那条路径上，它跑在哪个线程"。
> **修一个洞之后，要把"这个洞周围的邻居"重新看一遍** ——
> 不是因为修错了，而是因为**修的过程会把注意力钉死在一条路径上**。
## 2026-12-14 Plan / 工作流专项核对

本轮新增编排层后处理并回归了以下问题：

- 不能将模型“已完成”作为步骤通过：改由文件条件或真实命令退出码验收；失败最多修正一次，再失败阻塞。
- 不能因为用户使用 auto 权限就允许规划写文件：调查阶段新建仅含四个内置只读工具的注册表，不加载外部 Hook/MCP/技能/子 Agent，并限制读取工作区内路径。
- 取消时中断标记会使 FileChannel 立即关闭：状态提交临时清除标记，保存 BLOCKED 后恢复标记，避免取消状态无法落盘。
- 验收失败证据加上长匹配字符串可能超出快照限额：对整条证据统一限长，并补充边界回归。
- 崩溃后不能自动重做未结束步骤：恢复 RUNNING 为 BLOCKED，用户检查后显式 retry；已通过步骤不重跑。
- 追加日志的半行不能与新事件粘连：加载仅接受完整行，后续追加前截去半行，完整坏行拒绝恢复。
- 多个 CLI 或旧快照不能同时执行同一工作流：执行期文件锁与递增版本共同检查，保存失败发生在步骤副作用之前。
- 新命令可能与既有同名技能冲突：先注册内置命令，跳过同名技能斜杠入口并告警，skill 工具入口仍保留。

专项回归见 `WorkflowTest`；使用、边界与最终验证结果见 `PLAN-WORKFLOW.md` 与 `PLAN-WORKFLOW-IMPLEMENTATION.md`。

