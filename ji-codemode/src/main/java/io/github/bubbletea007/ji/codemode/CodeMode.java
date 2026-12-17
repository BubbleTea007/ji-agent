package io.github.bubbletea007.ji.codemode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * KV-cache-stable programmatic tool calling {@link AgentPlugin}.
 *
 * <p>Registers wrapped tools as {@link AgentTool.Exposure#DEFERRED} and exposes a single
 * {@code codemode} tool backed by an isolated {@link CodeSandbox}. Scripts execute ES2024 code with
 * concurrent {@code Promise.all} tool dispatch through {@link AgentTool.Context#callTool}, preserving
 * every {@code AgentInterceptor}, {@code Approval}, {@code CancellationToken}, and usage guardrail
 * while keeping intermediate tool results out of the LLM context window.
 */
public final class CodeMode implements AgentPlugin, AutoCloseable {
    public static final String TOOL_NAME = "codemode";
    public static final int DEFAULT_INLINE_DECLARATION_LIMIT = 20;

    /** Per-run JSON store backing {@code store(key, value)} / {@code load(key)} across turns. */
    public static final RunContext.Key<Map<String, Object>> STORE_KEY = RunContext.Key.of("ji.codemode.store");

    private static final Schema CODEMODE_SCHEMA = Schema.object()
            .required(
                    "code",
                    Schema.string(
                            "Async JavaScript body with top-level await and return. Call tools via `await tools.<name>(args)`."))
            .build();

    private final List<AgentTool<?>> deferredTools;
    private final CodeSandbox sandbox;
    private final boolean ownsSandbox;
    private final int inlineDeclarationLimit;
    private final boolean enableStore;

    private CodeMode(
            List<AgentTool<?>> tools,
            CodeSandbox sandbox,
            boolean ownsSandbox,
            int inlineDeclarationLimit,
            boolean enableStore) {
        Map<String, AgentTool<?>> dedup = new LinkedHashMap<>();
        for (AgentTool<?> tool : tools) {
            if (tool != null && !TOOL_NAME.equals(tool.name())) {
                dedup.put(tool.name(), tool.withExposure(AgentTool.Exposure.DEFERRED));
            }
        }
        this.deferredTools = List.copyOf(dedup.values());
        this.sandbox = sandbox != null ? sandbox : CodeSandbox.create();
        this.ownsSandbox = sandbox == null || ownsSandbox;
        this.inlineDeclarationLimit = inlineDeclarationLimit;
        this.enableStore = enableStore;
    }

    public static CodeMode of(AgentTool<?>... tools) {
        return builder().tools(tools).build();
    }

    public static CodeMode of(Collection<? extends AgentTool<?>> tools) {
        return builder().tools(tools).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Returns the deferred tools managed by this plugin. */
    public List<AgentTool<?>> tools() {
        return deferredTools;
    }

    /** Renders the system prompt instructions and TypeScript tool declarations for {@code codemode}. */
    public String renderSystemPromptSection() {
        if (deferredTools.isEmpty()) return "";
        List<CodeSandbox.ToolSpec> specs = deferredTools.stream()
                .map(t -> new CodeSandbox.ToolSpec(t.name(), t.description(), t.parameters(), (a, c) -> ""))
                .toList();
        StringBuilder sb = new StringBuilder();
        sb.append("# Code Mode\n")
                .append("Use the `")
                .append(TOOL_NAME)
                .append("` tool to run async JavaScript that orchestrates tools, loops, filters, and `Promise.all` ")
                .append("without flooding context with intermediate results.\n")
                .append(
                        "Inside a script: call `await tools.<name>(args)`, inspect `ALL_TOOLS`, look up any signature via ")
                .append("`api(name)`, emit output with `text(value)` / `console.log(...)` / `image(block)`, ");
        if (enableStore) {
            sb.append("persist JSON across turns with `store(key, value)` / `load(key)`, ");
        }
        sb.append("and return a final value or call `exit()`.\n\n");

        if (specs.size() <= inlineDeclarationLimit) {
            sb.append("```ts\n")
                    .append(SchemaToTypeScript.renderDeclarations(specs, SchemaToTypeScript.DEFAULT_MAX_SCHEMA_CHARS))
                    .append("\n```");
        } else {
            sb.append("Available tools (")
                    .append(specs.size())
                    .append(" total — call `api(name)` in code for exact parameter types):\n");
            for (CodeSandbox.ToolSpec s : specs) {
                sb.append("- `")
                        .append(SchemaToTypeScript.toJsIdentifier(s.name()))
                        .append('`');
                if (!s.description().isEmpty()) sb.append(": ").append(s.description());
                sb.append('\n');
            }
        }
        return sb.toString().trim();
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        if (deferredTools.isEmpty()) return;
        builder.tools(deferredTools);
        builder.tool(codeModeTool());
        builder.appendSystemPrompt(renderSystemPromptSection());
    }

    @Override
    public void close() {
        if (ownsSandbox) sandbox.close();
    }

    private AgentTool<Map<String, Object>> codeModeTool() {
        return AgentTool.ofMap(
                TOOL_NAME,
                "Execute sandboxed async JavaScript with access to `tools.*`, `ALL_TOOLS`, `api()`, `text()`, `image()`, `store()`/`load()`, and `exit()`.",
                CODEMODE_SCHEMA,
                true,
                (args, ctx) -> {
                    ctx.cancellation().throwIfCancelled();
                    String code = args.get("code") instanceof String s ? s : "";
                    if (code.isBlank()) {
                        return ToolResult.error("CodeMode requires a non-blank JavaScript `code` string.");
                    }
                    Map<String, Object> runStore = enableStore
                            ? ctx.runContext().computeIfAbsent(STORE_KEY, ConcurrentHashMap::new)
                            : Map.of();
                    Map<String, Object> snapshot;
                    synchronized (runStore) {
                        snapshot = runStore.isEmpty() ? Map.of() : new LinkedHashMap<>(runStore);
                    }

                    List<CodeSandbox.ToolSpec> specs = new ArrayList<>(deferredTools.size());
                    for (AgentTool<?> tool : deferredTools) {
                        specs.add(new CodeSandbox.ToolSpec(
                                tool.name(),
                                tool.description(),
                                tool.parameters(),
                                (toolArgs, toolCancel) -> invokeNestedTool(tool.name(), toolArgs, ctx, toolCancel)));
                    }

                    CodeSandbox.Result result = sandbox.execute(code, specs, snapshot, ctx.cancellation());
                    if (!result.ok()) {
                        if (result.error() != null && result.error().kind() == CodeSandbox.ErrorInfo.Kind.ABORTED) {
                            throw new JiException(
                                    JiException.Code.ABORTED, result.error().message());
                        }
                        return formatErrorResult(result);
                    }
                    if (enableStore && !result.storeDelta().isEmpty()) {
                        synchronized (runStore) {
                            result.storeDelta().applyTo(runStore);
                        }
                    }
                    return formatSuccessResult(result);
                });
    }

    private static Object invokeNestedTool(
            String toolName,
            Map<String, Object> toolArgs,
            AgentTool.Context ctx,
            io.github.bubbletea007.ji.ai.CancellationToken cancel) {
        cancel.throwIfCancelled();
        ToolResult res = ctx.callTool(toolName, toolArgs);
        if (!(res.effect() instanceof ToolResult.Effect.None)) {
            String effectName = res.effect().getClass().getSimpleName();
            throw new IllegalStateException(
                    "Tool '" + toolName + "' requested control-plane effect '" + effectName
                            + "', which is not supported inside codemode. Expose tools requiring durable suspend or handoff directly.");
        }
        if (res.isError()) {
            throw new IllegalStateException(res.text().isBlank() ? "Tool '" + toolName + "' failed." : res.text());
        }
        List<Map<String, Object>> images = new ArrayList<>();
        for (Content block : res.content()) {
            if (block instanceof Content.Image img) {
                images.add(JsonCodec.obj("type", "image", "data", img.data(), "mimeType", img.mimeType()));
            }
        }
        if (images.isEmpty()) {
            return res.text();
        }
        if (res.text().isBlank() && images.size() == 1) {
            return images.getFirst();
        }
        return JsonCodec.obj("text", res.text(), "images", images);
    }

    private static ToolResult formatSuccessResult(CodeSandbox.Result result) {
        List<Content> blocks = new ArrayList<>();
        StringBuilder textBuf = new StringBuilder();
        for (CodeSandbox.OutputItem item : result.outputs()) {
            switch (item) {
                case CodeSandbox.OutputItem.Text t -> {
                    if (!textBuf.isEmpty()) textBuf.append('\n');
                    textBuf.append(t.text());
                }
                case CodeSandbox.OutputItem.Image img -> {
                    flushText(textBuf, blocks);
                    blocks.add(Content.image(img.data(), img.mimeType()));
                }
            }
        }
        if (result.returnValue() != null) {
            String retText = result.returnValue() instanceof String s ? s : JsonCodec.write(result.returnValue());
            if (!textBuf.isEmpty()) textBuf.append('\n');
            textBuf.append(retText);
        }
        flushText(textBuf, blocks);
        if (blocks.isEmpty()) {
            blocks.add(Content.text("(no output)"));
        }
        return new ToolResult(blocks, false, new ToolResult.Effect.None(), null, result);
    }

    private static ToolResult formatErrorResult(CodeSandbox.Result result) {
        CodeSandbox.ErrorInfo err = result.error();
        StringBuilder sb = new StringBuilder();
        sb.append("CodeMode ")
                .append(err != null ? err.kind() : "ERROR")
                .append(": ")
                .append(err != null && !err.message().isBlank() ? err.message() : "Execution failed");
        if (err != null && !err.stack().isBlank() && !err.stack().equals(err.message())) {
            sb.append('\n').append(err.stack());
        }
        StringBuilder partial = new StringBuilder();
        for (CodeSandbox.OutputItem item : result.outputs()) {
            if (item instanceof CodeSandbox.OutputItem.Text t) {
                if (!partial.isEmpty()) partial.append('\n');
                partial.append(t.text());
            }
        }
        if (!partial.isEmpty()) {
            sb.append("\n\nPartial output before error:\n").append(partial);
        }
        return ToolResult.error(sb.toString()).withDetails(result);
    }

    private static void flushText(StringBuilder buf, List<Content> out) {
        if (!buf.isEmpty()) {
            out.add(Content.text(buf.toString()));
            buf.setLength(0);
        }
    }

    public static final class Builder {
        private final List<AgentTool<?>> tools = new ArrayList<>();
        private CodeSandbox sandbox;
        private CodeSandbox.Limits limits;
        private int inlineDeclarationLimit = DEFAULT_INLINE_DECLARATION_LIMIT;
        private boolean enableStore = true;

        private Builder() {}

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

        /** Uses a caller-managed {@link CodeSandbox} (caller retains responsibility for closing it). */
        public Builder sandbox(CodeSandbox customSandbox) {
            this.sandbox = Objects.requireNonNull(customSandbox, "sandbox");
            return this;
        }

        public Builder limits(CodeSandbox.Limits customLimits) {
            this.limits = Objects.requireNonNull(customLimits, "limits");
            return this;
        }

        public Builder inlineDeclarationLimit(int limit) {
            if (limit < 0) throw new IllegalArgumentException("inlineDeclarationLimit must be >= 0");
            this.inlineDeclarationLimit = limit;
            return this;
        }

        public Builder enableStore(boolean enabled) {
            this.enableStore = enabled;
            return this;
        }

        public CodeMode build() {
            boolean owns = sandbox == null;
            CodeSandbox effective = sandbox != null
                    ? sandbox
                    : (limits != null ? CodeSandbox.builder().limits(limits).build() : CodeSandbox.create());
            return new CodeMode(tools, effective, owns, inlineDeclarationLimit, enableStore);
        }
    }
}
