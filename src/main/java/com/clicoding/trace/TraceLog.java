package com.clicoding.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** 有界结构化轨迹；默认仅记录元数据，写盘故障不会阻止已经发生的工具执行。 */
public final class TraceLog implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Deque<Map<String,Object>> events = new ArrayDeque<>();
    private BufferedWriter writer;
    private long bytes;
    private long dropped;
    private String fault;

    public TraceLog() {}
    public TraceLog(Path file) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        writer = Files.newBufferedWriter(file, java.nio.charset.StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try { Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        catch (UnsupportedOperationException | IOException ignored) {}
    }

    synchronized void append(Map<String,Object> event) {
        if (events.size() >= 10_000) { events.removeFirst(); dropped++; }
        events.addLast(Collections.unmodifiableMap(new LinkedHashMap<>(event)));
        if (writer == null) return;
        try {
            String line = JSON.writeValueAsString(event);
            bytes += line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
            if (bytes > 16_777_216) { fault = "轨迹达到 16 MiB 上限"; writer.close(); writer = null; return; }
            writer.write(line); writer.newLine(); writer.flush();
        } catch (IOException e) {
            fault = e.getMessage();
            try { writer.close(); } catch (IOException ignored) {}
            writer = null;
        }
    }
    public synchronized List<Map<String,Object>> events() { return List.copyOf(events); }
    public synchronized long dropped() { return dropped; }
    public synchronized String fault() { return fault; }
    /** 汇总同一 run 的结束事件，每次模型调用只计一次，缺失 usage 与已知用量分别报告。 */
    public synchronized Map<String,Object> summary(String requestedRun) {
        String run=requestedRun;
        if(run==null || run.isBlank()) {
            var recent=events.descendingIterator();
            while(recent.hasNext()) {
                var event=recent.next();
                if(event.get("parentSpanId")==null) { run=event.get("runId").toString(); break; }
            }
        }
        if(run==null) return Map.of();
        long calls=0,unknown=0,input=0,output=0,tools=0,errors=0,bounded=0;
        for(var event:events) if(run.equals(event.get("runId")) && event.get("phase").equals("end")) {
            var attrs=(Map<?,?>)event.get("attributes");
            if(event.get("kind").equals("llm")) {
                calls++;
                if("bounded-chat".equals(attrs.get("operation"))) bounded++;
                if(Boolean.TRUE.equals(attrs.get("usageKnown"))) {
                    input+=((Number)attrs.get("promptTokens")).longValue(); output+=((Number)attrs.get("completionTokens")).longValue();
                } else unknown++;
            }
            if(event.get("kind").equals("tool")) { tools++; if(event.get("status").equals("error")) errors++; }
        }
        String selected=run;
        if(events.stream().noneMatch(e->selected.equals(e.get("runId")))) return Map.of();
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("runId",run); result.put("modelCalls",calls); result.put("boundedCalls",bounded);
        result.put("unknownUsageCalls",unknown); result.put("knownPromptTokens",input); result.put("knownCompletionTokens",output);
        result.put("toolCalls",tools); result.put("toolErrors",errors); result.put("memoryEventsDropped",dropped);
        if(fault!=null) result.put("fault",fault);
        return Collections.unmodifiableMap(result);
    }
    @Override public synchronized void close() throws IOException { if (writer != null) { writer.close(); writer = null; } }
}
