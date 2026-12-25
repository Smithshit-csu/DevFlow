package com.clicoding.memory;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.*;

/** 无外部服务的中英文词项检索，用字段权重和逆文档频率降低常见词干扰。 */
public final class MemorySearch {
    private static final Pattern ENGLISH = Pattern.compile("[a-z0-9_./-]{2,}");
    private static final Pattern CHINESE = Pattern.compile("[\\p{IsHan}]+");
    private static final Set<String> STOP = Set.of("the", "and", "this", "that", "what", "how", "please", "现在", "一下", "什么", "怎么", "帮我");
    private MemorySearch() {}
    public record Match(MemoryEntry entry, double score) {}
    public static List<Match> search(List<MemoryEntry> entries, String query, int limit) {
        Set<String> wanted = terms(query);
        if (wanted.isEmpty()) return List.of();
        Map<String, Integer> frequencies = new HashMap<>();
        List<Set<String>> documents = new ArrayList<>();
        for (var entry : entries) {
            var document = terms(entry.key() + " " + String.join(" ", entry.tags()) + " " + entry.content());
            documents.add(document);
            wanted.stream().filter(document::contains).forEach(t -> frequencies.merge(t, 1, Integer::sum));
        }
        List<Match> matches = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            Set<String> key = terms(entry.key()), tags = terms(String.join(" ", entry.tags()));
            double score = 0;
            for (String term : wanted) if (documents.get(i).contains(term)) {
                double idf = Math.log(1 + (entries.size() - frequencies.get(term) + 0.5) / (frequencies.get(term) + 0.5));
                score += idf * (key.contains(term) ? 6 : tags.contains(term) ? 4 : 1);
            }
            if (score > 0) matches.add(new Match(entry, score));
        }
        return matches.stream().sorted(Comparator.comparingDouble(Match::score).reversed()
                .thenComparing(m -> m.entry().updatedAt(), Comparator.reverseOrder()).thenComparing(m -> m.entry().key()))
                .limit(Math.max(1, Math.min(20, limit))).toList();
    }
    private static Set<String> terms(String raw) {
        if (raw == null) return Set.of();
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        if (text.length() > 4096) text = text.substring(text.length() - 4096);
        Set<String> terms = new LinkedHashSet<>();
        Matcher words = ENGLISH.matcher(text);
        while (words.find() && terms.size() < 256) {
            String word = words.group(); terms.add(word);
            for (String part : word.split("[./_-]")) if (part.length() > 1) terms.add(part);
        }
        Matcher chinese = CHINESE.matcher(text);
        while (chinese.find() && terms.size() < 256) {
            int[] points = chinese.group().codePoints().toArray();
            if (points.length == 1) terms.add(chinese.group());
            for (int i = 0; i + 1 < points.length && terms.size() < 256; i++) terms.add(new String(points, i, 2));
        }
        terms.removeAll(STOP);
        return terms;
    }
}
