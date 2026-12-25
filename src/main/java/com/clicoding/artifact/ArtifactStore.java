package com.clicoding.artifact;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** 按会话隔离的不可变工具输出仓库；无会话时只使用有额度的内存存储。 */
public final class ArtifactStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final int PER_ARTIFACT_CHARS = 262_144;
    public static final int PER_SESSION_CHARS = 2_097_152;
    private final Path directory;
    private volatile Supplier<String> sessions = () -> "memory";
    private volatile Supplier<List<String>> ancestors = List::of;
    private final Map<String,Usage> usage = new HashMap<>();
    private final Map<String,Stored> memory = new HashMap<>();

    /** 每份会话的已用与预留额度，防止多个只读工具同时突破上限。 */
    private static final class Usage { int chars; int count; }
    private record Stored(String session, String content, Map<String,Object> meta) {}
    public ArtifactStore(Path directory) throws IOException {
        this.directory = directory == null ? null : directory.toAbsolutePath().normalize();
        if (directory != null) Files.createDirectories(this.directory);
    }
    public void sessionSource(Supplier<String> source) { sessions = Objects.requireNonNull(source); }
    public void readableSessions(Supplier<List<String>> source) { ancestors = Objects.requireNonNull(source); }
    private String session() {
        String value = sessions.get();
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,100}")) throw new IllegalArgumentException("无效会话 ID");
        return value;
    }
    private Path sessionDir(String session) throws IOException {
        Path path = directory.resolve(session);
        Files.createDirectories(path);
        if (!path.toRealPath().startsWith(directory.toRealPath())) throw new IOException("产物目录链接越界");
        return path;
    }
    public synchronized Capture open(String tool, String callId) throws IOException {
        String session = session();
        Usage used = usage.get(session);
        if (used == null) {
            used = new Usage();
            if (directory != null) try (var files = Files.list(sessionDir(session))) {
                for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".txt")
                        || p.getFileName().toString().endsWith(".part")).limit(513).toList()) {
                    used.count++;
                    try { used.chars += (int)Math.min(PER_ARTIFACT_CHARS, Files.size(file)); }
                    catch (IOException e) { used.chars = PER_SESSION_CHARS; }
                }
            }
            usage.put(session, used);
        }
        if (used.count >= 512 || used.chars >= PER_SESSION_CHARS) return null;
        int cap = Math.min(PER_ARTIFACT_CHARS, PER_SESSION_CHARS - used.chars);
        used.chars += cap; used.count++;
        try { return new Capture(session, tool, callId, cap); }
        catch (IOException e) { used.chars -= cap; used.count--; throw e; }
    }

    /** Writer 达到额度后继续接收并计数，不能阻塞上游进程或回写工具结果。 */
    public final class Capture extends Writer {
        private final String id = UUID.randomUUID().toString().replace("-", "");
        private final String session, tool, callId;
        private final int cap;
        private final StringBuilder content;
        private Writer output;
        private final Path pending;
        private long total;
        private int stored;
        private boolean closed, failed, exhausted;
        private String reference;
        private Capture(String session, String tool, String callId, int cap) throws IOException {
            this.session=session; this.tool=tool; this.callId=callId; this.cap=cap;
            content = directory == null ? new StringBuilder() : null;
            pending = directory == null ? null : sessionDir(session).resolve(id + ".part");
            if (pending != null) {
                output=Files.newBufferedWriter(pending, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                try { Files.setPosixFilePermissions(pending, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
                catch (UnsupportedOperationException | IOException ignored) {}
            }
        }
        @Override public synchronized void write(char[] chars, int offset, int length) {
            if (closed) return;
            total += length;
            if (exhausted) return;
            int count = Math.min(length, cap - stored);
            if (count > 0 && stored + count == cap && Character.isHighSurrogate(chars[offset + count - 1])) count--;
            if (count < length) exhausted = true;
            if (count <= 0 || failed) return;
            try {
                if (output == null) content.append(chars, offset, count); else output.write(chars, offset, count);
                stored += count;
            } catch (IOException e) { failed=true; }
        }
        @Override public void flush() { /* 不逐片 flush，磁盘故障在结束时检测。 */ }
        public synchronized String finish(boolean sourceComplete) {
            if (closed) return reference;
            closed=true;
            try {
                if (output != null) output.close();
                if (failed) return null;
                String saved = directory == null ? content.toString() : Files.readString(pending);
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(saved.getBytes(StandardCharsets.UTF_8)));
                Map<String,Object> meta = new LinkedHashMap<>();
                meta.put("id",id); meta.put("session",session); meta.put("tool",tool); meta.put("toolCallId",String.valueOf(callId));
                meta.put("created",Instant.now().toString()); meta.put("storedChars",stored); meta.put("totalChars",total);
                meta.put("complete", sourceComplete && stored == total); meta.put("sha256",hash);
                if (directory == null) synchronized (ArtifactStore.this) { memory.put(id,new Stored(session,saved,Map.copyOf(meta))); }
                else {
                    Path dir=sessionDir(session);
                    Files.move(pending,dir.resolve(id+".txt"));
                    Path metadata=dir.resolve(id+".json");
                    Files.writeString(metadata,JSON.writeValueAsString(meta),StandardOpenOption.CREATE_NEW);
                    try { Files.setPosixFilePermissions(metadata, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
                    catch (UnsupportedOperationException | IOException ignored) {}
                }
                reference="[历史输出 artifact_id="+id+"；使用 read_artifact / search_artifact 检索；"
                        +(Boolean.TRUE.equals(meta.get("complete"))?"完整工具输出":"快照不完整")+"]\n";
                return reference;
            } catch (Exception e) { failed=true; return null; }
            finally {
                synchronized (ArtifactStore.this) { usage.get(session).chars -= cap-stored; }
                if (pending != null) try { Files.deleteIfExists(pending); } catch (IOException ignored) {}
            }
        }
        @Override public void close() { finish(false); }
    }

    public String save(String tool, String callId, String text) {
        try {
            Capture capture=open(tool,callId);
            if(capture==null) return "[历史输出未存储：会话额度已满]\n";
            capture.write(text);
            String ref=capture.finish(true);
            return ref==null?"[历史输出保存失败]\n":ref;
        } catch (Exception e) { return "[历史输出保存失败]\n"; }
    }
    private static com.fasterxml.jackson.databind.JsonNode metadata(Path path) throws IOException {
        try(var in=Files.newInputStream(path)) {
            byte[] bytes=in.readNBytes(4097);
            if(bytes.length>4096) throw new IOException("产物元数据超限");
            var value=JSON.readTree(bytes);
            if(value==null) throw new IOException("产物元数据损坏");
            return value;
        }
    }
    private synchronized Stored lookup(String id) throws IOException {
        if(id==null || !id.matches("[a-f0-9]{32}")) throw new IOException("无效 artifact_id");
        String session=session();
        if(directory==null) {
            Stored found=memory.get(id);
            if(found==null || !found.session().equals(session)) throw new IOException("本会话中未找到历史输出");
            return found;
        }
        List<String> readable=new ArrayList<>(); readable.add(session); readable.addAll(ancestors.get());
        Path dir=null;
        for(String candidate:readable) {
            if(!candidate.matches("[A-Za-z0-9_-]{1,100}")) continue;
            Path possible=sessionDir(candidate);
            if(Files.isRegularFile(possible.resolve(id+".json"), LinkOption.NOFOLLOW_LINKS)) { dir=possible; session=candidate; break; }
        }
        if(dir==null) throw new IOException("本会话及恢复来源中未找到历史输出");
        Path text=dir.resolve(id+".txt"), metaFile=dir.resolve(id+".json");
        if(!Files.isRegularFile(metaFile,LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(text,LinkOption.NOFOLLOW_LINKS)
                || Files.size(text)>PER_ARTIFACT_CHARS*4L) throw new IOException("历史输出不存在或已损坏");
        var meta=metadata(metaFile);
        if(!id.equals(meta.path("id").asText()) || !session.equals(meta.path("session").asText())) throw new IOException("历史输出归属不匹配");
        String body=Files.readString(text);
        try {
            String actual=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
            if(!actual.equals(meta.path("sha256").asText())) throw new IOException("历史输出内容校验失败");
        } catch(java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
        Map<String,Object> values=JSON.convertValue(meta,new com.fasterxml.jackson.core.type.TypeReference<>(){});
        return new Stored(session,body,values);
    }
    public String read(String id,int offset,int limit) throws IOException {
        Stored stored=lookup(id);
        return select(stored,offset,limit,null);
    }
    public String search(String id,String query,int limit) throws IOException {
        if(query==null || query.isBlank() || query.length()>1000) throw new IOException("query 需为 1～1000 字符的文本");
        return select(lookup(id),1,limit,query.toLowerCase(Locale.ROOT));
    }
    private String select(Stored stored,int offset,int limit,String query) throws IOException {
        StringBuilder out=new StringBuilder("[历史工具输出；complete="+stored.meta().get("complete")+"]\n");
        int number=0,hits=0;
        try(var reader=new BufferedReader(new StringReader(stored.content()))) {
            String line;
            while((line=reader.readLine())!=null) {
                number++;
                if(number<offset || query!=null && !line.toLowerCase(Locale.ROOT).contains(query)) continue;
                if(line.length()>8000) {
                    int at=query==null?0:Math.max(0,line.toLowerCase(Locale.ROOT).indexOf(query)-200);
                    line=line.substring(at,Math.min(line.length(),at+8000))+"...[长行摘录]";
                }
                if(hits++>=Math.max(1,Math.min(limit,200)) || out.length()+line.length()>14_000) { out.append("[返回额度已满，可调整 offset 或搜索词]\n"); break; }
                out.append(number).append('\t').append(line).append('\n');
            }
        }
        if(hits==0) out.append("未找到内容\n");
        return out.toString();
    }
}
