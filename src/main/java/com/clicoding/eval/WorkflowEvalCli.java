package com.clicoding.eval;

import com.clicoding.config.*;
import com.clicoding.llm.openai.OpenAiCompatibleProvider;
import java.nio.file.Path;

/** 工作流级评测独立入口，默认脚本回放；清单中的本地命令和 Hook 按清单显式执行。 */
public final class WorkflowEvalCli {
    private WorkflowEvalCli() {}
    public static int run(String[] args) {
        try {
            LaunchOptions options = new LaunchOptions(args);
            if (options.enabled("help")) {
                System.out.println("clicoding workflow-eval --suite=evals/workflow.json --out=target/workflow-evals --repeats=1 --max-rounds=30 --timeout-seconds=60 [--live]");
                System.out.println("默认离线；可信清单中的命令和 Hook 在本机执行。场景通过率与工作流完成率分别统计。");
                return 0;
            }
            boolean live = options.enabled("live");
            AppConfig config = ConfigLoader.load(args);
            if (live && !config.hasApiKey()) throw new IllegalArgumentException("live 评测需要配置 API Key");
            var report = new WorkflowEvaluationRunner().run(Path.of(options.get("suite", "evals/workflow.json")),
                    Path.of(options.get("out", "target/workflow-evals")), Integer.parseInt(options.get("repeats", "1")), live,
                    Integer.parseInt(options.get("max-rounds", "30")), Integer.parseInt(options.get("timeout-seconds", "60")),
                    config.subAgentMaxRounds(),
                    task -> live ? new OpenAiCompatibleProvider(config) : new ScriptedProvider(task.path("script")));
            System.out.println("工作流评测 " + report.get("mode") + "，场景通过=" + report.get("passed") + "，失败=" + report.get("failed")
                    + "，工作流完成=" + report.get("workflowsCompleted"));
            System.out.println("报告：" + report.get("reportFile"));
            return ((Number) report.get("failed")).longValue() == 0 ? 0 : 1;
        } catch (Exception e) { System.err.println("工作流评测失败：" + e.getMessage()); return 1; }
    }
}
