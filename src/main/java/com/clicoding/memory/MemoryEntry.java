package com.clicoding.memory;

import java.util.List;

/** 项目知识条目，来源与修订号用于核对事实及避免并发覆盖，区别于整段聊天记录。 */
public record MemoryEntry(String id, String key, String kind, String content, List<String> tags,
                          boolean pinned, int revision, String createdAt, String updatedAt,
                          String source, String sessionId) {
    public MemoryEntry { tags = tags == null ? List.of() : List.copyOf(tags); }
}
