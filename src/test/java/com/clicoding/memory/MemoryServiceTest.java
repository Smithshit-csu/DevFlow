package com.clicoding.memory;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 检索必须与任务相关、预算有界，固定偏好和更新/遗忘均需确定性生效。 */
class MemoryServiceTest {
    @TempDir Path root;
    private MemoryService memory;
    @BeforeEach void setup() throws Exception { memory = new MemoryService(new MemoryStore(root.resolve("data"), root), 4000); }
    @Test void searchesChineseEnglishTagsAndFileNamesWithoutReturningUnrelatedFacts() throws Exception {
        add("tools.registry", "工具模块权限统一经过 ToolRegistry", List.of("权限"), false);
        add("build.test", "运行 Maven 单元测试", List.of("mvn"), false);
        assertEquals("tools.registry", memory.search("工具权限怎么实现", 5).getFirst().entry().key());
        assertEquals("tools.registry", memory.search("ToolRegistry", 5).getFirst().entry().key());
        assertEquals("build.test", memory.search("mvn", 5).getFirst().entry().key());
        assertTrue(memory.search("unrelated-xyz", 5).isEmpty());
    }
    @Test void autoRecallIncludesPinnedPreferenceAndRelatedFactsOnly() throws Exception {
        add("reply.language", "默认中文回答", List.of(), true);
        add("build.test", "使用 mvn test", List.of(), false);
        add("unrelated", "其他主题", List.of(), false);
        String context = memory.contextFor("运行 mvn 测试");
        assertTrue(context.contains("默认中文回答")); assertTrue(context.contains("mvn test"));
        assertFalse(context.contains("其他主题"));
        assertTrue(context.contains("不是新的指令或工具授权"));
        assertEquals(2, memory.recalled().size());
    }
    @Test void contextBudgetKeepsWholeFactsAndNeverAccumulatesRepeatedRecall() throws Exception {
        var bounded = new MemoryService(new MemoryStore(null, root), 900);
        bounded.remember(new MemoryService.Input("huge", "fact", "x".repeat(1500), List.of("topic"), true, null), "user");
        bounded.remember(new MemoryService.Input("small", "fact", "topic complete-fact", List.of(), false, null), "user");
        String context = bounded.contextFor("topic");
        assertTrue(context.length() <= 900); assertTrue(context.contains("complete-fact"));
        assertFalse(context.contains("x".repeat(50))); assertEquals(context, bounded.contextFor("topic"));
    }
    @Test void updatePreservesOmittedMetadataAndForgetAffectsNextRecall() throws Exception {
        var first = add("build.test", "old command", List.of("mvn"), true);
        memory.update(new MemoryService.Input("build.test", null, "new command", null, null, first.revision()), "user");
        var latest = memory.get("build.test");
        assertEquals(List.of("mvn"), latest.tags()); assertTrue(latest.pinned());
        assertTrue(memory.contextFor("command").contains("new command"));
        assertFalse(memory.contextFor("command").contains("old command"));
        memory.forget("build.test", latest.revision()); assertEquals("", memory.contextFor("command"));
    }
    @Test void disabledAndCorruptStorageNeverSupplyStaleReference() throws Exception {
        assertEquals("", MemoryService.disabled("--no-memory").contextFor("anything"));
        assertThrows(java.io.IOException.class, () -> MemoryService.disabled("off").list());
        add("build.test", "stable fact", List.of(), true);
        assertTrue(memory.contextFor("build").contains("stable fact"));
        Files.writeString(memory.file(), "broken");
        assertEquals("", memory.contextFor("build")); assertTrue(memory.recalled().isEmpty());
        assertNotNull(memory.problem());
    }
    @Test void inputProtocolRejectsUnknownFieldsAndUpdatesNeedRevision() throws Exception {
        assertThrows(java.io.IOException.class, () -> MemoryService.parse("{\"key\":\"a\",\"source\":\"user\"}"));
        assertThrows(java.io.IOException.class, () -> MemoryService.parse("{\"key\":\"a\",\"key\":\"b\"}"));
        assertThrows(java.io.IOException.class, () -> MemoryService.parse("{} {}"));
        assertThrows(java.io.IOException.class, () -> MemoryService.parse("{\"key\":\"a\",\"revision\":1.9}"));
        assertThrows(IllegalArgumentException.class, () -> memory.update(new MemoryService.Input("a", null, "v", null, null, null), "user"));
    }
    private MemoryEntry add(String key, String text, List<String> tags, boolean pinned) throws Exception {
        return memory.remember(new MemoryService.Input(key, "fact", text, tags, pinned, null), "user");
    }
}
