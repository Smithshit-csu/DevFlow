package com.clicoding.cli;

import com.clicoding.llm.ToolCall;
import com.clicoding.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 守住分片一致性、审批内容不丢失和预览可展开等展示行为。 */
class OutputTest {
    private final StringWriter buffer = new StringWriter();
    private final Output out = new Output(new PrintWriter(buffer), false, () -> 48);

    @Test void streamDoesNotDependOnChunkBoundaries() {
        out.assistantStart();
        out.assistantChunk("你好");
        out.assistantChunk("，世界\n");
        out.assistantChunk("下一行");
        out.assistantEnd();
        StringWriter whole = new StringWriter();
        new Output(new PrintWriter(whole), false).assistant("你好，世界\n下一行");
        assertEquals(whole.toString(), buffer.toString());
        assertTrue(buffer.toString().contains("● 你好，世界\n  下一行"));
    }

    @Test void emptyModelRoundDoesNotCreateAnAssistantBubble() {
        out.assistantStart();
        out.assistantEnd();
        out.assistantEnd();
        assertEquals("", buffer.toString());
    }

    @Test void previewIsBoundedButDetailsRetainTheResult() {
        String content = "first\nsecond\nthird\nfourth\nfifth\nlast";
        out.toolCall(new ToolCall("1", "read_file", "{}"), Map.of("path", "src/Main.java"));
        out.toolResult(ToolResult.ok(content));
        assertFalse(buffer.toString().contains("last"));
        assertTrue(buffer.toString().contains("/details 1"));
        out.toolDetails("1");
        assertTrue(buffer.toString().contains("last"));
    }

    @Test void batchResultsKeepTheirOwnToolName() {
        out.toolCall(new ToolCall("1", "read_file", "{}"), Map.of("path", "a.java"));
        out.toolCall(new ToolCall("2", "grep", "{}"), Map.of("pattern", "TODO"));
        out.toolResult(ToolResult.ok("file-body"));
        out.toolResult(ToolResult.error("search-failed"));
        out.toolDetails("1");
        assertTrue(buffer.toString().contains("#1 Read(path: a.java)"));
        out.toolDetails("2");
        assertTrue(buffer.toString().contains("#2 Search(pattern: TODO)"));
    }

    @Test void permissionCardWrapsWithoutHidingTheActionOrScope() {
        String path = "src/这是一个很长的目录名称/AnotherVeryLongDirectory/Main.java";
        out.permissionRequest("write_file", "创建文件 " + path);
        String text = buffer.toString();
        assertTrue(text.contains("默认") || out.permissionChoicePrompt().contains("默认 3"));
        assertTrue(text.contains("含子 Agent"));
        assertTrue(text.contains("Enter"));
        String joined = text.replaceAll("[\\s│┌┐└┘─╭╮╰╯]", "");
        assertTrue(joined.contains(path));
        text.lines().filter(line -> !line.isEmpty()).forEach(line ->
                assertTrue(Box.displayWidth(line) <= 48, line));
    }

    @Test void longContentIsNotIncludedInToolTitle() {
        out.toolCall(new ToolCall("1", "write_file", "{}"),
                Map.of("path", "a.java", "content", "secret-body".repeat(1000)));
        assertTrue(buffer.toString().contains("a.java"));
        assertFalse(buffer.toString().contains("secret-body"));
    }

    @Test void historyIsBoundedAndInvalidIdsDoNotExecuteAnything() {
        for (int i = 0; i < 21; i++) out.toolResult(ToolResult.ok("result-" + i));
        buffer.getBuffer().setLength(0);
        out.toolDetails("1");
        assertTrue(buffer.toString().contains("没有对应"));
        out.toolDetails("invalid");
        assertTrue(buffer.toString().contains("用法"));
        out.toolDetails("");
        assertTrue(buffer.toString().contains("result-20"));
    }

    @Test void controlSequencesCannotClearTheScreenFromToolContent() {
        out.toolResult(ToolResult.error("problem\u001B[2J\u0007"));
        assertFalse(buffer.toString().contains("\u001B"));
        assertFalse(buffer.toString().contains("\u0007"));
    }

    @Test void permissionNumbersPreserveSafeDefaultsAndLetterAliases() {
        assertEquals("y", Repl.permissionChoice("1"));
        assertEquals("a", Repl.permissionChoice("2"));
        assertEquals("n", Repl.permissionChoice("3"));
        assertEquals("", Repl.permissionChoice("  "));
        assertEquals("", Repl.permissionChoice(null));
        assertEquals("yes", Repl.permissionChoice(" YES "));
        assertEquals("invalid", Repl.permissionChoice("invalid"));
    }

    @Test void detailsIncludeFullNotesAndClearRemovesCachedResults() {
        out.toolResult(ToolResult.ok("body").withNote("note1\nnote2\nnote3\nnote4"));
        assertFalse(buffer.toString().contains("note4"));
        out.toolDetails("");
        assertTrue(buffer.toString().contains("note4"));
        out.clearToolHistory();
        buffer.getBuffer().setLength(0);
        out.toolDetails("");
        assertTrue(buffer.toString().contains("没有对应"));
    }

    @Test void cardsFitNarrowTerminalsAndColorCanBeDisabled() {
        StringWriter narrow = new StringWriter();
        Output small = new Output(new PrintWriter(narrow), false, () -> 24);
        small.banner("compatible", "model", 10, 10, "ask");
        small.permissionRequest("edit_file", "编辑一个中文路径/a.java");
        narrow.toString().lines().filter(line -> line.startsWith("│") || line.startsWith("╭")
                || line.startsWith("╰")).forEach(line -> assertTrue(Box.displayWidth(line) <= 24, line));
        assertFalse(narrow.toString().contains("\u001B"));
    }
}
