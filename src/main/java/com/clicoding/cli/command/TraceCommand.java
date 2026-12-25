package com.clicoding.cli.command;

import com.clicoding.cli.Repl;
import com.clicoding.trace.Trace;

/** 展示本轮主 Agent、子 Agent 与摘要调用的统一统计，不暴露提示词和参数正文。 */
public final class TraceCommand implements Command {
    @Override public String name() { return "/trace"; }
    @Override public String description() { return "查看最近任务追踪统计：/trace [runId]"; }
    @Override public void execute(String args, Repl repl) {
        var log=Trace.currentLog();
        var summary=log==null?java.util.Map.<String,Object>of():log.summary(args==null?null:args.trim());
        if(summary.isEmpty()) { repl.out().info("未找到本次运行的任务追踪"); return; }
        repl.out().info("任务 "+summary.get("runId"));
        repl.out().info("模型调用 "+summary.get("modelCalls")+"（限额/摘要调用 "+summary.get("boundedCalls")+"），工具调用 "+summary.get("toolCalls"));
        repl.out().info("已知输入/输出 Token："+summary.get("knownPromptTokens")+" / "+summary.get("knownCompletionTokens")
                +"；用量未知的调用 "+summary.get("unknownUsageCalls"));
        if(log.dropped()>0 || log.fault()!=null) repl.out().warn("部分追踪因额度或写入问题不可用，统计可能不完整");
    }
}
