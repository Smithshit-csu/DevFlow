package com.clicoding;

import com.clicoding.agent.*;
import com.clicoding.llm.*;
import com.clicoding.os.*;
import com.clicoding.tool.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

/** 取消应结束网络/进程等待，不执行后续动作，并保留协议完整的历史。 */
class CancellationTest {
    @TempDir Path root;
    @Test @Timeout(12) void interruptedModelReturnsCancelledAndKeepsConversationValid() throws Exception {
        CountDownLatch entered=new CountDownLatch(1);
        LlmProvider provider=new LlmProvider() {
            public ChatResponse chat(List<ChatMessage> m,List<ToolDefinition> t) {
                entered.countDown();
                try { Thread.sleep(30_000); } catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new LlmException("cancel",e); }
                throw new AssertionError();
            }
            public String modelName() { return "test"; } public String providerName() { return "test"; }
        };
        Conversation conversation=new Conversation("sys",64_000); conversation.addUser("task");
        AtomicReference<AgentResult> result=new AtomicReference<>();
        Thread thread=Thread.ofVirtual().start(()->result.set(new AgentLoop(provider,new ToolRegistry((t,a,p,v)->PermissionDecision.allow()),false)
                .run(conversation,new AgentListener(){})));
        assertTrue(entered.await(3,TimeUnit.SECONDS)); thread.interrupt(); thread.join(4000);
        assertFalse(thread.isAlive()); assertEquals(AgentResult.Status.CANCELLED,result.get().status());
        assertTrue(conversation.validate().isEmpty());
    }
    @Test @Timeout(12) void interruptedProcessIsTerminated() throws Exception {
        Path pid=root.resolve("pid"); AtomicReference<Throwable> error=new AtomicReference<>();
        Thread thread=Thread.ofVirtual().start(()-> {
            try { ProcessIO.run(new ProcessBuilder(ProcessFixture.javaCommand(),"-cp",System.getProperty("java.class.path"),
                    "com.clicoding.ProcessFixture","pid-hold",pid.toString()),null,Duration.ofSeconds(30),4096); }
            catch(Throwable e) { error.set(e); }
        });
        try {
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(!Files.exists(pid) && System.nanoTime()<until) Thread.sleep(20);
            assertTrue(Files.exists(pid)); long processId=Long.parseLong(Files.readString(pid));
            thread.interrupt(); thread.join(5000);
            assertFalse(thread.isAlive()); assertInstanceOf(InterruptedException.class,error.get());
            assertFalse(ProcessHandle.of(processId).map(ProcessHandle::isAlive).orElse(false));
        } finally { thread.interrupt(); thread.join(5000); }
    }
    @Test void alreadyCancelledToolDoesNotExecute() {
        AtomicInteger executed=new AtomicInteger();
        ToolRegistry registry=new ToolRegistry((t,a,p,v)->PermissionDecision.allow());
        registry.register(new Tool() {
            public String name(){return "write";} public String description(){return "write";}
            public Map<String,Object> parameterSchema(){return Map.of();}
            public ToolResult execute(Map<String,Object> args){executed.incrementAndGet();return ToolResult.ok("done");}
        });
        Thread.currentThread().interrupt();
        try { assertFalse(registry.execute(new ToolCall("c1","write","{}")).success()); }
        finally { Thread.interrupted(); }
        assertEquals(0,executed.get());
    }
}
