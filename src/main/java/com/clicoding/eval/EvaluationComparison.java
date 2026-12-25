package com.clicoding.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 按任务和重复序号对齐两组试验，单独统计环境故障和两组均通过时的开销。 */
final class EvaluationComparison {
    private EvaluationComparison() {}

    private record TrialKey(String task, int repeat) {}

    static Map<String, Object> compare(Map<String, Object> baseline, Map<String, Object> candidate) {
        for (String field : List.of("suiteSha256", "mode", "repeats", "maxRounds", "timeoutSeconds",
                "compaction", "systemPromptVersion", "model", "temperature", "maxTokens")) {
            if (!Objects.equals(baseline.get(field), candidate.get(field))) {
                throw new IllegalArgumentException("对照配置不一致：" + field);
            }
        }
        if (!Boolean.FALSE.equals(baseline.get("artifactsEnabled"))
                || !Boolean.TRUE.equals(candidate.get("artifactsEnabled"))) {
            throw new IllegalArgumentException("对照需要依次传入关闭和开启快照的报告");
        }

        var baselineTrials = index(baseline);
        var candidateTrials = index(candidate);
        if (!baselineTrials.keySet().equals(candidateTrials.keySet())) {
            throw new IllegalArgumentException("两组试验无法按任务及重复序号完整配对");
        }
        List<Map<String, Object>> pairs = new ArrayList<>();
        List<Map<String, Object>> beforePassed = new ArrayList<>();
        List<Map<String, Object>> afterPassed = new ArrayList<>();
        int eligible = 0, gains = 0, losses = 0, bothFail = 0, actualUsagePairs = 0;
        long actualPromptDelta = 0, actualCompletionDelta = 0;
        for (var entry : baselineTrials.entrySet()) {
            TrialKey key = entry.getKey();
            var before = entry.getValue();
            var after = candidateTrials.get(key);
            String beforeStatus = before.get("status").toString();
            String afterStatus = after.get("status").toString();
            boolean comparable = !"ENV_ERROR".equals(beforeStatus) && !"ENV_ERROR".equals(afterStatus);
            boolean bothPass = "PASS".equals(beforeStatus) && "PASS".equals(afterStatus);
            Map<String, Object> pair = new LinkedHashMap<>();
            pair.put("task", key.task());
            pair.put("repeat", key.repeat());
            pair.put("baselineStatus", beforeStatus);
            pair.put("candidateStatus", afterStatus);
            pair.put("baselineFailureKind", before.get("failureKind"));
            pair.put("candidateFailureKind", after.get("failureKind"));
            pair.put("comparable", comparable);
            if (comparable) {
                eligible++;
                if (bothPass) {
                    beforePassed.add(before);
                    afterPassed.add(after);
                    for (String field : List.of("durationMillis", "toolCalls", "modelCalls", "estimatedPromptTokens")) {
                        pair.put(field + "Delta", delta(before, after, field));
                    }
                    if (completeUsage(before) && completeUsage(after)) {
                        actualUsagePairs++;
                        actualPromptDelta += delta(before, after, "knownPromptTokens");
                        actualCompletionDelta += delta(before, after, "knownCompletionTokens");
                    }
                } else if ("PASS".equals(afterStatus)) gains++;
                else if ("PASS".equals(beforeStatus)) losses++;
                else bothFail++;
            }
            pairs.add(pair);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", baseline.get("mode"));
        result.put("suiteSha256", baseline.get("suiteSha256"));
        result.put("baselineReport", baseline.get("reportFile"));
        result.put("candidateReport", candidate.get("reportFile"));
        result.put("pairs", pairs);
        result.put("comparablePairs", eligible);
        result.put("excludedEnvironmentPairs", pairs.size() - eligible);
        result.put("bothPassed", beforePassed.size());
        result.put("bothFailed", bothFail);
        result.put("gains", gains);
        result.put("losses", losses);
        result.put("baselinePairedSuccessRate", eligible == 0 ? null : (beforePassed.size() + losses) / (double) eligible);
        result.put("candidatePairedSuccessRate", eligible == 0 ? null : (afterPassed.size() + gains) / (double) eligible);
        result.put("baselineSuccessfulPairMetrics", EvaluationMetrics.summarize(beforePassed));
        result.put("candidateSuccessfulPairMetrics", EvaluationMetrics.summarize(afterPassed));
        result.put("completeUsagePairs", actualUsagePairs);
        result.put("actualPromptTokensDelta", actualUsagePairs == 0 ? null : actualPromptDelta);
        result.put("actualCompletionTokensDelta", actualUsagePairs == 0 ? null : actualCompletionDelta);
        return result;
    }

    private static boolean completeUsage(Map<String, Object> trial) {
        return EvaluationMetrics.number(trial, "knownUsageCalls") > 0
                && EvaluationMetrics.number(trial, "unknownUsageCalls") == 0
                && EvaluationMetrics.number(trial, "traceDropped") == 0;
    }

    private static long delta(Map<String, Object> before, Map<String, Object> after, String field) {
        return EvaluationMetrics.number(after, field) - EvaluationMetrics.number(before, field);
    }

    @SuppressWarnings("unchecked")
    private static Map<TrialKey, Map<String, Object>> index(Map<String, Object> report) {
        Map<TrialKey, Map<String, Object>> index = new LinkedHashMap<>();
        for (var trial : (List<Map<String, Object>>) report.get("trials")) {
            var key = new TrialKey(trial.get("task").toString(), ((Number) trial.get("repeat")).intValue());
            if (index.putIfAbsent(key, trial) != null) throw new IllegalArgumentException("重复试验：" + key);
        }
        return index;
    }
}
