# Plan 与工作流：使用、架构与验证

2026-12-16 已增加独立子 Agent 预算、步骤角色与技能、工作流 Hook、命令步骤、参数模板和工作流级评测。当前协议与运行示例见 [WORKFLOW-INTEGRATION.md](WORKFLOW-INTEGRATION.md)；本文其余内容保留首版行为说明，关于“未实现工作流评测”的描述为首版范围。

本阶段实现于 2026-12-14。Plan 把长任务拆成可审阅的步骤；工作流按依赖执行并独立验收，记录已经完成的部分，失败后可以有依据地继续。

终端可视化与逐项验收步骤见 [PLAN-WORKFLOW-CHECKLIST.md](PLAN-WORKFLOW-CHECKLIST.md)。`/plan show`、`/workflow view` 和 `/workflow status` 展示进度卡片及完整审阅信息；执行中每次状态变更追加紧凑卡片，包含依赖、真实验收进度、尝试次数和失败原因。离线可用 WorkflowPreview 预览，模拟状态不执行工具。

2026-12-15 轮次修复：普通任务与工作流每次步骤尝试默认 30 轮，规划调查默认 20 轮，最后一轮仅总结已有发现与未覆盖范围。可用 `--max-rounds=60 --plan-max-rounds=40` 调整，`/config` 查看实际值。配置文件字段为 `maxRounds / planMaxRounds`，环境变量为 `CLICODING_MAX_ROUNDS / CLICODING_PLAN_MAX_ROUNDS`；沿用文件 < 环境变量 < 命令行优先级。执行允许 1~200 轮，规划允许 2~200 轮，非法值告警并恢复默认。

这里一轮表示一次 Agent 主请求，可以包含多个工具调用。规划预算包含最后的总结请求，之后还有一次单独的 JSON 生成请求；上下文摘要也可能额外调用模型。调查用满预算后生成的计划会保留覆盖范围提示，不能据此声称已经读完整个仓库。取消、不完整响应、上下文耗尽及重复调用检测仍会停止调查。

`/plan 阅读整个项目，告诉我工具模块是怎么实现的` 会生成待执行的阅读与讲解计划，需要 `/execute` 推进。只想直接获得讲解，可以普通输入 `阅读工具模块的核心代码，讲解注册、权限、执行与结果回传`。只读讲解可使用 `--permission=read-only`。

## 1. 从终端使用

在项目根目录启动原有程序，沿用原来的模型配置与权限设置：

```powershell
.\run.cmd
```

输入以下命令：

```text
/plan 为当前项目增加一个配置校验功能，同时补充回归测试
/plan show
/execute
/workflow status
/workflow list
```

`/plan <任务>` 先调查仓库，再生成结构化计划。调查仅使用内置 `read_file/list_dir/glob/grep`，不执行写工具、shell、子 Agent、技能、MCP 或 Hook。即使启动时选择 auto 权限，规划阶段也保持这条边界。规划会产生模型调用费用。

计划生成后会显示 ID、状态版本、约束、步骤依赖、预期文件、文字标准和每项机器检查。生成不会开始执行。`/execute` 明确选择当前会话的计划并启动执行；写文件和验收命令继续遵守 ask/auto/read-only 权限。计划审阅不代替工具权限确认。

也可以编辑 JSON 后导入，而不消耗规划阶段的模型调用：

```text
/plan import examples/workflow-plan.json
/execute
```

仓库中的示例会创建 `workflow-demo/note.txt` 与 `workflow-demo/README.md`。导入只接收工作区内的相对路径，文件最大 96 KiB；完整格式见该示例。导入后执行步骤依然需要已配置模型。**离线回归用脚本 Provider，CLI 正常执行用真实 Provider**，二者不能混为真实模型效果。

## 2. Plan 数据与约束

| 字段 | 用途 |
|---|---|
| `goal / constraints` | 全局目标及约束，每步执行都会注入 |
| `steps[].id` | 稳定定位步骤，用于依赖、验收记录和重试 |
| `description / expectedFiles` | 当前步骤与预期产物 |
| `dependsOn` | 前置步骤 ID，必须已经验收通过才能运行 |
| `acceptanceCriteria` | 人工审阅和模型执行时使用的文字标准 |
| `checks` | 由 Java 执行器独立判断的机器验收 |

计划最多 12 步，每步 1~4 项机器检查。重复 ID、未知依赖、依赖循环、越界路径、不支持的检查、超限字段、重复 JSON 键、多余状态字段和尾随 JSON 都会被拒绝。模型不能提交 PASSED 或 COMPLETED。

`expectedFiles` 是说明字段，`constraints` 是传给模型的约束，两者不是操作系统路径沙箱。真正的工具授权仍由原有 PermissionManager 把关；当前工作区内的 JSON 计划也要审阅后执行。

## 3. 架构和执行过程

```mermaid
flowchart TD
  CLI[WorkflowCommand：plan / execute / workflow] --> Service[WorkflowService：会话当前计划]
  Service --> Generator[PlanGenerator]
  Generator --> Investigate[只读 AgentLoop：默认 20 轮，末轮总结]
  Investigate --> JSON[无工具限额请求：3072 output tokens]
  JSON --> Validator[PlanValidator：格式 / DAG / 路径]
  Service --> Engine[WorkflowEngine：依赖就绪后串行执行]
  Engine --> Step[AgentStepExecutor：独立步骤上下文]
  Step --> Loop[原有 AgentLoop / 工具权限 / Hook]
  Engine --> Verify[WorkflowVerifier：独立验收]
  Verify --> Registry[workflow_verify：权限 / Hook / Trace / Artifact]
  Verify --> Pass{机器验收通过?}
  Pass -->|是| Next[标记 PASSED，推进下一步]
  Pass -->|否，允许修正| Repair[注入失败证据，仅修正一次]
  Repair --> Step
  Pass -->|拒绝 / 中断 / 再次失败| Block[BLOCKED，等待用户处理]
  Service --> Store[WorkflowStore：JSONL 状态事件]
  Engine --> Store
```

各职责对应 `workflow` 包，底层 `agent/llm/tool` 没有反向依赖 CLI 或工作流；Main 负责组装。

每步新建 Conversation，输入全局目标、约束、当前任务、验收条件和**直接依赖**的有界总结与证据。大段前序工具输出不复制到下一步；必要时重新读文件或使用现有历史输出工具。步骤内仍使用原来的上下文压缩器和工具执行机制。

执行器按依赖就绪顺序串行运行，所以 JSON 中步骤写在前面不代表一定先执行。步骤状态从 `PENDING → RUNNING → PASSED`，出现失败则进入 `BLOCKED`。总体只有所有步骤 PASSED 后才是 COMPLETED。

模型返回完整回答后才开始独立验收：

| 检查类型 | 条件 | 边界 |
|---|---|---|
| `file_exists` | 指定路径为普通文件 | 每次重新检查工作区边界 |
| `file_contains` | UTF-8 文件包含 `value` | 最大读取 256 KiB；超限失败，不按部分内容放行 |
| `command` | 进程在时限内以 0 退出 | `timeoutSeconds` 为 1~120；真实退出码；移除应用密钥环境变量；超时/取消清理进程 |

验收使用局部工具 `workflow_verify`，没有加入模型可调用的工具清单，所以不会改变原有 12 个内置工具的协议。验收命令采用现有平台 shell：Windows 为 cmd，其他平台为 sh。命令检查只判断退出状态；需要业务断言时，把断言写进测试或校验程序，通过非零退出码表达失败。

每项证据最多 6000 字符。命令 stdout/stderr 各保留有界输出，完整性标记写在结果中；普通工具历史输出仍走原来的快照机制。文字标准与机器检查不等价：比如文件中存在关键字，只能证明字面条件成立。是否满足完整业务语义，取决于验收测试质量和人工审阅。

验收执行了但未通过时，允许模型根据失败证据修正一次，再用**同一份检查**复验。模型调用异常、轮数耗尽、响应残缺、取消、权限拒绝或 PreToolUse 拦截直接阻塞。用户显式 retry 后有新一轮最多两次尝试；attempts 保留累计次数。

`/trace` 可以查看工作流下的模型与工具统计。轨迹新增 `plan/workflow/workflow_step` span，原有 Agent/LLM/工具 span 自动关联。状态事件保存计划、步骤总结和验收证据，不保存步骤完整 Conversation。

## 4. 保存、取消与恢复

默认记录位置为当前项目会话目录下：

```text
~/.clicoding/projects/<workspace>/workflows/<workflow-id>.jsonl
```

每行是 `event + run`，run 包含完整计划与状态快照。事件包括 `plan_created / step_started / verification_failed / step_passed / step_blocked / workflow_resumed / retry_requested`。状态版本逐次递增，计划内容在同一个工作流 ID 下不可更改。修改计划要重新生成或导入，得到新的 ID。

状态先写入并 force，再发布到界面或开始步骤副作用。写入失败则停止推进。单个日志最大 4 MiB；恢复忽略末尾未换行的半条记录，下一次写入时截掉半条，完整记录损坏则报错。文件锁覆盖整个执行过程，配合版本检查拒绝另一进程或旧快照重复执行。

运行中按 Ctrl+C 可以取消，已产生的文件修改会保留，不自动回滚。可按以下顺序恢复：

```text
/workflow list
/workflow resume <完整工作流ID>
/workflow status
# 自行检查文件、命令结果，必要时手动修正
/workflow retry <步骤ID>
/execute
```

恢复不执行工具；上次仍为 RUNNING 的步骤会变成 BLOCKED，因为无法证明副作用有没有完成。已经 PASSED 的依赖会跳过，未完成的后继继续等待。这是“检查后重试”，不提供外部命令的 exactly-once 保证。恢复后也不会自动复验已完成步骤，外部修改过文件时应人工核对或创建新计划。

`/resume` 恢复聊天会话，`/workflow resume` 选择工作流；两者是独立入口，切换聊天不会自动执行其他会话的计划。`--no-session` 时工作流只保存在内存中（最多保留 100 个记录、32 个会话选择），程序退出后消失。`/clear` 清理聊天上下文，不删除当前工作流。工作流日志可单独归档；`/sessions --clean` 不负责删除它们。

## 5. 手动与自动验证

正向验证：启动 CLI，导入示例，审阅后 `/execute`。预期两个步骤各通过机器验收，工作流 COMPLETED，并出现两个示例文件。

失败验证：复制示例 JSON，把第一步检查的 value 改成不会写入的标记，描述保持原样；导入后运行。模型可能根据证据修复它。如果两次仍不匹配，应 BLOCKED，第二步保持 PENDING。更稳定的失败例是将 checks 改成 `[{"type":"command","command":"exit 7","timeoutSeconds":5}]`，这项检查会始终失败，不能被“完成了”的回答覆盖。

权限验证：使用 `--permission=ask` 启动并将验收设为 `command`，执行时观察 `workflow_verify` 权限确认；拒绝后应 BLOCKED。`--permission=read-only` 下命令验收会被直接拒绝。

恢复验证：一个步骤验收通过后，在后续工具调用中 Ctrl+C，记下工作流 ID，重启程序，执行 resume/status/retry/execute。已完成步骤不应再次执行；被取消的步骤必须经显式 retry 才能继续。

离线回归命令：

```powershell
mvn '-Dtest=WorkflowTest' test
mvn test
mvn verify
```

专项测试覆盖协议拒绝、依赖顺序、虚假完成、一次修正、独立命令退出码与超时、权限及 Hook 拦截、真实 Agent 工具链、规划只读边界、取消落盘、半行恢复、故障阻止执行、工作区隔离、锁和版本冲突、导入保护以及追踪关联。

## 6. 本阶段范围

提供固定计划、串行依赖调度、独立验收、有限修正、文件日志与人工恢复。尚未实现可视化编辑、运行中自动改计划、并行 DAG 调度、分布式队列和工作流级基准对照。现有 eval 仍评测原 AgentLoop；本次通过独立的 WorkflowTest 验证新编排层，没有把离线通过率当成真实模型成功率。
