package com.clicoding.cli.command;

import com.clicoding.cli.Repl;
import com.clicoding.workflow.*;
import java.io.IOException;

/** Plan、执行和恢复的终端适配器；展示与核心状态机分离，复用现有 Agent 输出与权限确认。 */
public final class WorkflowCommand implements Command {
    private final String name;
    private final WorkflowService service;
    public WorkflowCommand(String name, WorkflowService service) {
        if (!java.util.Set.of("/plan", "/execute", "/workflow").contains(name)) throw new IllegalArgumentException("未知工作流命令");
        this.name = name; this.service = service;
    }
    @Override public String name() { return name; }
    @Override public String description() {
        return switch (name) { case "/plan" -> "只读生成、导入或审阅计划"; case "/execute" -> "执行当前计划并独立验收"; default -> "查看、恢复工作流及重试阻塞步骤"; };
    }
    @Override public String usage() {
        return switch (name) { case "/plan" -> "/plan [任务 | import <工作区相对路径> | show]";
            case "/execute" -> "/execute"; default -> "/workflow [list | status | view | resume <ID> | retry <步骤ID> | template <文件> <JSON参数>]"; };
    }
    @Override public void execute(String args, Repl repl) {
        repl.runInterruptibly(() -> {
            try { handle(args.trim(), repl); }
            catch (IOException | IllegalArgumentException e) {
                repl.out().error("工作流操作未完成：" + e.getMessage());
                repl.out().info("已发生的文件修改不会回滚。保存异常时请 /workflow resume <ID> 检查状态。");
            }
        });
    }
    private void handle(String args, Repl repl) throws IOException {
        String session = repl.currentTranscript() == null ? "memory" : repl.currentTranscript().meta().id();
        if (name.equals("/plan")) {
            WorkflowRun run;
            if (args.isBlank() || args.equals("show")) run = service.current(session);
            else if (args.startsWith("import ")) run = service.importPlan(args.substring(7).trim(), session);
            else {
                repl.out().info("只读调查并生成计划；生成后输入 /execute 开始执行");
                run = service.generate(args, session, repl.systemPrompt().text(), repl);
            }
            repl.out().assistantEnd(); show(run, repl);
        } else if (name.equals("/execute")) {
            if (!args.isBlank()) throw new IOException("用法：/execute（执行当前会话已审阅的计划）");
            show(service.current(session), repl);
            WorkflowRun run = service.execute(session, repl.systemPrompt().text(), repl, state -> {
                repl.out().workflow(state, false, service.store().file(state.id()));
            });
            repl.out().assistantEnd();
            if (run.status() == WorkflowRun.Status.COMPLETED) repl.out().success("所有步骤已通过机器验收；请按文字标准继续人工审阅");
            else repl.out().warn("工作流已停止：" + run.status() + "。/workflow status 查看；检查修改后 /workflow retry <步骤ID>");
            show(run, repl);
        } else if (args.startsWith("template ")) {
            String[] parts = args.substring(9).trim().split("\\s+", 2);
            if (parts.length != 2 || parts[1].length() > 16_384) throw new IOException("用法：/workflow template <文件> {\"参数\":\"值\"}");
            var json = PlanValidator.JSON.readTree(parts[1]);
            if (json == null || !json.isObject() || json.size() > 16) throw new IOException("模板参数必须为 JSON 对象，最多 16 项");
            java.util.Map<String, String> parameters = new java.util.LinkedHashMap<>();
            var fields = json.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!field.getValue().isTextual()) throw new IOException("模板参数值必须为字符串");
                parameters.put(field.getKey(), field.getValue().asText());
            }
            show(service.importTemplate(parts[0], parameters, session), repl);
        } else if (args.equals("list")) {
            var runs = service.store().list();
            if (runs.isEmpty()) repl.out().info("暂无工作流记录");
            for (var run : runs) repl.out().info(run.id() + "  " + run.status() + "  " + run.plan().goal());
            repl.out().info("最多展示 100 个记录；用 /workflow resume <ID> 选中");
        } else if (args.startsWith("resume ")) {
            show(service.resume(args.substring(7).trim(), session), repl);
            repl.out().warn("未结束的步骤已阻塞；检查文件后 retry。恢复本身不会执行工具");
        } else if (args.startsWith("retry ")) {
            show(service.retry(session, args.substring(6).trim()), repl);
            repl.out().info("已允许重试；输入 /execute 继续");
        } else if (args.isBlank() || args.equals("status") || args.equals("view")) show(service.current(session), repl);
        else throw new IOException("用法：" + usage());
    }
    private void show(WorkflowRun run, Repl repl) {
        if (run == null) { repl.out().info("当前会话没有计划。/plan <任务> 或 /plan import <JSON 文件>"); return; }
        repl.out().workflow(run, true, service.store().file(run.id()));
    }
}
