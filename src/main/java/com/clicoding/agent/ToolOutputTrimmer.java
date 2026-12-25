package com.clicoding.agent;

import com.clicoding.llm.ChatMessage;
import com.clicoding.llm.Role;
import com.clicoding.llm.ToolCall;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具结果专项压缩。按全部结果计算新旧，按 Token 预算回收已观察的大结果。
 * 保留尾部待观察整批结果、消息数与调用 ID；只读工具附重读指引，
 * 有副作用及未知工具保留首尾摘录并禁止为恢复输出而重复执行。
 * 压缩仅改变模型上下文投影，原始审计记录由 Transcript 保留。
 */
public final class ToolOutputTrimmer {

    /**
     * 超过这个字符数的工具输出才有瘦身价值。
     *
     * <p>取 2000（约 1000 token）：小于它的内容留着更划算 ——
     * 一条引用说明本身也要几十个 token，为了省几百 token 而丢掉
     * 模型可能正需要的东西，不划算。
     */
    static final int TRIM_THRESHOLD_CHARS = 2000;

    /** 默认保留最近的这么多条结果；预算不足时仍可回收已观察结果 */
    static final int KEEP_RECENT_RESULTS = 3;

    private ToolOutputTrimmer() {
        // 工具类，禁止实例化
    }

    /**
     * 对整段历史做一次瘦身。
     *
     * @param messages 原始历史（不会被修改）
     * @return 瘦身后的新列表 + 统计信息
     */
    public static TrimResult trim(List<ChatMessage> messages) {
        return trim(messages, Integer.MAX_VALUE);
    }

    /** 总量超预算时可收缩已观察的近期结果，但当前待观察批次始终受保护。 */
    public static TrimResult trim(List<ChatMessage> messages, int toolTokenBudget) {
        Map<String, ToolCall> calls = new HashMap<>();
        List<Integer> toolIndices = new ArrayList<>();
        int toolTokens = 0;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage message = messages.get(i);
            for (ToolCall call : message.toolCalls()) calls.put(call.id(), call);
            if (message.role() == Role.TOOL) {
                toolIndices.add(i);
                toolTokens += TokenEstimator.estimate(message.content());
            }
        }
        Set<Integer> recent = new HashSet<>(toolIndices.subList(
                Math.max(0, toolIndices.size() - KEEP_RECENT_RESULTS), toolIndices.size()));
        // 尾部连续 tool 是刚执行完、尚未交回模型的整批结果，不能在首次观察前删除。
        int freshStart = messages.size();
        while (freshStart > 0 && messages.get(freshStart - 1).role() == Role.TOOL) freshStart--;
        List<ChatMessage> result = new ArrayList<>(messages);
        int trimmed = 0;
        for (int index : toolIndices) {
            ChatMessage message = messages.get(index);
            if (index >= freshStart || message.content() == null
                    || message.content().length() <= TRIM_THRESHOLD_CHARS
                    || message.content().startsWith("[已压缩]")) continue;
            if (recent.contains(index) && toolTokens <= toolTokenBudget) continue;
            String note = referenceNote(message, calls.get(message.toolCallId()));
            if (note.length() >= message.content().length()) continue;
            result.set(index, ChatMessage.tool(message.toolCallId(), note));
            toolTokens -= TokenEstimator.estimate(message.content()) - TokenEstimator.estimate(note);
            trimmed++;
        }
        return new TrimResult(result, trimmed);
    }

    private static String referenceNote(ChatMessage message, ToolCall call) {
        String name = call == null ? "未知工具" : call.name();
        boolean canReadAgain = Set.of("read_file", "list_dir", "glob", "grep", "skill").contains(name);
        String meta = "[已压缩] " + name + " 结果（" + message.content().length() + " 字符，id="
                + message.toolCallId() + "）。\n";
        var artifact = java.util.regex.Pattern.compile("\\[历史输出 artifact_id=[a-f0-9]{32}[^\\n]*\\]").matcher(message.content());
        boolean hasArtifact = artifact.find();
        if (hasArtifact) meta += artifact.group() + "\n";
        if (canReadAgain) {
            if (hasArtifact) return meta + "如需历史原文，先通过历史输出工具检索快照；重新读取文件取得的是当前状态。";
            String args = call.argumentsOrEmptyObject();
            if (args.length() > 120) args = args.substring(0, 120) + "…";
            return meta + "原参数：" + args + "\n如需当前内容可重新调用只读工具；文件或环境可能已经改变。";
        }
        // 有副作用或未知工具不得推荐重执行；保留首尾，尤其是命令结果与报告结论。
        String content = message.content();
        return meta + "此操作可能有副作用，不要为恢复历史输出而重新执行。\n"
                + "结果摘录（非完整原文）：\n" + content.substring(0, Math.min(240, content.length()))
                + "\n…\n" + content.substring(Math.max(240, content.length() - 360));
    }

    /**
     * 瘦身结果。
     *
     * @param messages     瘦身后的消息列表
     * @param trimmedCount 被替换掉内容的工具结果条数
     */
    public record TrimResult(List<ChatMessage> messages, int trimmedCount) {

        public TrimResult {
            messages = List.copyOf(messages);
        }

        public boolean changed() {
            return trimmedCount > 0;
        }
    }
}
