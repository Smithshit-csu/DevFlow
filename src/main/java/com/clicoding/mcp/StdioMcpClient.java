package com.clicoding.mcp;

import com.clicoding.os.*;
import com.clicoding.tool.BoundedOutputBuffer;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** MCP 2025-06-18 的 stdio 工具客户端；读写并行，超时后关闭连接并保留执行未知语义。 */
public final class StdioMcpClient implements AutoCloseable {
    public static final String VERSION="2025-06-18";
    private static final ObjectMapper JSON=new ObjectMapper();
    private final Process process;
    private final BufferedWriter input;
    private final ExecutorService writes=Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private final Map<Long,CompletableFuture<JsonNode>> pending=new ConcurrentHashMap<>();
    private final AtomicLong sequence=new AtomicLong();
    private final AtomicBoolean closed=new AtomicBoolean();
    private final Duration timeout;
    private final Thread reader,stderr;
    private volatile boolean toolsChanged;

    public StdioMcpClient(ProcessBuilder builder,Duration timeout) throws Exception {
        this.timeout=timeout;
        process=builder.start();
        input=new BufferedWriter(new OutputStreamWriter(process.getOutputStream(),StandardCharsets.UTF_8));
        reader=Thread.ofVirtual().name("mcp-reader").start(this::read);
        stderr=Thread.ofVirtual().name("mcp-stderr").start(()-> {
            var buffer=new BoundedOutputBuffer(8192);
            try(var source=new InputStreamReader(process.getErrorStream(),StandardCharsets.UTF_8)) {
                char[] chars=new char[2048]; int count;
                while((count=source.read(chars))>=0) buffer.append(chars,0,count);
            } catch(IOException ignored) {}
        });
        try {
            JsonNode init=request("initialize",Map.of("protocolVersion",VERSION,"capabilities",Map.of(),
                    "clientInfo",Map.of("name","clicoding","version","0.1.0")));
            if(!VERSION.equals(init.path("protocolVersion").asText())) throw new IOException("MCP 协议版本不支持");
            if(!init.path("capabilities").has("tools")) throw new IOException("MCP Server 未声明 tools 能力");
            notify("notifications/initialized",Map.of());
        } catch(Exception e) { close(); throw e; }
    }

    public JsonNode request(String method,Map<String,Object> params) throws Exception {
        if(closed.get()) throw new IOException("MCP 连接已关闭");
        long id=sequence.incrementAndGet();
        var response=new CompletableFuture<JsonNode>();
        pending.put(id,response);
        try {
            ObjectNode request=JSON.createObjectNode();
            request.put("jsonrpc","2.0"); request.put("id",id); request.put("method",method);
            request.set("params",JSON.valueToTree(params));
            send(request,response);
            return response.get(timeout.toMillis(),TimeUnit.MILLISECONDS);
        } catch(TimeoutException e) {
            close();
            throw new IOException("MCP 调用超时；执行状态可能未知，不要自动重试有副作用的调用",e);
        } catch(InterruptedException e) {
            close(); Thread.currentThread().interrupt(); throw e;
        } catch(ExecutionException e) { throw new IOException("MCP 调用失败："+e.getCause().getMessage(),e.getCause()); }
        finally { pending.remove(id); }
    }
    private void notify(String method,Map<String,Object> params) {
        ObjectNode node=JSON.createObjectNode(); node.put("jsonrpc","2.0"); node.put("method",method);
        node.set("params",JSON.valueToTree(params)); send(node,null);
    }
    private void send(ObjectNode message,CompletableFuture<JsonNode> response) {
        try {
            String line=JSON.writeValueAsString(message);
            if(line.length()>262_144) throw new IOException("MCP 请求超过字符额度");
            writes.submit(()-> {
                try { input.write(line); input.newLine(); input.flush(); }
                catch(IOException e) { if(response!=null) response.completeExceptionally(e); close(); }
            });
        } catch(Exception e) { if(response!=null) response.completeExceptionally(e); }
    }
    private void read() {
        try(var stream=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8))) {
            String line;
            while((line=BoundedReader.readLine(stream,1_048_576,true))!=null) {
                JsonNode message=JSON.readTree(line);
                if(message==null || !message.isObject() || !message.path("jsonrpc").asText().equals("2.0")) throw new IOException("非法 MCP 消息");
                if(message.has("method")) {
                    String method=message.path("method").asText();
                    if(method.equals("notifications/tools/list_changed")) toolsChanged=true;
                    if(message.has("id")) {
                        ObjectNode answer=JSON.createObjectNode(); answer.put("jsonrpc","2.0"); answer.set("id",message.get("id"));
                        if(method.equals("ping")) answer.set("result",JSON.createObjectNode());
                        else answer.set("error",JSON.valueToTree(Map.of("code",-32601,"message","客户端未声明此能力")));
                        send(answer,null);
                    }
                    continue;
                }
                if(!message.path("id").isIntegralNumber()) continue;
                CompletableFuture<JsonNode> waiting=pending.get(message.path("id").asLong());
                if(waiting==null) continue;
                if(message.has("error")) waiting.completeExceptionally(new IOException("Server 返回协议错误 "+message.path("error").path("code").asInt()));
                else if(!message.path("result").isObject()) waiting.completeExceptionally(new IOException("MCP result 必须为对象"));
                else waiting.complete(message.get("result"));
            }
        } catch(Exception e) { pending.values().forEach(p->p.completeExceptionally(new IOException("MCP 响应无效或连接中断",e))); }
        finally { close(); }
    }

    public List<JsonNode> listTools() throws Exception {
        List<JsonNode> tools=new ArrayList<>();
        Set<String> cursors=new HashSet<>();
        String cursor=null;
        for(int page=0;page<20;page++) {
            JsonNode result=request("tools/list",cursor==null?Map.of():Map.of("cursor",cursor));
            if(!result.path("tools").isArray()) throw new IOException("tools/list 缺少 tools 数组");
            for(JsonNode tool:result.path("tools")) {
                if(tools.size()>=128) throw new IOException("外部工具超过 128 个额度");
                tools.add(tool);
            }
            cursor=result.path("nextCursor").isTextual()?result.path("nextCursor").asText():null;
            if(cursor==null || cursor.isEmpty()) return List.copyOf(tools);
            if(!cursors.add(cursor)) throw new IOException("tools/list 返回重复游标");
        }
        throw new IOException("tools/list 分页超过上限");
    }
    public boolean toolsChanged() { return toolsChanged; }
    @Override public void close() {
        if(!closed.compareAndSet(false,true)) return;
        pending.values().forEach(p->p.completeExceptionally(new IOException("MCP 连接已关闭，工具状态可能未知")));
        boolean interrupted=Thread.interrupted();
        ShellSupport.killQuietly(process);
        writes.shutdownNow();
        try { process.getOutputStream().close(); } catch(IOException ignored) {}
        try { process.getInputStream().close(); } catch(IOException ignored) {}
        try { process.getErrorStream().close(); } catch(IOException ignored) {}
        if(reader!=null && reader!=Thread.currentThread()) reader.interrupt();
        if(stderr!=null) stderr.interrupt();
        if(interrupted) Thread.currentThread().interrupt();
    }
}
