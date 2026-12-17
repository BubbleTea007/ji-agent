package io.github.bubbletea007.ji.middleware;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * KV-cache-stable progressive skill discovery and activation {@link AgentPlugin}.
 *
 * <p>Implements the 3-tier {@code agentskills.io} progressive disclosure model strictly on
 * {@code ji.core}'s public API (zero filesystem dependencies, zero core backdoors):
 * <ul>
 *   <li><b>Tier 1 (Catalog):</b> injects compact {@code <available_skills>} XML metadata into the
 *       static system prompt, or switches to zero-dependency BM25 {@code search_skills} when
 *       {@code searchThreshold} is exceeded.
 *   <li><b>Tier 2 (Activation):</b> exposes a read-only {@code activate_skill} tool that loads full
 *       Markdown instructions on demand without mutating the system prompt prefix.
 *   <li><b>Tier 3 (Resources):</b> conditionally exposes a read-only {@code read_skill_resource}
 *       tool when bundled supporting files exist.
 * </ul>
 */
public final class Skills implements AgentPlugin {
    public static final long DEFAULT_MAX_RESOURCE_BYTES = 256 * 1024;
    public static final int DEFAULT_SEARCH_LIMIT = 5;
    public static final String ACTIVATE_TOOL_NAME = "activate_skill";
    public static final String READ_RESOURCE_TOOL_NAME = "read_skill_resource";
    public static final String SEARCH_TOOL_NAME = "search_skills";

    /** Per-run set of activated skill names stored in {@link RunContext} (zero {@link ThreadLocal}). */
    public static final RunContext.Key<Set<String>> ACTIVATED_KEY = RunContext.Key.of("ji.skills.activated");

    private static final String SLASH_PREFIX = "/skill:";

    private static final Schema ACTIVATE_SCHEMA = Schema.object()
            .required("name", Schema.string("Exact skill name from available_skills or search_skills."))
            .build();

    private static final Schema READ_RESOURCE_SCHEMA = Schema.object()
            .required("skill", Schema.string("Exact name of the skill owning the resource."))
            .required("path", Schema.string("Skill-relative POSIX path, e.g. references/guide.md."))
            .build();

    private static final Schema SEARCH_SCHEMA = Schema.object()
            .required("query", Schema.string("Keywords describing the task or capability needed."))
            .optional("limit", Schema.integer("Maximum number of matching skills to return (1..20, default 5)."))
            .build();

    /** Controls how discovered skills are exposed to the model. */
    public enum DisclosureMode {
        /** Injects L1 XML catalog and registers read-only {@code activate_skill} (plus conditional {@code read_skill_resource}). */
        TOOLS,
        /** Injects L1 XML catalog with {@code <location>} hints only; relies on an external file-reading tool. */
        PROMPT_ONLY
    }

    /** Policy applied when multiple sources or registrations provide the same skill name. */
    public enum CollisionPolicy {
        FIRST_WINS,
        LAST_WINS,
        FAIL_FAST
    }

    /** Pluggable retrieval backend for ranking model-visible skills against a natural-language query. */
    @FunctionalInterface
    public interface Retriever {
        List<Skill> search(String query, List<Skill> catalog, int limit);
    }

    private static final Skills EMPTY = new Skills(
            Map.of(),
            List.of(),
            DisclosureMode.TOOLS,
            false,
            DEFAULT_MAX_RESOURCE_BYTES,
            0,
            DEFAULT_SEARCH_LIMIT,
            null);

    private final Map<String, Skill> byName;
    private final List<Skill> all;
    private final List<Skill> modelVisible;
    private final List<Skill.Diagnostic> diagnostics;
    private final DisclosureMode disclosureMode;
    private final boolean slashCommands;
    private final long maxResourceBytes;
    private final int searchThreshold;
    private final int defaultSearchLimit;
    private final Retriever retriever;
    private final boolean anySupportsResources;

    private Skills(
            Map<String, Skill> orderedSkills,
            List<Skill.Diagnostic> diagnostics,
            DisclosureMode disclosureMode,
            boolean slashCommands,
            long maxResourceBytes,
            int searchThreshold,
            int defaultSearchLimit,
            Retriever customRetriever) {
        this.byName = Map.copyOf(orderedSkills);
        this.all = List.copyOf(orderedSkills.values());
        this.modelVisible =
                this.all.stream().filter(s -> !s.disableModelInvocation()).toList();
        this.diagnostics = List.copyOf(diagnostics);
        this.disclosureMode = disclosureMode;
        this.slashCommands = slashCommands;
        this.maxResourceBytes = maxResourceBytes;
        this.searchThreshold = searchThreshold;
        this.defaultSearchLimit = defaultSearchLimit;
        this.anySupportsResources = this.all.stream().anyMatch(Skill::supportsResources);
        if (customRetriever != null) {
            this.retriever = customRetriever;
        } else {
            Bm25Index<Skill> index = Bm25Index.of(this.modelVisible, Skill::name, Skill::description);
            this.retriever = (query, catalog, limit) -> index.search(query, limit);
        }
    }

    public static Skills empty() {
        return EMPTY;
    }

    public static Skills of(Skill... skills) {
        return builder().skills(skills).build();
    }

    public static Skills of(Collection<Skill> skills) {
        return builder().skills(skills).build();
    }

    public static Skills from(Skill.Source... sources) {
        Builder b = builder();
        if (sources != null) {
            for (Skill.Source source : sources) b.source(source);
        }
        return b.build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Returns all loaded skills in deterministic order, including {@code disableModelInvocation} skills. */
    public List<Skill> all() {
        return all;
    }

    /** Returns skills visible to automatic model selection ({@code disableModelInvocation == false}). */
    public List<Skill> modelVisible() {
        return modelVisible;
    }

    public Optional<Skill> find(String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        return Optional.ofNullable(byName.get(name.trim()));
    }

    public List<Skill.Diagnostic> diagnostics() {
        return diagnostics;
    }

    public DisclosureMode disclosureMode() {
        return disclosureMode;
    }

    public boolean slashCommandsEnabled() {
        return slashCommands;
    }

    public long maxResourceBytes() {
        return maxResourceBytes;
    }

    public int searchThreshold() {
        return searchThreshold;
    }

    /** Returns {@code true} when {@code search_skills} replaces inline catalog entries in the system prompt. */
    public boolean isSearchActive() {
        return disclosureMode == DisclosureMode.TOOLS && searchThreshold > 0 && modelVisible.size() > searchThreshold;
    }

    /** Searches model-visible skills using BM25 or the configured custom {@link Retriever}. */
    public List<Skill> search(String query, int limit) {
        int capped = Math.max(1, Math.min(20, limit <= 0 ? defaultSearchLimit : limit));
        if (query == null || query.isBlank() || modelVisible.isEmpty()) return List.of();
        List<Skill> hits = retriever.search(query, modelVisible, capped);
        if (hits == null || hits.isEmpty()) return List.of();
        return hits.size() <= capped ? List.copyOf(hits) : List.copyOf(hits.subList(0, capped));
    }

    /** Formats the Tier 1 skill catalog section appended to the system prompt (empty when no visible skills). */
    public String renderCatalog() {
        if (modelVisible.isEmpty()) return "";
        if (isSearchActive()) {
            return "Specialized skills ("
                    + modelVisible.size()
                    + " available) can be discovered via `"
                    + SEARCH_TOOL_NAME
                    + "` and loaded on demand via `"
                    + ACTIVATE_TOOL_NAME
                    + "`."
                    + (anySupportsResources
                            ? " Use `"
                                    + READ_RESOURCE_TOOL_NAME
                                    + "` to inspect bundled references or assets declared by an activated skill."
                            : "");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("The following skills provide specialized instructions for specific tasks.\n");
        if (disclosureMode == DisclosureMode.TOOLS) {
            sb.append("Call `")
                    .append(ACTIVATE_TOOL_NAME)
                    .append("` with the exact skill name when a task matches its description.");
            if (anySupportsResources) {
                sb.append(" Call `")
                        .append(READ_RESOURCE_TOOL_NAME)
                        .append("` to read bundled supporting files listed by an activated skill.");
            }
            sb.append('\n');
        } else {
            sb.append("Read the skill's file at `<location>` when a task matches its description. ")
                    .append("Resolve relative paths against the skill's directory.\n");
        }
        sb.append("\n<available_skills>\n");
        for (Skill skill : modelVisible) {
            sb.append("  <skill>\n");
            sb.append("    <name>")
                    .append(SkillFrontmatter.escapeXml(skill.name()))
                    .append("</name>\n");
            sb.append("    <description>")
                    .append(SkillFrontmatter.escapeXml(skill.description()))
                    .append("</description>\n");
            if (disclosureMode == DisclosureMode.PROMPT_ONLY
                    && !skill.location().isEmpty()) {
                sb.append("    <location>")
                        .append(SkillFrontmatter.escapeXml(skill.location()))
                        .append("</location>\n");
            }
            sb.append("  </skill>\n");
        }
        sb.append("</available_skills>");
        return sb.toString();
    }

    /**
     * Expands an explicit {@code /skill:<name> [args]} command into a prompt carrying the full
     * {@code <skill_content>} block, including skills marked {@code disable-model-invocation: true}.
     */
    public Optional<String> expandCommand(String userInput) {
        return expandCommandInternal(userInput, CancellationToken.none()).map(ExpandedCommand::prompt);
    }

    /** Builds an explicit user message pre-activating {@code skillName} alongside {@code userRequest}. */
    public Message invokeMessage(String skillName, String userRequest) {
        Skill skill = find(skillName)
                .orElseThrow(() -> new JiException(JiException.Code.INVALID_CONFIG, "Unknown skill: " + skillName));
        String rendered = formatSkillActivation(skill, CancellationToken.none());
        if (userRequest == null || userRequest.isBlank()) {
            return Message.user(rendered);
        }
        return Message.user(rendered + "\n\n" + userRequest.trim());
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        if (all.isEmpty()) return;
        if (slashCommands) {
            builder.interceptor(slashCommandInterceptor());
        }
        if (disclosureMode == DisclosureMode.TOOLS) {
            if (!modelVisible.isEmpty()) {
                builder.tool(activateSkillTool());
                if (isSearchActive()) {
                    builder.tool(searchSkillsTool());
                }
            }
            if (anySupportsResources && (!modelVisible.isEmpty() || slashCommands)) {
                builder.tool(readSkillResourceTool());
            }
        }
        String catalog = renderCatalog();
        if (!catalog.isEmpty()) {
            builder.appendSystemPrompt(catalog);
        }
    }

    private record ExpandedCommand(Skill skill, String prompt) {}

    private Optional<ExpandedCommand> expandCommandInternal(String userInput, CancellationToken cancel) {
        if (userInput == null) return Optional.empty();
        String trimmed = userInput.trim();
        if (!trimmed.startsWith(SLASH_PREFIX)) return Optional.empty();
        String rest = trimmed.substring(SLASH_PREFIX.length());
        int split = -1;
        for (int i = 0; i < rest.length(); i++) {
            if (Character.isWhitespace(rest.charAt(i))) {
                split = i;
                break;
            }
        }
        String skillName = split < 0 ? rest : rest.substring(0, split);
        String args = split < 0 ? "" : rest.substring(split).trim();
        Skill skill = byName.get(skillName);
        if (skill == null) return Optional.empty();
        String rendered = formatSkillActivation(skill, cancel);
        String combined = args.isEmpty() ? rendered : rendered + "\n\n" + args;
        return Optional.of(new ExpandedCommand(skill, combined));
    }

    private AgentInterceptor slashCommandInterceptor() {
        return AgentInterceptor.beforeRun(call -> {
            List<Message> inputs = call.inputMessages();
            if (inputs.isEmpty()) return call;
            int lastUserIdx = -1;
            for (int i = inputs.size() - 1; i >= 0; i--) {
                if (inputs.get(i) instanceof Message.User) {
                    lastUserIdx = i;
                    break;
                }
            }
            if (lastUserIdx < 0) return call;
            Message.User user = (Message.User) inputs.get(lastUserIdx);
            Optional<ExpandedCommand> expanded = expandCommandInternal(user.text(), call.cancellation());
            if (expanded.isEmpty()) return call;

            ExpandedCommand cmd = expanded.get();
            call.context()
                    .computeIfAbsent(ACTIVATED_KEY, ConcurrentHashMap::newKeySet)
                    .add(cmd.skill().name());

            List<Content> rewrittenContent = new ArrayList<>(user.content().size());
            boolean replacedFirstText = false;
            for (Content block : user.content()) {
                if (block instanceof Content.Text && !replacedFirstText) {
                    rewrittenContent.add(Content.text(cmd.prompt()));
                    replacedFirstText = true;
                } else if (!(block instanceof Content.Text)) {
                    rewrittenContent.add(block);
                }
            }
            if (!replacedFirstText) rewrittenContent.add(Content.text(cmd.prompt()));

            List<Message> updated = new ArrayList<>(inputs);
            updated.set(lastUserIdx, user.withContent(rewrittenContent));
            return call.withInputMessages(updated);
        });
    }

    private AgentTool<Map<String, Object>> activateSkillTool() {
        return AgentTool.ofMap(
                        ACTIVATE_TOOL_NAME,
                        "Load the full Markdown instructions and bundled resource list of a skill by exact name.",
                        ACTIVATE_SCHEMA,
                        true,
                        (args, ctx) -> {
                            ctx.cancellation().throwIfCancelled();
                            String name = args.get("name") instanceof String s ? s.trim() : "";
                            if (name.isEmpty()) {
                                return ToolResult.error("Skill name is required.");
                            }
                            Skill skill = byName.get(name);
                            if (skill == null || skill.disableModelInvocation()) {
                                return ToolResult.error(unknownSkillMessage(name));
                            }
                            String rendered = formatSkillActivation(skill, ctx.cancellation());
                            ctx.runContext()
                                    .computeIfAbsent(ACTIVATED_KEY, ConcurrentHashMap::newKeySet)
                                    .add(skill.name());
                            return ToolResult.text(rendered);
                        })
                .readOnly();
    }

    private AgentTool<Map<String, Object>> readSkillResourceTool() {
        return AgentTool.ofMap(
                        READ_RESOURCE_TOOL_NAME,
                        "Read a bundled text resource (e.g. references/guide.md or assets/template.json) belonging to a skill.",
                        READ_RESOURCE_SCHEMA,
                        true,
                        (args, ctx) -> {
                            ctx.cancellation().throwIfCancelled();
                            String skillName = args.get("skill") instanceof String s ? s.trim() : "";
                            String rawPath = args.get("path") instanceof String s ? s.trim() : "";
                            if (skillName.isEmpty()) return ToolResult.error("Skill name is required.");
                            if (rawPath.isEmpty()) return ToolResult.error("Resource path is required.");
                            Skill skill = byName.get(skillName);
                            Set<String> activated = ctx.runContext().get(ACTIVATED_KEY);
                            boolean explicitlyActivated = activated != null && activated.contains(skillName);
                            if (skill == null || (skill.disableModelInvocation() && !explicitlyActivated)) {
                                return ToolResult.error(unknownSkillMessage(skillName));
                            }
                            String normalized;
                            try {
                                normalized = Skill.normalizeResourcePath(rawPath);
                            } catch (IllegalArgumentException e) {
                                return ToolResult.error(e.getMessage());
                            }
                            Optional<String> content =
                                    skill.readResource(normalized, maxResourceBytes, ctx.cancellation());
                            return content.map(ToolResult::text)
                                    .orElseGet(() -> ToolResult.error("Resource '" + normalized
                                            + "' was not found in skill '" + skill.name() + "'."));
                        })
                .readOnly();
    }

    private AgentTool<Map<String, Object>> searchSkillsTool() {
        return AgentTool.ofMap(
                        SEARCH_TOOL_NAME,
                        "Search available skills by keyword and return matching names and descriptions for activate_skill.",
                        SEARCH_SCHEMA,
                        true,
                        (args, ctx) -> {
                            ctx.cancellation().throwIfCancelled();
                            String query = args.get("query") instanceof String s ? s : "";
                            int limit = args.get("limit") instanceof Number n ? n.intValue() : defaultSearchLimit;
                            List<Skill> matches = search(query, limit);
                            if (matches.isEmpty()) {
                                return ToolResult.text("No matching skills found for query: " + query);
                            }
                            List<Map<String, Object>> payload = new ArrayList<>(matches.size());
                            for (Skill s : matches) {
                                payload.add(JsonCodec.obj("name", s.name(), "description", s.description()));
                            }
                            return ToolResult.text(JsonCodec.write(payload));
                        })
                .readOnly();
    }

    private String unknownSkillMessage(String requested) {
        if (isSearchActive()) {
            return "Unknown skill '" + requested + "'. Call `" + SEARCH_TOOL_NAME + "` to discover valid skill names.";
        }
        List<String> names = modelVisible.stream().map(Skill::name).toList();
        return "Unknown skill '" + requested + "'. Available skills: " + String.join(", ", names);
    }

    private static String formatSkillActivation(Skill skill, CancellationToken cancel) {
        String body = skill.loadBody(cancel);
        List<Skill.Resource> resources = skill.supportsResources() ? skill.listResources(cancel) : List.of();
        StringBuilder sb = new StringBuilder();
        sb.append("<skill_content name=\"")
                .append(SkillFrontmatter.escapeXml(skill.name()))
                .append('"');
        if (!skill.baseDir().isEmpty()) {
            sb.append(" base_dir=\"")
                    .append(SkillFrontmatter.escapeXml(skill.baseDir()))
                    .append('"');
        }
        sb.append(">\n");
        if (!body.isBlank()) {
            sb.append(body.trim()).append('\n');
        }
        if (!resources.isEmpty()) {
            sb.append("\n<skill_resources>\n");
            for (Skill.Resource r : resources) {
                sb.append("  <file>")
                        .append(SkillFrontmatter.escapeXml(r.path()))
                        .append("</file>\n");
            }
            sb.append("</skill_resources>\n");
        }
        sb.append("</skill_content>");
        return sb.toString();
    }

    @Override
    public String toString() {
        return "Skills[count=" + all.size() + ", modelVisible=" + modelVisible.size() + ", disclosure=" + disclosureMode
                + ", searchActive=" + isSearchActive() + "]";
    }

    public static final class Builder {
        private final List<Skill.Source> sources = new ArrayList<>();
        private DisclosureMode disclosureMode = DisclosureMode.TOOLS;
        private CollisionPolicy collisionPolicy = CollisionPolicy.FIRST_WINS;
        private boolean strictValidation;
        private boolean slashCommands;
        private long maxResourceBytes = DEFAULT_MAX_RESOURCE_BYTES;
        private int searchThreshold;
        private int defaultSearchLimit = DEFAULT_SEARCH_LIMIT;
        private Retriever retriever;
        private Consumer<Skill.Diagnostic> diagnosticListener;

        private Builder() {}

        public Builder skill(Skill skill) {
            if (skill != null) {
                sources.add(() -> new Skill.LoadResult(
                        List.of(skill), SkillFrontmatter.validateMetadata(skill.metadata(), null)));
            }
            return this;
        }

        public Builder skills(Skill... extra) {
            if (extra != null) {
                for (Skill s : extra) skill(s);
            }
            return this;
        }

        public Builder skills(Collection<Skill> extra) {
            if (extra != null) extra.forEach(this::skill);
            return this;
        }

        public Builder source(Skill.Source source) {
            if (source != null) sources.add(source);
            return this;
        }

        public Builder sources(Collection<? extends Skill.Source> extra) {
            if (extra != null) extra.forEach(this::source);
            return this;
        }

        public Builder disclosure(DisclosureMode mode) {
            this.disclosureMode = Objects.requireNonNull(mode, "mode");
            return this;
        }

        public Builder collisionPolicy(CollisionPolicy policy) {
            this.collisionPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /** When {@code true}, any discovery, validation, or collision diagnostic fails fast with {@link JiException.Code#INVALID_CONFIG}. */
        public Builder strictValidation(boolean strict) {
            this.strictValidation = strict;
            return this;
        }

        public Builder slashCommands(boolean enabled) {
            this.slashCommands = enabled;
            return this;
        }

        public Builder enableSlashCommands() {
            return slashCommands(true);
        }

        public Builder maxResourceBytes(long bytes) {
            if (bytes < 1024) throw new IllegalArgumentException("maxResourceBytes must be >= 1024");
            this.maxResourceBytes = bytes;
            return this;
        }

        /**
         * Enables BM25 {@code search_skills} progressive discovery when the number of model-visible
         * skills exceeds {@code threshold} ({@code 0} disables search and lists all skills inline).
         */
        public Builder searchThreshold(int threshold) {
            if (threshold < 0) throw new IllegalArgumentException("searchThreshold must be >= 0");
            this.searchThreshold = threshold;
            return this;
        }

        public Builder defaultSearchLimit(int limit) {
            if (limit < 1 || limit > 20) throw new IllegalArgumentException("defaultSearchLimit must be in 1..20");
            this.defaultSearchLimit = limit;
            return this;
        }

        public Builder retriever(Retriever retriever) {
            this.retriever = retriever;
            return this;
        }

        public Builder onDiagnostic(Consumer<Skill.Diagnostic> listener) {
            this.diagnosticListener = listener;
            return this;
        }

        public Skills build() {
            Map<String, Skill> merged = new LinkedHashMap<>();
            List<Skill.Diagnostic> diagnostics = new ArrayList<>();
            for (Skill.Source source : sources) {
                Skill.LoadResult result;
                try {
                    result = source.load();
                } catch (JiException e) {
                    if (e.code() == JiException.Code.INVALID_CONFIG) throw e;
                    diagnostics.add(new Skill.Diagnostic(
                            Skill.Diagnostic.Severity.ERROR,
                            Skill.Diagnostic.Kind.IO,
                            "",
                            source.toString(),
                            e.getMessage() != null
                                    ? e.getMessage()
                                    : e.getClass().getSimpleName()));
                    continue;
                } catch (RuntimeException e) {
                    diagnostics.add(new Skill.Diagnostic(
                            Skill.Diagnostic.Severity.ERROR,
                            Skill.Diagnostic.Kind.IO,
                            "",
                            source.toString(),
                            e.getMessage() != null
                                    ? e.getMessage()
                                    : e.getClass().getSimpleName()));
                    continue;
                }
                if (result == null) continue;
                diagnostics.addAll(result.diagnostics());
                for (Skill skill : result.skills()) {
                    if (skill == null) continue;
                    Skill existing = merged.get(skill.name());
                    if (existing != null) {
                        String winnerLoc = existing.location().isEmpty() ? "<inline>" : existing.location();
                        String loserLoc = skill.location().isEmpty() ? "<inline>" : skill.location();
                        switch (collisionPolicy) {
                            case FIRST_WINS ->
                                diagnostics.add(new Skill.Diagnostic(
                                        Skill.Diagnostic.Severity.WARNING,
                                        Skill.Diagnostic.Kind.COLLISION,
                                        skill.name(),
                                        loserLoc,
                                        "Duplicate skill '" + skill.name() + "' ignored; keeping first from "
                                                + winnerLoc));
                            case LAST_WINS -> {
                                merged.put(skill.name(), skill);
                                diagnostics.add(new Skill.Diagnostic(
                                        Skill.Diagnostic.Severity.WARNING,
                                        Skill.Diagnostic.Kind.COLLISION,
                                        skill.name(),
                                        winnerLoc,
                                        "Duplicate skill '" + skill.name() + "' overridden by " + loserLoc));
                            }
                            case FAIL_FAST ->
                                diagnostics.add(new Skill.Diagnostic(
                                        Skill.Diagnostic.Severity.ERROR,
                                        Skill.Diagnostic.Kind.COLLISION,
                                        skill.name(),
                                        loserLoc,
                                        "Duplicate skill '" + skill.name() + "' conflicts with " + winnerLoc));
                        }
                    } else {
                        merged.put(skill.name(), skill);
                    }
                }
            }
            if (diagnosticListener != null) {
                for (Skill.Diagnostic d : diagnostics) {
                    try {
                        diagnosticListener.accept(d);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            if (collisionPolicy == CollisionPolicy.FAIL_FAST) {
                for (Skill.Diagnostic d : diagnostics) {
                    if (d.kind() == Skill.Diagnostic.Kind.COLLISION) {
                        throw new JiException(JiException.Code.INVALID_CONFIG, d.message());
                    }
                }
            }
            if (strictValidation && !diagnostics.isEmpty()) {
                Skill.Diagnostic first = diagnostics.getFirst();
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Strict skill validation failed (" + diagnostics.size() + " issue(s)); first: ["
                                + first.source() + "] " + first.message());
            }
            return new Skills(
                    merged,
                    diagnostics,
                    disclosureMode,
                    slashCommands,
                    maxResourceBytes,
                    searchThreshold,
                    defaultSearchLimit,
                    retriever);
        }
    }
}
