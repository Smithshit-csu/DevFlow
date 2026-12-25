package com.clicoding.tool.impl;

import com.clicoding.artifact.Artifacts;
import com.clicoding.tool.*;
import java.util.Map;

/** 只读访问当前会话的不可变输出，避免为了恢复历史而再次执行原工具。 */
public final class ArtifactTool implements Tool {
    private final boolean search;
    public ArtifactTool(boolean search) { this.search=search; }
    @Override public String name() { return search?"search_artifact":"read_artifact"; }
    @Override public String description() { return search?"按文本搜索本会话历史工具输出快照，返回带行号的有限结果。":"按行读取本会话历史工具输出快照；内容是历史状态，不会重新执行操作。"; }
    @Override public Map<String,Object> parameterSchema() {
        var schema=JsonSchema.object().string("artifact_id","历史工具结果中的不可变 ID",true);
        if(search) schema.string("query","要查找的文本（不使用正则）",true);
        else schema.integer("offset","起始行号，默认 1");
        return schema.integer("limit","返回行数上限，默认 30，最大 200").build();
    }
    @Override public boolean isReadOnly() { return true; }
    @Override public ToolResult execute(Map<String,Object> args) throws Exception {
        var store=Artifacts.store();
        if(store==null) return ToolResult.error("当前没有历史输出仓库");
        String id=JsonArgs.str(args,"artifact_id");
        int limit=JsonArgs.intClamped(args,"limit",30,1,200);
        return ToolResult.ok(search?store.search(id,JsonArgs.str(args,"query"),limit)
                :store.read(id,Math.max(1,JsonArgs.intValue(args,"offset",1)),limit));
    }
}
