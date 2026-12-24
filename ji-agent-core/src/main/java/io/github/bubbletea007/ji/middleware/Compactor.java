package io.github.bubbletea007.ji.middleware;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Prompt;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.ToolDefinition;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.Compaction;

/**
 * Summarizes older conversation turns when context approaches the model's window limit or when
 * a provider reports context-length overflow (automatic compact-and-retry recovery).
 */
public final class Compactor implements AgentInterceptor {
    public static final int DEFAULT_RESERVE_TOKENS = 16_384;
    public static final int DEFAULT_KEEP_RECENT_TOKENS = 20_000;
    private static final int MAX_SUMMARY_INPUT_CHARS = 120_000;
    private static final ChatOptions DEFAULT_SUMMARIZER_OPTIONS =
            ChatOptions.builder().thinkingLevel(ThinkingLevel.OFF).build();
    private static final String SUMMARY_SYSTEM =
            "You summarize prior conversation history for an AI agent. Preserve key facts, "
                    + "decisions, file paths, tool results, unresolved errors, failed attempts "
                    + "(so the agent does not repeat them), and pending tasks concisely.";

    private final ChatModel summarizer;
    private final int reserveTokens;
    private final int keepRecentTokens;
    private final int contextWindowOverride;
    private final ChatOptions summarizerOptions;
    private final Map<ToolDefinition, Integer> toolTokenCache = new WeakHashMap<>();

    private Compactor(
            ChatModel summarizer,
            int reserveTokens,
            int keepRecentTokens,
            int contextWindowOverride,
            ChatOptions summarizerOptions) {
        this.summarizer = Objects.requireNonNull(summarizer, "summarizer");
        this.reserveTokens = Math.max(0, reserveTokens);
        this.keepRecentTokens = Math.max(0, keepRecentTokens);
        this.contextWindowOverride = contextWindowOverride;
        this.summarizerOptions = summarizerOptions == null ? DEFAULT_SUMMARIZER_OPTIONS : summarizerOptions;
    }

    public static Compactor of(ChatModel summarizer) {
        return new Compactor(
                summarizer, DEFAULT_RESERVE_TOKENS, DEFAULT_KEEP_RECENT_TOKENS, 0, DEFAULT_SUMMARIZER_OPTIONS);
    }

    public static Compactor of(ChatModel summarizer, int reserveTokens, int keepRecentTokens) {
        return new Compactor(summarizer, reserveTokens, keepRecentTokens, 0, DEFAULT_SUMMARIZER_OPTIONS);
    }

    public Compactor withContextWindow(int contextWindow) {
        if (contextWindow < 0) throw new IllegalArgumentException("contextWindow must be >= 0");
        return new Compactor(summarizer, reserveTokens, keepRecentTokens, contextWindow, summarizerOptions);
    }

    public Compactor withSummarizerOptions(ChatOptions options) {
        return new Compactor(summarizer, reserveTokens, keepRecentTokens, contextWindowOverride, options);
    }

    public int estimateTokens(List<Message> messages) {
        int total = 0;
        if (messages != null) for (Message m : messages) total += estimateTokens(m);
        return total;
    }

    public int estimateTokens(Prompt prompt) {
        if (prompt == null) return 0;
        int total = estimateTokens(prompt.messages());
        String sys = prompt.effectiveSystemPrompt();
        if (!sys.isEmpty()) total += estimateTextTokens(sys) + 4;
        for (ToolDefinition td : prompt.tools()) {
            total += estimateToolTokens(td);
        }
        return total;
    }

    private int estimateToolTokens(ToolDefinition td) {
        synchronized (toolTokenCache) {
            Integer cached = toolTokenCache.get(td);
            if (cached != null) return cached;
        }
        int tokens = estimateTextTokens(td.name())
                + estimateTextTokens(td.description())
                + estimateTextTokens(JsonCodec.write(td.parameters().toMap()));
        synchronized (toolTokenCache) {
            if (toolTokenCache.size() > 256) toolTokenCache.clear();
            toolTokenCache.put(td, tokens);
        }
        return tokens;
    }

    public boolean shouldCompact(List<Message> messages, int contextWindow) {
        if (contextWindow <= 0) return false;
        int threshold = Math.max(1, contextWindow - reserveTokens);
        return estimateTokens(messages) >= threshold;
    }

    public boolean shouldCompact(Prompt prompt, int contextWindow) {
        if (contextWindow <= 0 || prompt == null || prompt.messages().size() <= 1) return false;
        int threshold = Math.max(1, contextWindow - reserveTokens);
        int msgTokens = estimateTokens(prompt.messages());
        if (msgTokens <= 0) return false;
        return estimateTokens(prompt) >= threshold && msgTokens > keepRecentTokens;
    }

    public List<Message> compact(List<Message> messages) {
        return compact(messages, null);
    }

    public List<Message> compact(List<Message> messages, String customInstructions) {
        if (messages == null || messages.size() <= 1) return messages == null ? List.of() : List.copyOf(messages);
        Compaction compaction = buildCompaction(messages, customInstructions, null, false);
        return compaction == null ? List.copyOf(messages) : compaction.applyTo(messages);
    }

    /**
     * Produces a {@link Compaction} record for manual compaction, or empty when the history has
     * nothing to summarize.
     */
    public Optional<Compaction> summarize(List<Message> messages, String customInstructions) {
        return Optional.ofNullable(buildCompaction(messages, customInstructions, null, false));
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        int window = contextWindowOverride > 0
                ? contextWindowOverride
                : call.model().info().contextWindow();
        Prompt ctx = call.request().prompt();
        CancellationToken cancel = call.cancellation();
        if (ctx.messages().size() > 1 && shouldCompact(ctx, window)) {
            call = call.compact(
                    new Compaction.Request(Compaction.Reason.THRESHOLD, false, cancel),
                    persisted -> buildCompaction(persisted, null, cancel, false));
        }
        try {
            return next.proceed(call);
        } catch (JiException error) {
            if (isContextOverflow(error) && call.request().prompt().messages().size() > 1) {
                ModelCall recovered = call.compact(
                        new Compaction.Request(Compaction.Reason.OVERFLOW, true, cancel),
                        persisted -> buildCompaction(persisted, null, cancel, true));
                if (recovered != call) {
                    return next.proceed(recovered);
                }
            }
            throw error;
        }
    }

    private Compaction buildCompaction(
            List<Message> messages, String customInstructions, CancellationToken cancel, boolean forceProgress) {
        if (messages == null || messages.size() <= 1) return null;
        int split = findSafeSplitIndex(messages, forceProgress);
        if (split <= 0) return null;

        List<Message> older = messages.subList(0, split);
        String prompt = buildPrompt(older, customInstructions);
        CancellationToken tok = cancel == null ? CancellationToken.none() : cancel;
        Message.Assistant reply = summarizer.chat(
                Prompt.of(SUMMARY_SYSTEM, List.of(Message.user(prompt)), List.of()), summarizerOptions, tok, null);
        if (reply.isError() || reply.stopReason() == StopReason.LENGTH || reply.stopReason() == StopReason.REFUSAL) {
            throw new JiException(
                    JiException.Code.SESSION,
                    "Compaction summarizer failed: "
                            + (reply.errorMessage() == null ? reply.stopReason() : reply.errorMessage()));
        }
        String summary = reply.text().trim();
        if (summary.isEmpty()) {
            throw new JiException(JiException.Code.SESSION, "Compaction summarizer returned an empty summary");
        }
        return new Compaction(
                summary,
                split,
                estimateTokens(messages),
                reply.usage(),
                JsonCodec.obj("provider", reply.provider(), "modelId", reply.model()));
    }

    private static final Pattern OVERFLOW_PATTERN =
            Pattern.compile("(?i)(?:context[_ ]length|context[_ ]window|maximum context|prompt[_ ]is[_ ]too[_ ]long"
                    + "|prompt_too_long|input is too long|too many tokens|token limit|maximum number of tokens"
                    + "|decoded body exceeds|payload too large|(?<![a-z0-9_])request[_ ]too[_ ]large)");

    public static boolean isContextOverflow(JiException error) {
        if (!error.is(JiException.Code.PROVIDER) || error.getMessage() == null) return false;
        return OVERFLOW_PATTERN.matcher(error.getMessage()).find();
    }

    private int findSafeSplitIndex(List<Message> messages, boolean forceProgress) {
        int recentTokens = 0;
        int split = messages.size();
        for (int i = messages.size() - 1; i >= 0; i--) {
            int tokens = estimateTokens(messages.get(i));
            if (recentTokens + tokens > keepRecentTokens && split < messages.size()) break;
            recentTokens += tokens;
            split = i;
        }
        while (split > 0 && split < messages.size() && messages.get(split) instanceof Message.ToolResult) {
            split--;
        }
        if (forceProgress && messages.size() > 1) {
            int retainedTokens = 0;
            for (int i = split; i < messages.size(); i++) retainedTokens += estimateTokens(messages.get(i));
            if (split == 0 || retainedTokens > keepRecentTokens) {
                int candidate = messages.size() - 1;
                while (candidate > split && messages.get(candidate) instanceof Message.ToolResult) candidate--;
                return candidate > split ? candidate : messages.size();
            }
        }
        return split;
    }

    private static int estimateTokens(Message m) {
        if (m == null) return 0;
        return switch (m) {
            case Message.System s -> estimateTextTokens(s.text()) + 4;
            case Message.User u -> estimateBlocks(u.content()) + 4;
            case Message.Assistant a -> estimateBlocks(a.content()) + 4;
            case Message.ToolResult tr -> estimateBlocks(tr.content()) + 8;
        };
    }

    private static int estimateBlocks(List<Content> blocks) {
        int tokens = 0;
        for (Content b : blocks) {
            switch (b) {
                case Content.Text t -> tokens += estimateTextTokens(t.text());
                case Content.Thinking th -> tokens += estimateTextTokens(th.thinking());
                case Content.ToolCall tc ->
                    tokens += estimateTextTokens(tc.name()) + estimateTextTokens(JsonCodec.write(tc.arguments()));
                case Content.Image ignored -> tokens += 1_000;
                case Content.Document ignored -> tokens += 2_000;
            }
        }
        return tokens;
    }

    /**
     * CJK/non-ASCII-aware token estimator: ASCII averages ~4 chars/token while CJK and other
     * multi-byte scripts average ~1.5 tokens/char under modern BPE tokenizers.
     */
    public static int estimateTextTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        int ascii = 0;
        int nonAscii = 0;
        for (int i = 0, n = text.length(); i < n; i++) {
            if (text.charAt(i) < 128) ascii++;
            else nonAscii++;
        }
        return (ascii + 3) / 4 + (nonAscii * 3 + 1) / 2;
    }

    private static String buildPrompt(List<Message> older, String customInstructions) {
        StringBuilder sb = new StringBuilder("Summarize the following conversation:\n\n");
        for (Message m : older) {
            if (sb.length() >= MAX_SUMMARY_INPUT_CHARS) {
                sb.append("\n... [earlier transcript truncated for summarizer budget]\n");
                break;
            }
            switch (m) {
                case Message.System s -> appendCapped(sb, "SYSTEM: ", s.text());
                case Message.User u -> appendContentSummary(sb, "USER: ", u.content());
                case Message.Assistant a -> {
                    String text = summarizeBlocks(a.content(), false);
                    if (!text.isEmpty()) appendCapped(sb, "ASSISTANT: ", text);
                    for (Content.ToolCall tc : a.toolCalls()) {
                        appendCapped(sb, "TOOL_CALL " + tc.name() + " ", JsonCodec.write(tc.arguments()));
                    }
                }
                case Message.ToolResult tr ->
                    appendContentSummary(
                            sb, (tr.isError() ? "TOOL_ERROR " : "TOOL_RESULT ") + tr.toolName() + ": ", tr.content());
            }
        }
        if (customInstructions != null && !customInstructions.isBlank()) {
            sb.append("\nAdditional instructions: ").append(customInstructions);
        }
        return sb.toString();
    }

    private static void appendContentSummary(StringBuilder sb, String prefix, List<Content> blocks) {
        appendCapped(sb, prefix, summarizeBlocks(blocks, true));
    }

    private static String summarizeBlocks(List<Content> blocks, boolean includePlaceholders) {
        StringBuilder out = new StringBuilder();
        for (Content block : blocks) {
            String part = switch (block) {
                case Content.Text t -> t.text();
                case Content.Image img ->
                    includePlaceholders
                            ? "[image: " + (img.mimeType().isBlank() ? "unknown" : img.mimeType()) + "]"
                            : "";
                case Content.Document doc ->
                    includePlaceholders
                            ? "[document: " + (doc.filename().isBlank() ? doc.mimeType() : doc.filename()) + "]"
                            : "";
                case Content.Thinking ignored -> "";
                case Content.ToolCall ignored -> "";
            };
            if (!part.isEmpty()) {
                if (!out.isEmpty()) out.append('\n');
                out.append(part);
            }
        }
        return out.toString();
    }

    private static void appendCapped(StringBuilder sb, String prefix, String body) {
        int remaining = MAX_SUMMARY_INPUT_CHARS - sb.length();
        if (remaining <= 0) return;
        sb.append(prefix);
        if (body.length() <= remaining) sb.append(body);
        else sb.append(body, 0, Math.max(0, remaining - 20)).append("... [truncated]");
        sb.append('\n');
    }
}
