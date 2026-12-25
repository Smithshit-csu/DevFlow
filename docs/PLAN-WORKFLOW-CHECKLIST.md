# Plan / 工作流手动验证与终端视图

更新于 2026-12-15。按“离线看界面 → 导入校验 → 模型生成计划 → 执行与验收 → 失败恢复”的顺序检查，可以分别定位界面、数据校验、模型或执行器的问题。

## 1. 不调用模型，先看终端视图

在项目根目录执行：

```powershell
mvn test-compile
java -cp 'target/test-classes;target/classes;target/clicoding.jar' com.clicoding.cli.WorkflowPreview --color 88
java -cp 'target/test-classes;target/classes;target/clicoding.jar' com.clicoding.cli.WorkflowPreview --color 40
```

Linux/macOS 的 classpath 分隔符换成 `:`。JAR 必须已经通过 `mvn package` 生成。预览不需要 API Key，不请求模型，不执行文件修改。它用真实 Output 渲染模拟的等待、运行、失败与完成状态，适合先检查字体、颜色和窄屏折行；其中的验收结果只是界面样例。

视图包含整体状态、工作流 ID、通过步骤数、依赖关系、当前步骤、尝试次数，以及停止原因和重试命令。进度条统计验收通过的步骤数量，不代表耗时百分比，也不把正在运行的步骤计为完成。

[纯文本预览样例](workflow-preview.txt) 使用上述真实渲染器生成，展示数据为模拟结果。

实际执行时，每次持久化状态变化都会追加一张紧凑卡片，保留滚动历史。Agent 流式输出、工具结果和权限确认仍穿插显示。没有全屏清屏、固定面板或动画；窄终端自动折行，关闭颜色后仍能通过文字和符号区分状态。

## 2. 检查计划格式与依赖校验

正常 CLI 使用已有模型配置启动：

```powershell
.\run.cmd --max-rounds=60 --plan-max-rounds=40
```

进入后：

```text
/config
/plan import examples/workflow-plan.json
/workflow view
```

预期：预算显示 60/40；出现 READY 卡片和 0/2 通过；create-note 就绪，write-guide 等待 create-note；展示每项文件检查、文字标准、约束和记录路径。导入和查看不会执行步骤，也不产生模型请求，但正常 CLI 启动仍要求已配置 API Key。

再输入：

```text
/plan import examples/workflow-invalid-cycle.json
```

预期：提示依赖存在循环，不创建或执行这份错误计划。随后 `/plan show` 应仍然展示之前有效的计划。这说明模型或文件输入必须先通过 Java 校验。

## 3. 检查真正的模型规划

```text
/plan 阅读工具模块，规划一份实现讲解文档，写入 workflow-demo/tools-report.md，并指定可执行的验收条件
```

预期：先出现只读读取/搜索过程，然后展示结构化计划；生成后仍为 READY，步骤未执行。此时 `workflow-demo/tools-report.md` 不应因为规划而新建；已存在时也不应被改写。可在前后用编辑器或 Get-FileHash 对比相关文件。

检查计划是否真的覆盖需求、路径是否合理、依赖是否正确、机器验收是否足够充分。结构校验不会证明业务方案合理。若调查用满轮数，应出现末轮总结提示，并在计划约束中保存覆盖范围限制。可以用 `--plan-max-rounds=2` 单独重启观察小预算行为；模型若提前总结，则不一定触发上限提示。

这里只检查计划生成。想直接获得代码讲解，可以普通输入问题，不使用 /plan。

## 4. 检查正向执行、可视化进度和产物

为了让预期固定，先重新导入示例：

```text
/plan import examples/workflow-plan.json
/execute
/workflow status
```

在 ask 权限模式下，逐项审阅文件写入请求再决定允许。预期进度为：

```text
0/2：create-note 执行中，write-guide 等待依赖
1/2：create-note 已通过，write-guide 开始执行
2/2：两步都已通过，整体 COMPLETED
```

检查真实文件 `workflow-demo/note.txt` 包含 `workflow-ready`，`workflow-demo/README.md` 同时包含 `workflow-ready` 和 `note.txt`。`/workflow status` 应展示 PASS 证据。再次 /execute 应直接展示已完成状态，不重复执行步骤。

如果实际模型未完成任务，查看工具返回、步骤总结和验收证据；这与单纯的渲染故障是不同问题。步骤修正最多自动进行一次。文件包含检查只能证明对应字面条件，不能证明文档全部正确。

## 5. 检查失败能否挡住后继步骤

```text
/plan import examples/workflow-failure.json
/execute
/workflow status
```

该示例检查命令固定为 `exit 7`。在 ask 模式下，需要允许 `workflow_verify` 命令验收才能真正运行；允许两次或选择本次会话允许该工具后，应看到：

- fail-check 尝试两次，证据包含 exitCode=7，最终 BLOCKED。
- must-wait 仍为 PENDING，尝试次数为 0。
- 进度仍为 0/2；卡片显示失败原因及 `/workflow retry fail-check`。
- `workflow-demo/should-not-run.txt` 在原本不存在时不应由后继步骤创建。

如果拒绝验收命令，会直接阻塞，通常只有一次尝试；这是权限路径的预期行为，不会自动反复请求授权。也可使用 `--permission=read-only` 重启观察命令验收被拒绝。

## 6. 检查取消与重启恢复

在一个较长工作流执行中按 Ctrl+C，记录 ID。然后退出并重启，不要使用 --no-session：

```text
/workflow list
/workflow resume <工作流ID>
/workflow view
```

预期：已完成步骤保留 PASSED；异常退出时仍处于 RUNNING 的步骤转成 BLOCKED；恢复动作不执行工具。先检查已修改的文件，再决定：

```text
/workflow retry <阻塞步骤ID>
/execute
```

retry 只恢复可执行资格，execute 才运行。外部副作用不会自动回滚，执行过的命令也不保证可以安全重复。恢复不会自动复验 PASSED 步骤，期间手动改过文件时需要自行核对。

## 7. 自动回归入口

```powershell
mvn '-Dtest=WorkflowTest,WorkflowViewTest,ConfigLoaderTest' test
mvn test
mvn package
```

WorkflowTest 检查规划、执行、验收、取消和恢复；WorkflowViewTest 检查真实验收进度、依赖合流、失败提示、完整审阅信息、窄屏及控制字符过滤；ConfigLoaderTest 检查轮次配置。它们是离线可控测试，不能代替真实模型在业务项目中的完成效果评测。

本阶段实际执行 `mvn test`：502 项测试，500 项通过、2 项平台相关跳过，0 失败、0 错误；`mvn package` 已更新可运行 JAR。新增 6 项 UI 回归全部通过。
