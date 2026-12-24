package io.github.bubbletea007.ji.middleware;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Zero-dependency BM25 index with camelCase/snake_case, acronym, and CJK bigram tokenization,
 * shared by {@link ToolSearch} and optional catalog plugins such as {@code ji-skills}.
 */
public final class Bm25Index<T> {
    private static final double BM25_K1 = 1.5;
    private static final double BM25_B = 0.75;

    private record Doc<T>(T item, Map<String, Integer> tf, int length) {}

    private final List<Doc<T>> docs;
    private final Map<String, Double> idf;
    private final double avgLen;

    private Bm25Index(List<Doc<T>> docs, Map<String, Double> idf, double avgLen) {
        this.docs = docs;
        this.idf = idf;
        this.avgLen = avgLen;
    }

    public static <T> Bm25Index<T> of(List<T> items, Function<T, String> titleFn, Function<T, String> bodyFn) {
        List<Doc<T>> docs = new ArrayList<>(items.size());
        Map<String, Integer> df = new HashMap<>();
        long totalLen = 0;
        for (T item : items) {
            List<String> tokens = new ArrayList<>();
            List<String> titleTokens = tokenize(titleFn.apply(item));
            tokens.addAll(titleTokens);
            tokens.addAll(titleTokens);
            tokens.addAll(tokenize(bodyFn.apply(item)));
            Map<String, Integer> tf = new HashMap<>();
            for (String tok : tokens) tf.merge(tok, 1, Integer::sum);
            for (String unique : tf.keySet()) df.merge(unique, 1, Integer::sum);
            docs.add(new Doc<>(item, tf, tokens.size()));
            totalLen += tokens.size();
        }
        int n = Math.max(1, docs.size());
        double avgLen = Math.max(1.0, (double) totalLen / n);
        Map<String, Double> idf = new HashMap<>(df.size());
        df.forEach((term, freq) -> idf.put(term, Math.log(1.0 + (n - freq + 0.5) / (freq + 0.5))));
        return new Bm25Index<>(docs, idf, avgLen);
    }

    public List<T> search(String query, int limit) {
        if (query == null || query.isBlank() || docs.isEmpty() || limit <= 0) return List.of();
        Set<String> queryTerms = new HashSet<>(tokenize(query));
        if (queryTerms.isEmpty()) return List.of();
        record Scored<T>(T item, double score) {}
        List<Scored<T>> scored = new ArrayList<>();
        for (Doc<T> doc : docs) {
            double score = 0.0;
            for (String term : queryTerms) {
                int tf = doc.tf().getOrDefault(term, 0);
                if (tf == 0) continue;
                double termIdf = idf.getOrDefault(term, 0.0);
                score += termIdf
                        * ((tf * (BM25_K1 + 1.0)) / (tf + BM25_K1 * (1.0 - BM25_B + BM25_B * doc.length() / avgLen)));
            }
            if (score > 0.0) scored.add(new Scored<>(doc.item(), score));
        }
        scored.sort(Comparator.<Scored<T>>comparingDouble(Scored::score).reversed());
        List<T> out = new ArrayList<>(Math.min(limit, scored.size()));
        for (int i = 0; i < scored.size() && i < limit; i++) {
            out.add(scored.get(i).item());
        }
        return out;
    }

    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        boolean prevLower = false;
        boolean prevUpper = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                flushLatin(latin, out);
                prevLower = false;
                prevUpper = false;
                cjk.append(c);
            } else if (Character.isLetterOrDigit(c)) {
                flushCjk(cjk, out);
                boolean upper = Character.isUpperCase(c);
                boolean nextLower = i + 1 < text.length() && Character.isLowerCase(text.charAt(i + 1));
                if (latin.length() > 0 && upper && (prevLower || (prevUpper && nextLower))) {
                    flushLatin(latin, out);
                }
                latin.append(Character.toLowerCase(c));
                prevLower = Character.isLowerCase(c);
                prevUpper = upper;
            } else {
                flushLatin(latin, out);
                flushCjk(cjk, out);
                prevLower = false;
                prevUpper = false;
            }
        }
        flushLatin(latin, out);
        flushCjk(cjk, out);
        return out;
    }

    private static void flushLatin(StringBuilder sb, List<String> out) {
        if (sb.length() >= 2) out.add(sb.toString().toLowerCase(Locale.ROOT));
        sb.setLength(0);
    }

    private static void flushCjk(StringBuilder sb, List<String> out) {
        int len = sb.length();
        if (len == 1) {
            out.add(sb.toString());
        } else if (len >= 2) {
            for (int i = 0; i < len - 1; i++) out.add(sb.substring(i, i + 2));
        }
        sb.setLength(0);
    }

    private static boolean isCjk(char c) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(c);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || block == Character.UnicodeBlock.HIRAGANA
                || block == Character.UnicodeBlock.KATAKANA
                || block == Character.UnicodeBlock.HANGUL_SYLLABLES;
    }
}
