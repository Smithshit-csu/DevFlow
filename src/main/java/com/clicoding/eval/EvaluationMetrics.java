package com.clicoding.eval;

import com.clicoding.trace.TraceLog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 从追踪和试验记录计算指标，缺失的模型用量单独计数。 */
final class EvaluationMetrics {
    private EvaluationMetrics() {}

    static Map<String, Object> trial(TraceLog log) {
        long known = 0, unknown = 0, input = 0, output = 0, estimatedInput = 0;
        long toolCalls = 0, toolFailures = 0;
        Map<String, Long> tools = new TreeMap<>();
        for (var event : log.events()) {
            if (!"end".equals(event.get("phase"))) continue;
            Map<?, ?> attributes = (Map<?, ?>) event.get("attributes");
            if ("llm".equals(event.get("kind"))) {
                estimatedInput += number(attributes, "estimatedPromptTokens");
                if (Boolean.TRUE.equals(attributes.get("usageKnown"))) {
                    known++;
                    input += number(attributes, "promptTokens");
                    output += number(attributes, "completionTokens");
                } else {
                    unknown++;
                }
            } else if ("tool".equals(event.get("kind"))) {
                toolCalls++;
                tools.merge(String.valueOf(attributes.get("name")), 1L, Long::sum);
                if (!"ok".equals(event.get("status"))) toolFailures++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("modelCalls", known + unknown);
        result.put("knownUsageCalls", known);
        result.put("unknownUsageCalls", unknown);
        result.put("knownPromptTokens", input);
        result.put("knownCompletionTokens", output);
        result.put("estimatedPromptTokens", estimatedInput);
        result.put("toolCalls", toolCalls);
        result.put("toolFailures", toolFailures);
        result.put("toolCallsByName", tools);
        result.put("traceDropped", log.dropped());
        if (log.fault() != null) result.put("traceWriteFailed", true);
        return result;
    }

    static Map<String, Object> summarize(List<? extends Map<String, Object>> trials) {
        List<Long> durations = new ArrayList<>();
        Map<String, Long> failureKinds = new TreeMap<>();
        long estimated = 0, known = 0, unknown = 0, prompt = 0, completion = 0;
        long modelCalls = 0, toolCalls = 0, toolFailures = 0, traceDropped = 0;
        for (var trial : trials) {
            Object failure = trial.get("failureKind");
            if (failure != null) failureKinds.merge(failure.toString(), 1L, Long::sum);
            if ("ENV_ERROR".equals(trial.get("status"))) continue;
            durations.add(number(trial, "durationMillis"));
            estimated += number(trial, "estimatedPromptTokens");
            known += number(trial, "knownUsageCalls");
            unknown += number(trial, "unknownUsageCalls");
            prompt += number(trial, "knownPromptTokens");
            completion += number(trial, "knownCompletionTokens");
            modelCalls += number(trial, "modelCalls");
            toolCalls += number(trial, "toolCalls");
            toolFailures += number(trial, "toolFailures");
            traceDropped += number(trial, "traceDropped");
        }
        durations.sort(Comparator.naturalOrder());
        int middle = durations.size() / 2;
        Double median = durations.isEmpty() ? null
                : (durations.get(middle) + durations.get((durations.size() - 1) / 2)) / 2.0;
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("trialCount", durations.size());
        metrics.put("medianDurationMillis", median);
        metrics.put("modelCalls", modelCalls);
        metrics.put("toolCalls", toolCalls);
        metrics.put("toolFailures", toolFailures);
        metrics.put("estimatedPromptTokens", estimated);
        metrics.put("knownUsageCalls", known);
        metrics.put("unknownUsageCalls", unknown);
        metrics.put("actualPromptTokens", known == 0 || unknown > 0 || traceDropped > 0 ? null : prompt);
        metrics.put("actualCompletionTokens", known == 0 || unknown > 0 || traceDropped > 0 ? null : completion);
        metrics.put("traceDropped", traceDropped);
        metrics.put("failureKinds", failureKinds);
        return metrics;
    }

    static long number(Map<?, ?> source, String key) {
        return source.get(key) instanceof Number number ? number.longValue() : 0L;
    }
}
