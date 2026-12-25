package com.clicoding.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;

/** 只读取恢复链的会话头，授予派生会话访问祖先产物的权限，拒绝无关会话。 */
public final class SessionLineage {
    private final SessionStore store;
    private String cached;
    private List<String> ancestors=List.of();
    public SessionLineage(SessionStore store) { this.store=store; }
    public synchronized List<String> ancestors(Transcript transcript) {
        if(store==null || transcript==null || transcript.meta()==null) return List.of();
        SessionMeta current=transcript.meta();
        if(current.id().equals(cached)) return ancestors;
        List<String> found=new ArrayList<>();
        String parent=current.resumedFrom();
        Set<String> seen=new HashSet<>(); seen.add(current.id());
        while(parent!=null && parent.matches("[A-Za-z0-9_-]{1,100}") && seen.add(parent) && found.size()<128) {
            try {
                Path file=store.sessionsDir().resolve(parent+".jsonl");
                if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) break;
                try(var reader=Files.newBufferedReader(file)) {
                    String line=com.clicoding.os.BoundedReader.readLine(reader,16_384,true);
                    var meta=new ObjectMapper().readTree(line);
                    if(!meta.path("type").asText().equals("session") || !parent.equals(meta.path("id").asText())
                            || !store.workspace().toString().equals(meta.path("cwd").asText())) break;
                    found.add(parent);
                    parent=meta.path("resumedFrom").isTextual()?meta.path("resumedFrom").asText():null;
                }
            } catch(Exception e) { break; }
        }
        cached=current.id(); ancestors=List.copyOf(found);
        return ancestors;
    }
}
