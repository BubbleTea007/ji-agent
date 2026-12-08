package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Context;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ToolDefinition;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.Compaction;

/**
 * Summarizes older conversation turns when context approaches the model's window limit or when
 * a provider reports context-length overflow (automatic compact-and-retry recovery).
 *
 * <p>Delegates lazily via {@link ModelCall#compact(Compaction.Request, java.util.function.Function)}
 * so {@link SessionHook#interceptCompact} executes <em>before</em> invoking the summarizer LLM.
 */
public final class Compactor implements AgentInterceptor {
    public static final int DEFAULT_RESERVE_TOKENS = 16_384;
    public static final int DEFAULT_KEEP_RECENT_TOKENS = 20_000;
    private static final int MAX_SUMMARY_INPUT_CHARS = 120_000;
    private static final String SUMMARY_SYSTEM =
            "You summarize prior conversation history for an AI agent. Preserve key facts, "
                    + "decisions, file paths, tool results, and pending tasks concisely.";

    private final ChatModel summarizer;
    private final int reserveTokens;
    private final int keepRecentTokens;
    private final int contextWindowOverride;

    private Compactor(ChatModel summarizer, int reserveTokens, int keepRecentTokens, int contextWindowOverride) {
        this.summarizer = Objects.requireNonNull(summarizer, "summarizer");
        this.reserveTokens = Math.max(0, reserveTokens);
        this.keepRecentTokens = Math.max(0, keepRecentTokens);
        this.contextWindowOverride = contextWindowOverride;
    }

    public static Compactor of(ChatModel summarizer) {
        return new Compactor(summarizer, DEFAULT_RESERVE_TOKENS, DEFAULT_KEEP_RECENT_TOKENS, 0);
    }

    public static Compactor of(ChatModel summarizer, int reserveTokens, int keepRecentTokens) {
        return new Compactor(summarizer, reserveTokens, keepRecentTokens, 0);
    }

    public Compactor withContextWindow(int contextWindow) {
        return new Compactor(summarizer, reserveTokens, keepRecentTokens, contextWindow);
    }

    public int estimateTokens(List<Message> messages) {
        int total = 0;
        if (messages != null) for (Message m : messages) total += estimateTokens(m);
        return total;
    }

    public int estimateTokens(Context context) {
        if (context == null) return 0;
        int total = estimateTokens(context.messages());
        String sys = context.effectiveSystemPrompt();
        if (!sys.isEmpty()) total += (sys.length() + 3) / 4 + 4;
        for (ToolDefinition td : context.tools()) {
            total += (td.name().length()
                            + td.description().length()
                            + JsonCodec.write(td.parameters().toMap()).length()
                            + 3)
                    / 4;
        }
        return total;
    }

    public boolean shouldCompact(List<Message> messages, int contextWindow) {
        if (contextWindow <= 0) return false;
        int threshold = Math.max(1, contextWindow - reserveTokens);
        return estimateTokens(messages) >= threshold;
    }

    public boolean shouldCompact(Context context, int contextWindow) {
        if (contextWindow <= 0 || context == null) return false;
        int threshold = Math.max(1, contextWindow - reserveTokens);
        return estimateTokens(context) >= threshold;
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
     * Produces a {@link Compaction} record for manual compaction (e.g. {@link SessionManager#compact}),
     * or empty when the history has nothing to summarize.
     */
    public java.util.Optional<Compaction> summarize(List<Message> messages, String customInstructions) {
        return java.util.Optional.ofNullable(buildCompaction(messages, customInstructions, null, false));
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        int window = contextWindowOverride > 0
                ? contextWindowOverride
                : call.model().info().contextWindow();
        Context ctx = call.request().context();
        CancellationToken cancel = call.cancellation();
        if (ctx.messages().size() > 1 && shouldCompact(ctx, window)) {
            call = call.compact(
                    new Compaction.Request(Compaction.Reason.THRESHOLD, false, cancel),
                    persisted -> buildCompaction(persisted, null, cancel, false));
        }
        try {
            return next.proceed(call);
        } catch (JiException error) {
            if (isContextOverflow(error) && call.request().context().messages().size() > 1) {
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
                Context.of(SUMMARY_SYSTEM, List.of(Message.user(prompt)), List.of()),
                ChatOptions.defaults(),
                tok,
                null);
        if (reply.isError() || reply.stopReason() == StopReason.LENGTH) {
            throw new JiException(
                    JiException.Code.SESSION,
                    "Compaction summarizer failed: "
                            + (reply.errorMessage() == null ? reply.stopReason() : reply.errorMessage()));
        }
        String summary = reply.text().trim();
        if (summary.isEmpty()) {
            throw new JiException(JiException.Code.SESSION, "Compaction summarizer returned an empty summary");
        }
        return new Compaction(summary, split, estimateTokens(messages), reply.usage(), null);
    }

    private static boolean isContextOverflow(JiException error) {
        if (!error.is(JiException.Code.PROVIDER) || error.getMessage() == null) return false;
        String msg = error.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("context_length")
                || msg.contains("context length")
                || msg.contains("context_window")
                || msg.contains("context window")
                || msg.contains("maximum context")
                || msg.contains("prompt is too long")
                || msg.contains("input is too long")
                || msg.contains("too many tokens")
                || msg.contains("token limit")
                || msg.contains("maximum number of tokens")
                || msg.contains("request too large");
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
            case Message.System s -> (s.text().length() + 3) / 4 + 4;
            case Message.User u -> estimateBlocks(u.content()) + 4;
            case Message.Assistant a -> estimateBlocks(a.content()) + 4;
            case Message.ToolResult tr -> estimateBlocks(tr.content()) + 8;
        };
    }

    private static int estimateBlocks(List<Content> blocks) {
        int chars = 0, extra = 0;
        for (Content b : blocks) {
            switch (b) {
                case Content.Text t -> chars += t.text().length();
                case Content.Thinking th -> chars += th.thinking().length();
                case Content.ToolCall tc ->
                    chars +=
                            tc.name().length() + JsonCodec.write(tc.arguments()).length();
                case Content.Image ignored -> extra += 1_000;
            }
        }
        return (chars + 3) / 4 + extra;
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
                case Message.User u -> appendCapped(sb, "USER: ", u.text());
                case Message.Assistant a -> {
                    if (!a.text().isEmpty()) appendCapped(sb, "ASSISTANT: ", a.text());
                    for (Content.ToolCall tc : a.toolCalls()) {
                        appendCapped(sb, "TOOL_CALL " + tc.name() + " ", JsonCodec.write(tc.arguments()));
                    }
                }
                case Message.ToolResult tr -> appendCapped(sb, "TOOL_RESULT " + tr.toolName() + ": ", tr.text());
            }
        }
        if (customInstructions != null && !customInstructions.isBlank()) {
            sb.append("\nAdditional instructions: ").append(customInstructions);
        }
        return sb.toString();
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
