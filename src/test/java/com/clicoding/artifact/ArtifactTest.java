package com.clicoding.artifact;

import com.clicoding.agent.*;
import com.clicoding.llm.*;
import com.clicoding.session.*;
import com.clicoding.tool.*;
import com.clicoding.tool.impl.*;
import com.clicoding.ProcessFixture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 快照检索、额度、会话隔离及截断前采集的集成回归。 */
class ArtifactTest {
    @Test void quotaBoundaryDoesNotSplitSurrogatePairAcrossChunks() throws Exception {
        ArtifactStore store=new ArtifactStore(root);
        var capture=store.open("bash","unicode");
        String first="x".repeat(ArtifactStore.PER_ARTIFACT_CHARS-1)+"\uD83D";
        capture.write(first);
        capture.write("\uDE00tail");
        String reference=capture.finish(true);
        assertNotNull(reference);
        assertTrue(reference.contains("不完整"));
        assertDoesNotThrow(()->store.read(id(reference),1,1));
    }
    @TempDir Path root;
    private String id(String reference) {
        var matcher=java.util.regex.Pattern.compile("artifact_id=([a-f0-9]{32})").matcher(reference);
        assertTrue(matcher.find(),reference); return matcher.group(1);
    }
    @Test void snapshotIsImmutableAndSessionScopedAcrossRestart() throws Exception {
        Path directory=root.resolve("artifacts");
        ArtifactStore first=new ArtifactStore(directory); first.sessionSource(()->"one");
        String id=id(first.save("bash","c1","original\nMIDDLE\nend"));
        ArtifactStore resumed=new ArtifactStore(directory); resumed.sessionSource(()->"one");
        assertTrue(resumed.read(id,2,1).contains("MIDDLE"));
        resumed.sessionSource(()->"other");
        assertThrows(java.io.IOException.class,()->resumed.read(id,1,10));
        assertThrows(java.io.IOException.class,()->resumed.read("../secret",1,10));
        resumed.readableSessions(()->List.of("one"));
        assertTrue(resumed.search(id,"middle",10).contains("MIDDLE"));
    }
    @Test void tamperedSnapshotsAreRejected() throws Exception {
        ArtifactStore store=new ArtifactStore(root); store.sessionSource(()->"one");
        String id=id(store.save("read_file","x","data"));
        Files.writeString(root.resolve("one").resolve(id+".txt"),"changed");
        assertThrows(java.io.IOException.class,()->store.read(id,1,10));
    }
    @Test void captureSurvivesToolResultAndContextCompression() throws Exception {
        ArtifactStore store=new ArtifactStore(null);
        String original="start\n"+"middle-value\n".repeat(4000)+"end";
        String result;
        try(var binding=Artifacts.bind(store); var call=Artifacts.call("read_file","c1")) {
            result=ToolResult.ok(original).content();
        }
        assertTrue(result.length()<=ToolResult.MAX_OUTPUT_CHARS);
        assertTrue(store.search(id(result),"middle-value",2).contains("middle-value"));
        List<ChatMessage> history=new ArrayList<>();
        history.add(ChatMessage.assistantToolCalls("read",List.of(new ToolCall("c1","read_file","{}"))));
        history.add(ChatMessage.tool("c1",result));
        for(int i=0;i<4;i++) { history.add(ChatMessage.assistantToolCalls(List.of(new ToolCall("next"+i,"read_file","{}")))); history.add(ChatMessage.tool("next"+i,"short")); }
        history.add(ChatMessage.assistant("observed"));
        var trimmed=ToolOutputTrimmer.trim(history,100);
        assertTrue(trimmed.messages().get(1).content().contains(id(result)));
    }
    @Test void quotasStopStorageAndKeepConsumingInput() throws Exception {
        ArtifactStore store=new ArtifactStore(null);
        String reference=store.save("bash","c", "x".repeat(ArtifactStore.PER_ARTIFACT_CHARS+100));
        assertTrue(reference.contains("不完整"));
        for(int i=0;i<7;i++) store.save("bash","x"+i,"y".repeat(ArtifactStore.PER_ARTIFACT_CHARS));
        assertTrue(store.save("bash","overflow","ignored").contains("额度已满"));
        assertTrue(store.read(id(reference),1,1).length()<15_000);
    }
    @Test @Timeout(20) void bashArchiveRetainsMiddleDiscardedFromDisplay() throws Exception {
        ArtifactStore store=new ArtifactStore(null);
        ToolRegistry registry=new ToolRegistry((t,a,p,v)->PermissionDecision.allow());
        registry.register(new BashTool(new Workspace(root)));
        String command="\""+ProcessFixture.javaCommand()+"\" -cp \""+System.getProperty("java.class.path")+"\" com.clicoding.ProcessFixture output";
        try(var binding=Artifacts.bind(store)) {
            ToolResult result=registry.execute(new ToolCall("c1","bash",new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("command",command))));
            assertTrue(result.success(),result.content());
            assertFalse(result.content().contains("UNIQUE_MIDDLE_MARKER"));
            assertTrue(store.search(id(result.content()),"UNIQUE_MIDDLE_MARKER",10).contains("UNIQUE_MIDDLE_MARKER"));
        }
    }
    @Test void resumeLineageIncludesAncestorsAndExcludesOtherSessions() throws Exception {
        Path workspace=Files.createDirectory(root.resolve("project"));
        SessionStore sessions=SessionStore.at(root.resolve("sessions"),workspace);
        String original;
        try(Transcript first=sessions.create("test")) { original=first.meta().id(); }
        try(Transcript second=sessions.resume(original,"test")) {
            try(Transcript third=sessions.resume(second.meta().id(),"test")) {
                var parents=new SessionLineage(sessions).ancestors(third);
                assertEquals(List.of(second.meta().id(),original),parents);
            }
        }
    }
}
