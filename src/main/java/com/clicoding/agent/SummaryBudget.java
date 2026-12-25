package com.clicoding.agent;

/** 按统一 Token 估算缩短摘要，保留首尾且明确标记有损，不丢弃整份摘要。 */
final class SummaryBudget {
    private SummaryBudget() { }

    static String fit(String text, int budget) {
        if (text == null || TokenEstimator.estimate(text) <= budget) return text;
        if (budget <= 0) return "";
        String marker = "\n[摘要已截短]\n";
        if (TokenEstimator.estimate(marker) > budget) marker = "…";
        int[] points = text.codePoints().toArray();
        int low = 0, high = points.length;
        String best = marker;
        while (low <= high) {
            int count = (low + high) >>> 1;
            int head = (count * 2 + 2) / 3;
            String candidate = new String(points, 0, head) + marker
                    + new String(points, points.length - (count - head), count - head);
            if (TokenEstimator.estimate(candidate) <= budget) {
                best = candidate;
                low = count + 1;
            } else high = count - 1;
        }
        return best;
    }
}
