package io.github.bubbletea007.ji.core;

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

/**
 * KV-cache-preserving progressive tool discovery plugin for large tool catalogs (e.g. dozens or
 * hundreds of MCP / domain tools).
 *
 * <p>Registers every catalog tool with {@link AgentTool.Exposure#DEFERRED} so it never enters the
 * model's prompt prefix, exposing only two fixed meta-tools ({@code search_tools} and
 * {@code invoke_tool}). Default retrieval uses zero-dependency camelCase/snake_case + CJK bigram
 * tokenization with BM25 IDF scoring, and supports an optional pluggable {@link Retriever} for
 * custom semantic/embedding reranking.
 */
public final class ToolSearch implements AgentPlugin {
    public static final String DEFAULT_SEARCH_TOOL = "search_tools";
    public static final String DEFAULT_INVOKE_TOOL = "invoke_tool";
    public static final int DEFAULT_MAX_RESULTS = 8;
    private static final double BM25_K1 = 1.5;
    private static final double BM25_B = 0.75;

    /** Pluggable custom retriever (e.g. embedding / reranker) overriding built-in BM25 ranking. */
    @FunctionalInterface
    public interface Retriever {
        List<AgentTool<?>> retrieve(String query, List<AgentTool<?>> catalog, int limit);
    }

    public record SearchInput(
            @Description("Keywords describing the capability, domain, or tool name to search for. Use '*' to list.")
            String query,

            @Description("Optional maximum number of matching tools to return.")
            Optional<Integer> limit) {}

    private record IndexedTool(
            AgentTool<?> tool,
            String nameLower,
            String descLower,
            Set<String> nameTokens,
            Set<String> paramTokens,
            Map<String, Integer> termFreq,
            int docLength) {}

    private final List<IndexedTool> catalog;
    private final List<AgentTool<?>> catalogTools;
    private final Set<String> catalogNames;
    private final Map<String, Integer> docFreq;
    private final double avgDocLength;
    private final Retriever customRetriever;
    private final int maxResults;
    private final String searchToolName;
    private final String invokeToolName;

    private ToolSearch(
            Collection<? extends AgentTool<?>> tools,
            int maxResults,
            String searchToolName,
            String invokeToolName,
            Retriever customRetriever) {
        Map<String, AgentTool<?>> dedup = new LinkedHashMap<>();
        if (tools != null) {
            for (AgentTool<?> t : tools) {
                Objects.requireNonNull(t, "tool");
                if (t.metadata().exposure() != AgentTool.Exposure.HIDDEN) {
                    dedup.put(t.name(), t);
                }
            }
        }
        this.catalog = dedup.values().stream().map(ToolSearch::index).toList();
        this.catalogTools = this.catalog.stream().map(IndexedTool::tool).toList();
        this.catalogNames = Set.copyOf(dedup.keySet());
        Map<String, Integer> df = new HashMap<>();
        long totalLen = 0;
        for (IndexedTool item : this.catalog) {
            totalLen += item.docLength();
            for (String term : item.termFreq().keySet()) {
                df.merge(term, 1, Integer::sum);
            }
        }
        this.docFreq = Map.copyOf(df);
        this.avgDocLength = this.catalog.isEmpty() ? 1.0 : Math.max(1.0, (double) totalLen / this.catalog.size());
        this.customRetriever = customRetriever;
        this.maxResults = maxResults;
        this.searchToolName = searchToolName;
        this.invokeToolName = invokeToolName;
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

    public int size() {
        return catalog.size();
    }

    /** Ranks and returns up to {@code limit} matching tools from the deferred catalog. */
    public List<AgentTool<?>> search(String query, int limit) {
        if (catalog.isEmpty()) return List.of();
        int cap = Math.max(1, Math.min(limit <= 0 ? maxResults : limit, catalog.size()));
        String q = query == null ? "" : query.trim();
        if (q.isEmpty() || "*".equals(q) || "all".equalsIgnoreCase(q)) {
            return catalogTools.subList(0, cap);
        }
        if (customRetriever != null) {
            List<AgentTool<?>> custom = customRetriever.retrieve(q, catalogTools, cap);
            return custom == null ? List.of() : custom.stream().limit(cap).toList();
        }
        String qLower = q.toLowerCase(Locale.ROOT);
        List<String> queryTerms = tokenizeUnique(q);
        record Scored(AgentTool<?> tool, double score, int order) {}
        List<Scored> matches = new ArrayList<>();
        for (int i = 0; i < catalog.size(); i++) {
            IndexedTool item = catalog.get(i);
            double s = score(item, qLower, queryTerms);
            if (s > 0.0) matches.add(new Scored(item.tool(), s, i));
        }
        matches.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparingInt(Scored::order));
        return matches.stream().limit(cap).map(Scored::tool).toList();
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        for (IndexedTool item : catalog) {
            builder.tool(item.tool().exposure(AgentTool.Exposure.DEFERRED));
        }

        AgentTool<SearchInput> searchTool = AgentTool.of(
                        searchToolName,
                        "Search the on-demand tool catalog by keyword and return matching tool names and JSON schemas.",
                        SearchInput.class,
                        (input, ctx) -> {
                            int requested = input.limit().orElse(maxResults);
                            int effective = Math.max(1, Math.min(requested, maxResults * 2));
                            List<AgentTool<?>> found = search(input.query(), effective);
                            List<Map<String, Object>> specs = new ArrayList<>(found.size());
                            for (AgentTool<?> t : found) {
                                Map<String, Object> spec = new LinkedHashMap<>();
                                spec.put("name", t.name());
                                spec.put("description", t.description());
                                spec.put("readOnly", t.metadata().annotations().readOnly());
                                spec.put(
                                        "destructive",
                                        t.metadata().annotations().destructive());
                                spec.put("parameters", t.parameters().toMap());
                                specs.add(spec);
                            }
                            Map<String, Object> payload = new LinkedHashMap<>();
                            payload.put("totalCatalogTools", catalog.size());
                            payload.put("returned", specs.size());
                            payload.put("matches", specs);
                            return ToolResult.text(JsonCodec.write(payload));
                        })
                .readOnly()
                .guidelines("There are "
                        + catalog.size()
                        + " specialized tools available on demand. Call `"
                        + searchToolName
                        + "` to discover tool names and exact parameter schemas before calling `"
                        + invokeToolName
                        + "`.");

        Schema invokeSchema = Schema.object()
                .required("name", Schema.string("Exact tool name returned by " + searchToolName + "."))
                .required(
                        "arguments",
                        Schema.object()
                                .description("Arguments object matching the target tool's parameter schema.")
                                .additionalProperties(true)
                                .build())
                .build();

        @SuppressWarnings("unchecked")
        AgentTool<Map<String, Object>> invokeTool = AgentTool.ofMap(
                invokeToolName,
                "Invoke a deferred tool discovered via " + searchToolName + " with its JSON arguments.",
                invokeSchema,
                false,
                (input, ctx) -> {
                    Object rawName = input.get("name");
                    if (!(rawName instanceof String name) || name.isBlank()) {
                        return ToolResult.error("Missing required tool name.");
                    }
                    if (!catalogNames.contains(name)) {
                        return ToolResult.error("Tool \""
                                + name
                                + "\" is not in the searchable catalog. Call `"
                                + searchToolName
                                + "` first.");
                    }
                    Object rawArgs = input.get("arguments");
                    Map<String, Object> args = rawArgs instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                    return ctx.callTool(name, args);
                });

        builder.tool(searchTool).tool(invokeTool);
    }

    private double score(IndexedTool item, String qLower, List<String> queryTerms) {
        double total = 0.0;
        if (item.nameLower().equals(qLower)) total += 100.0;
        else if (item.nameLower().contains(qLower)) total += 25.0;
        if (item.descLower().contains(qLower)) total += 10.0;

        int n = catalog.size();
        for (String term : queryTerms) {
            int df = docFreq.getOrDefault(term, 0);
            if (df == 0) continue;
            double idf = Math.log((n - df + 0.5) / (df + 0.5) + 1.0);
            int tf = item.termFreq().getOrDefault(term, 0);
            if (tf > 0) {
                double norm = tf
                        * (BM25_K1 + 1.0)
                        / (tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (item.docLength() / avgDocLength)));
                double fieldBoost = item.nameTokens().contains(term)
                        ? 3.0
                        : (item.paramTokens().contains(term) ? 1.6 : 1.0);
                total += idf * norm * fieldBoost;
            }
        }
        return total;
    }

    private static IndexedTool index(AgentTool<?> tool) {
        String nameLower = tool.name().toLowerCase(Locale.ROOT);
        String descLower = tool.description().toLowerCase(Locale.ROOT);
        List<String> nameToks = tokenize(tool.name());
        List<String> descToks = tokenize(tool.description());
        Map<String, Object> schemaMap = tool.parameters().toMap();
        List<String> paramToks = extractPropertyTokens(schemaMap);

        Map<String, Integer> tf = new HashMap<>();
        int docLen = 0;
        for (String t : nameToks) {
            tf.merge(t, 2, Integer::sum); // name terms carry higher base weight
            docLen += 2;
        }
        for (String t : paramToks) {
            tf.merge(t, 1, Integer::sum);
            docLen++;
        }
        for (String t : descToks) {
            tf.merge(t, 1, Integer::sum);
            docLen++;
        }
        return new IndexedTool(
                tool,
                nameLower,
                descLower,
                Set.copyOf(nameToks),
                Set.copyOf(paramToks),
                Map.copyOf(tf),
                Math.max(1, docLen));
    }

    private static List<String> extractPropertyTokens(Map<String, Object> schemaMap) {
        Object props = schemaMap.get("properties");
        if (!(props instanceof Map<?, ?> map) || map.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (var e : map.entrySet()) {
            out.addAll(tokenize(String.valueOf(e.getKey())));
            if (e.getValue() instanceof Map<?, ?> propSpec && propSpec.get("description") instanceof String d) {
                out.addAll(tokenize(d));
            }
        }
        return out;
    }

    private static List<String> tokenizeUnique(String text) {
        List<String> all = tokenize(text);
        if (all.size() <= 1) return all;
        Set<String> seen = new HashSet<>();
        List<String> out = new ArrayList<>(all.size());
        for (String t : all) if (seen.add(t)) out.add(t);
        return out;
    }

    /**
     * Splits camelCase / PascalCase / snake_case identifiers into lowercase terms and emits
     * overlapping character bigrams for CJK scripts so partial Chinese/Japanese queries match
     * accurately without external tokenizer dependencies.
     */
    static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (isCjk(cp)) {
                flushLatin(latin, out);
                cjk.appendCodePoint(cp);
            } else if (Character.isLetterOrDigit(cp)) {
                flushCjk(cjk, out);
                if (!latin.isEmpty() && isCamelBoundary(text, i, cp)) {
                    flushLatin(latin, out);
                }
                latin.appendCodePoint(Character.toLowerCase(cp));
            } else {
                flushLatin(latin, out);
                flushCjk(cjk, out);
            }
            i += charCount;
        }
        flushLatin(latin, out);
        flushCjk(cjk, out);
        return out;
    }

    private static boolean isCamelBoundary(String text, int index, int cp) {
        if (!Character.isUpperCase(cp)) return false;
        int prev = text.codePointBefore(index);
        if (Character.isLowerCase(prev) || Character.isDigit(prev)) return true;
        int nextIdx = index + Character.charCount(cp);
        return Character.isUpperCase(prev)
                && nextIdx < text.length()
                && Character.isLowerCase(text.codePointAt(nextIdx));
    }

    private static boolean isCjk(int cp) {
        Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }

    private static void flushLatin(StringBuilder buf, List<String> out) {
        if (!buf.isEmpty()) {
            out.add(buf.toString());
            buf.setLength(0);
        }
    }

    private static void flushCjk(StringBuilder buf, List<String> out) {
        if (buf.isEmpty()) return;
        int[] cps = buf.codePoints().toArray();
        if (cps.length == 1) {
            out.add(new String(cps, 0, 1));
        } else {
            for (int i = 0; i < cps.length - 1; i++) {
                out.add(new String(cps, i, 2));
            }
        }
        buf.setLength(0);
    }

    public static final class Builder {
        private final List<AgentTool<?>> tools = new ArrayList<>();
        private Retriever retriever;
        private int maxResults = DEFAULT_MAX_RESULTS;
        private String searchToolName = DEFAULT_SEARCH_TOOL;
        private String invokeToolName = DEFAULT_INVOKE_TOOL;

        private Builder() {}

        public Builder tool(AgentTool<?> tool) {
            tools.add(Objects.requireNonNull(tool, "tool"));
            return this;
        }

        public Builder tools(AgentTool<?>... values) {
            if (values != null) for (AgentTool<?> t : values) tool(t);
            return this;
        }

        public Builder tools(Collection<? extends AgentTool<?>> values) {
            if (values != null) values.forEach(this::tool);
            return this;
        }

        public Builder toolsFrom(Object target) {
            return tools(AgentTools.from(target));
        }

        public Builder retriever(Retriever customRetriever) {
            this.retriever = customRetriever;
            return this;
        }

        public Builder maxResults(int value) {
            if (value < 1) throw new IllegalArgumentException("maxResults must be >= 1");
            this.maxResults = value;
            return this;
        }

        public Builder searchToolName(String name) {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("searchToolName must not be blank");
            this.searchToolName = name.trim();
            return this;
        }

        public Builder invokeToolName(String name) {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("invokeToolName must not be blank");
            this.invokeToolName = name.trim();
            return this;
        }

        public ToolSearch build() {
            return new ToolSearch(tools, maxResults, searchToolName, invokeToolName, retriever);
        }
    }
}
