# 工作流、角色、技能、Hook 与评测整合

更新日期：2026-12-16。实施步骤与验证结果见 [WORKFLOW-INTEGRATION-PLAN.md](WORKFLOW-INTEGRATION-PLAN.md)。

## 1. 三种轮次预算

| 配置字段 | 命令行 | 环境变量 | 默认值 |
|---|---|---|---|
| maxRounds | --max-rounds | CLICODING_MAX_ROUNDS | 30 |
| planMaxRounds | --plan-max-rounds | CLICODING_PLAN_MAX_ROUNDS | 20 |
| subAgentMaxRounds | --sub-agent-max-rounds | CLICODING_SUB_AGENT_MAX_ROUNDS | 20 |

沿用默认值 < 配置文件 < 环境变量 < 命令行优先级。执行/子任务允许 1~200 轮，规划允许 2~200 轮。非法值告警并使用对应默认值。`/config` 显示三个实际预算。

```powershell
.\run.cmd --max-rounds=60 --plan-max-rounds=40 --sub-agent-max-rounds=25
```

maxRounds 控制普通任务和工作流每次 Agent 步骤尝试，subAgentMaxRounds 控制 task 工具内部子任务。步骤可指定 maxRounds，只能进一步收窄全局预算。一次主轮请求可能启动多个工具/子任务，子任务和上下文压缩产生的模型调用应分别计量。

## 2. 步骤角色与技能

旧 JSON 计划继续作为 type=agent、role=general 的步骤执行。新增可选字段：

```json
{
  "type": "agent",
  "role": "coder",
  "mode": "full",
  "skills": ["workflow-report"],
  "maxRounds": 15
}
```

| 角色 | 职责 | 能力上限 |
|---|---|---|
| general | 通用任务 | 沿用原有工具权限 |
| coder | 实现及回归 | 沿用原有工具权限 |
| researcher | 调查并说明覆盖范围 | 内置文件读取、搜索及历史输出检索 |
| reviewer | 只读审查与证据说明 | 同上，不提供写、Shell、task、MCP 工具 |

general/coder 也可以 mode=read-only 进一步收窄。只读角色不能声明 mode=full，也不能在 checks 中附带命令；需要测试时增加独立命令步骤。受限工具注册表继承原权限与工具 Hook。角色不是操作系统沙箱，受信任的外部 Hook 仍是用户配置的代码。

角色当前为四种内置配置，不支持动态角色文件或按步骤切换模型。它们使用独立 Conversation 执行步骤；task 子 Agent 仍通过原有工具启动，本阶段为它新增独立预算，没有加入后台任务或可恢复子 Agent 调度。

skills 会在创建、恢复和执行计划时验证引用，并在步骤上下文中确定性注入正文，不依赖模型自行调用 skill 工具。每步最多四个技能，合计正文不超过 24000 字符，超限拒绝而不截断规范；单个技能文件读取上限为 64 KiB。技能目录仍在启动时扫描，修改后需要重启。

普通斜杠技能队列仍属于下一条普通聊天。工作流应通过步骤 skills 明确绑定；`/skill-name` 后 `/execute` 不会自动把该队列当成所有步骤的技能。

## 3. 运行组合示例

首次使用，把 `examples/skills/workflow-report.md` 放到项目 `.clicoding/skills/workflow-report.md`，然后启动程序：

```text
/plan import examples/workflow-integrated.json
/workflow view
/execute
```

流程为 researcher 只读调查 → coder 加载技能写报告 → command 调用独立 Java 校验 → reviewer 只读审查。写入和命令继续通过工具权限确认。

每步仍需机器 checks。文件标记检查只证明字面条件，样例中的报告准确性还需结合 reviewer 输出及人工审阅。

## 4. 工作流事件与工具来源

新增事件：

| 事件 | matcher 对象 | 处理语义 |
|---|---|---|
| WorkflowStart | workflow ID | 显式拒绝或执行故障阻止启动 |
| StepStart | step ID | 每次尝试之前触发；拒绝时不增加实际尝试次数 |
| StepPassed | step ID | PASSED 保存后通知；拒绝/故障仅警告，不改写事实 |
| StepBlocked | step ID | BLOCKED 保存后通知 |
| WorkflowEnd | workflow ID | 正常完成、阻塞或异常退出后的通知；异常状态为 ERROR |

工作流已完成/已阻塞时直接 execute 不产生新的生命周期事件。用户 retry 后再 execute 才是新一次运行。取消时优先清理进程并保存状态，不再启动后续外部通知 Hook。

通过 stdin JSON 传递 workflow_id、step_id（步骤事件）、status、attempt。步骤开始时 status 是当时已保存的工作流状态，attempt 是即将开始的尝试编号。工具 Pre/Post 事件也会继承工作流来源，但 matcher 仍匹配工具名，避免已有规则失效。HookScope 通过可继承线程上下文关联工具与子 Agent，退出步骤后恢复之前上下文。

配置示例见 `examples/workflow-hooks.json`。要启用项目 Hook，先审阅配置放入 `.clicoding/hooks.json`，启动查看指纹提示，再使用 `--trust-project-hooks=<指纹>` 启用。修改配置后需重新审阅新指纹；`--no-hooks` 禁用全部。

完成通知可以用于审计与提示，不能代替工作流 checks。PostToolUse 和完成事件都不能撤回已经发生的文件修改。

## 5. 命令步骤

```json
{
  "id": "test",
  "type": "command",
  "description": "运行回归测试",
  "dependsOn": ["code"],
  "expectedFiles": [],
  "command": "mvn test",
  "timeoutSeconds": 120,
  "acceptanceCriteria": "测试通过并确认目标产物",
  "checks": [{"type":"file_exists", "path":"target/test-classes/com/clicoding/workflow/WorkflowIntegrationTest.class"}]
}
```

示例使用本项目的测试产物；其他项目应替换成对应的普通产物文件路径。

命令步骤不请求模型，通过局部 workflow_command 工具执行；保留 Pre/PostToolUse、权限、Trace、Artifact 和取消通道。只有真实退出码为 0 且未超时才进入 checks；非零、超时或权限拒绝直接阻塞。命令步骤不自动用模型修正。Agent 步骤的验收失败仍允许一次模型修正。

命令超时范围 1~120 秒，stdout/stderr 各有展示上限，结果标明截断。沿用 ProcessIO 清理进程与后代并移除应用密钥环境变量。命令步骤不能携带 Agent 角色、技能或轮次字段。

## 6. 参数化模板

```text
/workflow template examples/workflow-template.json {"label":"demo-ready","purpose":"验证参数化流程"}
/plan show
/execute
```

模板参数以 JSON 对象传入，CLI 模板文件参数使用不含空格的工作区相对路径。实例化只生成 READY 计划，审阅后才执行。示例命令会生成工作区根下 template-output.txt。

模板结构为 name、parameters、plan，参数支持：

- text：普通说明，最多 1000 字符，不接收控制字符。
- path：工作区相对路径，按实际路径边界校验。
- token：用于命令参数，仅接收以字母或数字开头的字母、数字、下划线、点、斜杠和连字符，最多 128 字符。

参数可以提供 defaultValue，缺少必填或提供未知参数都报错。替换在 JSON 树的字符串值内进行，禁止替换字段名；引号等内容按 JSON 序列化，不会变成新字段。command 字段只允许 token 类型插值；含空格、引号、分号、&、百分号或嵌套占位符的命令参数会被拒绝。实例化后重新走计划与路径校验。

这只限制参数插值的结构，模板作者写入的命令本身仍是实际可执行命令，依照现有工具权限审阅。命令不提供操作系统级路径隔离。运行日志保存展开后的固定计划，恢复时不重新加载模板或修改原计划。

## 7. 工作流级评测

```powershell
.\run.cmd workflow-eval --suite=evals/workflow.json --repeats=1
.\run.cmd workflow-eval --suite=evals/workflow.json --repeats=3 --out=target/workflow-evals
```

默认 scripted，不需要 API Key，也不调用真实模型，但会执行可信清单中的本地命令和 Hook。`--live` 才使用真实 Provider，产生模型调用费用。每个场景使用独立临时工作区、技能目录、状态日志、历史产物和 Trace，不自动加载用户/项目外部 Hook。

评测入口也接受 --sub-agent-max-rounds，清单中的 subAgentMaxRounds 只能收窄该全局上限。预算太小时，完整回放场景应失败，从而明确暴露子任务提前结束。

固定清单覆盖十个场景：角色技能混合流程、验收后修正、开始 Hook 拦截、只读权限拒绝命令、非零退出码、磁盘恢复并跳过已通过步骤、只读角色阻止写入、完成通知不回滚结果、命令超时、超过八轮的子 Agent。

报告包含：

- scenarioPassRate：预期状态、步骤尝试次数与外部产物断言是否全部符合。
- workflowCompletionRate：实际到达 COMPLETED 的比例；预期阻塞场景不会算作完成。
- 每个步骤的状态、累计尝试、通过/阻塞数量、额外尝试数量。
- Trace 中的模型调用数、工具调用数、已知 token 用量及 usage 未知调用数。
- 首次阻塞快照、恢复后的状态、独立断言错误、总耗时和工作区路径。

额外尝试包括自动修正和显式重试，不应将两者混称为自动修正次数。脚本 usage 未知时不推算真实 token。回放可要求前序工具结果包含预期证据，并验证脚本全部消费，防止子任务提前结束被误当成功。

外部 assertions 独立于计划 checks，支持 exists、not_exists、contains、equals；故意改错外部断言时，即使工作流 COMPLETED 也应报告场景 FAIL。清单超时覆盖工作区准备、执行和断言；超时中断模型/工具并报告 TIMEOUT。默认 60 秒，允许 1~300 秒。

这套评测验证编排行为。scripted 通过率不代表真实模型效果，真实业务能力仍需在有质量的验收测试与 live 对照中测量。

本阶段 `mvn verify` 已通过（521 项，0 失败/错误，2 项平台跳过）；十场景三次重复共 30 项均符合预期，其中 18 次实际完成、12 次预期阻塞。具体报告与打包 CLI 试跑位置见 [实施记录](WORKFLOW-INTEGRATION-PLAN.md)。
