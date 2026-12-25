# 终端展示设计

2026-12-15 新增工作流进度卡片：`/plan show`、`/workflow view` 和 `/workflow status` 展示依赖与验收详情，执行中状态变化时自动追加紧凑视图。仅 PASSED 计入进度，展示失败原因及准确的 retry 命令，支持纯文本和窄屏折行。使用真实渲染器的无 API 预览和逐项验证见 [Plan / 工作流验收清单](PLAN-WORKFLOW-CHECKLIST.md)。

2026-11-04 后续更新：已增加运行中 Ctrl+C 取消与 `/trace` 汇总；下方“不包含运行中取消”描述的是 2026-11-02 的 UI 阶段。新实现与验证见 [Agent 工程扩展](AGENT-ENGINEERING.md)。

更新日期：2026-11-02。保留 JLine 终端交互，参考 Claude Code 风格，以留白、暖橙色、角色标记和紧凑工具树重新组织信息。

## 展示与操作

| 场景 | 展示 |
|---|---|
| 启动 | 圆角卡片：模型、Provider、工作区、工具数、权限模式；auto 模式额外提示 |
| 输入 | 分隔线、模型和权限状态、命令提示，以及 `❯` 输入符 |
| 等待 | `✻ 正在思考` 与轮数；这是静态状态提示 |
| Agent 回复 | 首行 `●`，后续行缩进；分片立即输出，保留 Markdown 原文及代码块 |
| 工具调用 | Read / Edit / Search / Bash / Agent 等标题与关键参数；省略内容正文 |
| 工具结果 | `⎿` 状态、编号、工具名、耗时，成功预览 4 行、失败预览 5 行；长行缩略 |
| 详情 | `/details` 查看最近结果；`/details 3` 查看编号 3 的正文和完整附注 |
| 权限确认 | 完整操作说明自动折行，提供编号和字母选项 |
| 统计 | 本轮耗时、输入/输出 Token、上下文占用百分比 |

工具预览只改变展示，模型仍接收原有工具结果。`/details` 不重新执行工具；如果工具本身已经截断输出，界面无法恢复被工具丢弃的部分。

## 权限操作

```text
  需要授权 · edit_file

  编辑 src/auth/Login.java

  1. 允许这一次  [y]
  2. 本次会话允许此工具  [a]（含子 Agent）
  3. 拒绝  [n / Enter]
  输入编号后回车；Ctrl+C 取消

  选择 [默认 3] ❯
```

输入 `1/y/yes` 允许一次，`2/a/all` 允许本次会话的该工具，`3/n/no` 或空回车拒绝。Ctrl+C、Ctrl+D 仍按拒绝处理。编号选项需要输入后回车。会话授权包含子 Agent 的同名工具，沿用已有权限策略。

## 实现与边界

`Output` 缓存最近 20 个完成结果。批量只读工具先报告调用、再按请求顺序返回结果，因此使用 FIFO 队列把标题和结果对应起来。完整结果展示块持有输出锁，避免子 Agent 进度插入块中。

`/clear` 和切换会话会清理缓存；编号不复用，避免滚动记录里的旧编号指向新的结果。更早内容沿用原有会话记录机制保存。

沿用 `NO_COLOR` 和终端能力检测，使用终端现有背景色；中文卡片按显示列折行，宽度在每次输出时读取。不使用全屏清屏或光标重绘，保留滚动历史。流式文字由终端自然换行。

本版本不包含实时动画、方向键菜单、Markdown 语法高亮或运行中取消功能。

## 离线预览

样例使用真实 `Output`，无需 API Key，不执行样例中的文件修改或模型调用：

```powershell
mvn test-compile
java -cp 'target/test-classes;target/classes;target/clicoding.jar' com.clicoding.cli.TerminalPreview --color 88
java -cp 'target/test-classes;target/classes;target/clicoding.jar' com.clicoding.cli.TerminalPreview --color 40
```

[纯文本样例](terminal-preview.txt) 由该入口直接生成，样例中的 24 项测试是模拟内容。

实际验证：`mvn test`、`mvn package`，最终 406 项测试，失败 0、错误 0、跳过 1。新增 11 项测试覆盖分片一致性、空回复、结果展开、批量结果对应、审批折行与范围、参数隐藏、缓存淘汰和清理、控制字符、编号快捷键、完整附注和窄屏布局。另检查了普通宽度和 40 列彩色样例，未调用真实模型 API。

本次已更新 `target/clicoding.jar`，运行 `run.cmd` 或 `./run.sh` 即可使用新版。
