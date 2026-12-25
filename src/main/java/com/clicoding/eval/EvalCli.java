package com.clicoding.eval;

import com.clicoding.config.*;
import com.clicoding.llm.openai.OpenAiCompatibleProvider;
import java.nio.file.Path;
import java.util.Map;

/** 评测命令入口，默认离线；真实模型调用必须由 --live 明确选择。 */
public final class EvalCli {
    private EvalCli() {}
    public static int run(String[] args) {
        try {
            LaunchOptions options = new LaunchOptions(args);
            if (options.enabled("help") || java.util.Arrays.asList(args).contains("-h")) {
                System.out.println("clicoding eval --suite=evals/smoke.json --out=target/evals --repeats=1 --max-rounds=10 --timeout-seconds=60 [--compact=rule|llm] [--live]");
                System.out.println("快照选项：--artifacts=on|off，或用 --compare=artifacts 顺序运行关闭组和开启组。");
                System.out.println("默认 scripted 离线回放；--live 才会调用已配置模型。清单中的验收命令在本机执行。");
                return 0;
            }
            boolean live = options.enabled("live");
            AppConfig config = ConfigLoader.load(args);
            if (live && !config.hasApiKey()) throw new IllegalArgumentException("live 评测需要已配置的 API Key");
            String artifacts = options.get("artifacts", "on");
            if (!artifacts.equals("on") && !artifacts.equals("off")) throw new IllegalArgumentException("--artifacts 仅支持 on 或 off");
            String compare = options.get("compare");
            if (compare != null) {
                if (!compare.equals("artifacts") || options.get("artifacts") != null) {
                    throw new IllegalArgumentException("使用 --compare=artifacts 时请省略 --artifacts");
                }
                Map<String, Object> baseline = runOne(options, config, live, false);
                Map<String, Object> candidate = runOne(options, config, live, true);
                Map<String, Object> comparison = EvaluationComparison.compare(baseline, candidate);
                Path comparisonFile = Path.of(candidate.get("reportFile").toString()).resolveSibling("comparison.json");
                save(comparisonFile, comparison);
                print(baseline);
                print(candidate);
                System.out.println("对照报告：" + comparisonFile);
                return (EvaluationMetrics.number(comparison, "losses") == 0
                        && EvaluationMetrics.number(comparison, "excludedEnvironmentPairs") == 0
                        && EvaluationMetrics.number(candidate, "failed") == 0) ? 0 : 1;
            }
            Map<String,Object> report = runOne(options, config, live, artifacts.equals("on"));
            print(report);
            return EvaluationMetrics.number(report, "failed") == 0 && EvaluationMetrics.number(report, "environmentErrors") == 0 ? 0 : 1;
        } catch (Exception e) { System.err.println("评测失败：" + e.getMessage()); return 1; }
    }

    private static Map<String, Object> runOne(LaunchOptions options, AppConfig config, boolean live,
                                              boolean artifacts) throws java.io.IOException {
        String compaction = options.get("compact", "rule");
        if (!compaction.equals("rule") && !compaction.equals("llm")) throw new IllegalArgumentException("--compact 仅支持 rule 或 llm");
        Map<String,Object> report = new EvaluationRunner().run(
                Path.of(options.get("suite", "evals/smoke.json")), Path.of(options.get("out", "target/evals")),
                Integer.parseInt(options.get("repeats", "1")), live,
                Integer.parseInt(options.get("max-rounds", "10")), Integer.parseInt(options.get("timeout-seconds", "60")),
                compaction.equals("llm"), artifacts,
                task -> live ? new OpenAiCompatibleProvider(config) : ScriptedProvider.forTask(task, artifacts));
        if (live) {
            report.put("model", config.model());
            report.put("temperature", config.temperature());
            report.put("maxTokens", config.maxTokens());
            save(Path.of(report.get("reportFile").toString()), report);
        }
        return report;
    }

    private static void save(Path path, Map<String,Object> value) throws java.io.IOException {
        new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(path.toFile(), value);
    }

    private static void print(Map<String,Object> report) {
        System.out.println("评测模式=" + report.get("mode") + "，快照=" + report.get("artifactsEnabled")
                + "，通过=" + report.get("passed") + "，失败=" + report.get("failed")
                + "，环境故障=" + report.get("environmentErrors"));
        System.out.println("报告 " + report.get("reportFile"));
    }
}
