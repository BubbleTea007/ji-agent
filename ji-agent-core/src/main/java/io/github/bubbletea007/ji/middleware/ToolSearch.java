package io.github.bubbletea007.ji.middleware;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * KV-cache-stable progressive tool discovery {@link AgentPlugin}.
 *
 * <p>Registers large tool catalogs as {@link AgentTool.Exposure#DEFERRED} and exposes only two
 * fixed top-level tools ({@code search_tools} and {@code invoke_tool}), preserving prompt prefix
 * cache hits while supporting zero-dependency camelCase/snake_case + CJK bigram BM25 search or a
 * custom {@link Retriever}.
 */
public final class ToolSearch implements AgentPlugin {
    private static final int DEFAULT_LIMIT = 5;
    private static final double BM25_K1 = 1.5;
    private static final double BM25_B = 0.75;
    private static final Schema SEARCH_SCHEMA = Schema.object()
            .required("query", Schema.string("Keywords describing the capability or tool needed."))
            .optional("limit", Schema.integer("Maximum number of matching tools to return (1..20, default 5)."))
            .build();

    /** Pluggable retrieval backend for ranking deferred tools against a natural-language query. */
    @FunctionalInterface
    public interface Retriever {
        List<AgentTool<?>> search(String query, List<AgentTool<?>> catalog, int limit);
    }

    public record SearchInput(
            @Description("Keywords describing the capability or tool needed.")
            String query,

            @Description("Maximum number of matching tools to return (1..20, default 5).")
            Optional<Integer> limit) {}

    private final List<AgentTool<?>> catalog;
    private final Retriever retriever;
    private final int defaultLimit;

    private ToolSearch(List<AgentTool<?>> catalog, Retriever retriever, int defaultLimit) {
        Map<String, AgentTool<?>> dedup = new LinkedHashMap<>();
        for (AgentTool<?> tool : catalog) {
            if (tool != null) dedup.put(tool.name(), tool.withExposure(AgentTool.Exposure.DEFERRED));
        }
        this.catalog = List.copyOf(dedup.values());
        this.retriever = retriever != null ? retriever : new Bm25Retriever(this.catalog);
        this.defaultLimit = defaultLimit;
    }

    public static ToolSearch of(AgentTool<?>... tools) {
        return builder().tools(tools).build();
    }

    public static ToolSearch of(Collection<? extends AgentTool<?>> tools) {
        return builder().tools(tools).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public List<AgentTool<?>> catalog() {
        return catalog;
    }

    public List<AgentTool<?>> search(String query, int limit) {
        int capped = Math.max(1, Math.min(20, limit <= 0 ? defaultLimit : limit));
        if (query == null || query.isBlank() || catalog.isEmpty()) return List.of();
        List<AgentTool<?>> hits = retriever.search(query, catalog, capped);
        if (hits == null || hits.isEmpty()) return List.of();
        return hits.size() <= capped ? List.copyOf(hits) : List.copyOf(hits.subList(0, capped));
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        builder.tools(catalog);
        builder.tool(searchTool());
        builder.tool(invokeTool());
        if (!catalog.isEmpty()) {
            builder.appendSystemPrompt("Additional deferred tools ("
                    + catalog.size()
                    + " total) are available via `search_tools` and executed via `invoke_tool`.");
        }
    }

    private AgentTool<SearchInput> searchTool() {
        return AgentTool.of(
                        "search_tools",
                        "Search available deferred tools by keyword and return their names, descriptions, and JSON parameter schemas.",
                        SEARCH_SCHEMA,
                        args -> {
                            String query = args != null && args.get("query") instanceof String s ? s : "";
                            Optional<Integer> limit = args != null && args.get("limit") instanceof Number n
                                    ? Optional.of(n.intValue())
                                    : Optional.empty();
                            return new SearchInput(query, limit);
                        },
                        (in, ctx) -> {
                            int lim = in.limit().orElse(defaultLimit);
                            List<AgentTool<?>> matches = search(in.query(), lim);
                            if (matches.isEmpty()) {
                                return ToolResult.text("No matching tools found for query: " + in.query());
                            }
                            List<Map<String, Object>> payload = new ArrayList<>(matches.size());
                            for (AgentTool<?> t : matches) {
                                payload.add(JsonCodec.obj(
                                        "name", t.name(),
                                        "description", t.description(),
                                        "parameters", t.parameters().toMap()));
                            }
                            return ToolResult.text(JsonCodec.write(payload));
                        })
                .readOnly();
    }

    private AgentTool<Map<String, Object>> invokeTool() {
        Schema schema = Schema.object()
                .required("name", Schema.string("Exact name of a deferred tool returned by search_tools."))
                .optional(
                        "arguments", Schema.object().additionalProperties(true).build())
                .build();
        return AgentTool.ofMap(
                "invoke_tool",
                "Invoke a deferred tool discovered via search_tools by exact name and JSON arguments.",
                schema,
                false,
                (args, ctx) -> {
                    String name = args.get("name") instanceof String s ? s : null;
                    if (name == null || name.isBlank()) return ToolResult.error("Tool name is required.");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> toolArgs =
                            args.get("arguments") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    return ctx.callTool(name, toolArgs);
                });
    }

    public static final class Builder {
        private final List<AgentTool<?>> tools = new ArrayList<>();
        private Retriever retriever;
        private int defaultLimit = DEFAULT_LIMIT;

        public Builder tool(AgentTool<?> tool) {
            if (tool != null) tools.add(tool);
            return this;
        }

        public Builder tools(AgentTool<?>... extra) {
            if (extra != null) {
                for (AgentTool<?> t : extra) if (t != null) tools.add(t);
            }
            return this;
        }

        public Builder tools(Collection<? extends AgentTool<?>> extra) {
            if (extra != null) {
                for (AgentTool<?> t : extra) if (t != null) tools.add(t);
            }
            return this;
        }

        public Builder retriever(Retriever retriever) {
            this.retriever = retriever;
            return this;
        }

        public Builder defaultLimit(int defaultLimit) {
            if (defaultLimit < 1 || defaultLimit > 20) {
                throw new IllegalArgumentException("defaultLimit must be in 1..20");
            }
            this.defaultLimit = defaultLimit;
            return this;
        }

        public ToolSearch build() {
            return new ToolSearch(tools, retriever, defaultLimit);
        }
    }

    private static final class Bm25Retriever implements Retriever {
        private record Doc(AgentTool<?> tool, Map<String, Integer> tf, int length) {}

        private final List<Doc> docs;
        private final Map<String, Double> idf;
        private final double avgLen;

        Bm25Retriever(List<AgentTool<?>> catalog) {
            this.docs = new ArrayList<>(catalog.size());
            Map<String, Integer> df = new HashMap<>();
            long totalLen = 0;
            for (AgentTool<?> tool : catalog) {
                List<String> tokens = new ArrayList<>();
                List<String> nameTokens = tokenize(tool.name());
                tokens.addAll(nameTokens);
                tokens.addAll(nameTokens);
                tokens.addAll(tokenize(tool.description()));
                Map<String, Integer> tf = new HashMap<>();
                for (String tok : tokens) tf.merge(tok, 1, Integer::sum);
                for (String unique : tf.keySet()) df.merge(unique, 1, Integer::sum);
                docs.add(new Doc(tool, tf, tokens.size()));
                totalLen += tokens.size();
            }
            int n = Math.max(1, docs.size());
            this.avgLen = Math.max(1.0, (double) totalLen / n);
            this.idf = new HashMap<>(df.size());
            df.forEach((term, freq) -> idf.put(term, Math.log(1.0 + (n - freq + 0.5) / (freq + 0.5))));
        }

        @Override
        public List<AgentTool<?>> search(String query, List<AgentTool<?>> catalog, int limit) {
            Set<String> queryTerms = new HashSet<>(tokenize(query));
            if (queryTerms.isEmpty()) return List.of();
            record Scored(AgentTool<?> tool, double score) {}
            List<Scored> scored = new ArrayList<>();
            for (Doc doc : docs) {
                double score = 0.0;
                for (String term : queryTerms) {
                    int tf = doc.tf().getOrDefault(term, 0);
                    if (tf == 0) continue;
                    double termIdf = idf.getOrDefault(term, 0.0);
                    score += termIdf
                            * ((tf * (BM25_K1 + 1.0))
                                    / (tf + BM25_K1 * (1.0 - BM25_B + BM25_B * doc.length() / avgLen)));
                }
                if (score > 0.0) scored.add(new Scored(doc.tool(), score));
            }
            scored.sort(Comparator.comparingDouble(Scored::score).reversed());
            List<AgentTool<?>> out = new ArrayList<>(Math.min(limit, scored.size()));
            for (int i = 0; i < scored.size() && i < limit; i++)
                out.add(scored.get(i).tool());
            return out;
        }
    }

    static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                flushLatin(latin, out);
                cjk.append(c);
            } else if (Character.isLetterOrDigit(c)) {
                flushCjk(cjk, out);
                if (latin.length() > 0
                        && Character.isUpperCase(c)
                        && Character.isLowerCase(latin.charAt(latin.length() - 1))) {
                    flushLatin(latin, out);
                }
                latin.append(Character.toLowerCase(c));
            } else {
                flushLatin(latin, out);
                flushCjk(cjk, out);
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
