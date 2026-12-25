package io.github.bubbletea007.ji.skills;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillsTest {

    @Test
    void parsesFullAgentSkillsFrontmatterIncludingBlockScalarsMapsAndLists() {
        String raw = "\uFEFF---\r\n"
                + "name: pdf-processing\r\n"
                + "description: >-\r\n"
                + "  Extract text, inspect forms,\r\n"
                + "  and merge PDF files.\r\n"
                + "license: MIT # trailing comment\r\n"
                + "compatibility: Requires python3 and PyPDF2\r\n"
                + "disable-model-invocation: false\r\n"
                + "allowed-tools:\r\n"
                + "  - read\r\n"
                + "  - grep\r\n"
                + "metadata:\r\n"
                + "  author: data-eng\r\n"
                + "  version: \"1.2\"\r\n"
                + "---\r\n"
                + "# PDF Instructions\r\n"
                + "Use scripts/extract.sh.\r\n";

        Skill.ParseResult result = SkillFrontmatter.parse(
                raw,
                "pdf-processing",
                "pdf-processing",
                ".agents/skills/pdf-processing/SKILL.md",
                ".agents/skills/pdf-processing",
                null);

        assertThat(result.diagnostics()).isEmpty();
        assertThat(result.skill()).isPresent();
        Skill skill = result.skill().orElseThrow();
        assertThat(skill.name()).isEqualTo("pdf-processing");
        assertThat(skill.description()).isEqualTo("Extract text, inspect forms, and merge PDF files.");
        assertThat(skill.metadata().license()).isEqualTo("MIT");
        assertThat(skill.metadata().compatibility()).isEqualTo("Requires python3 and PyPDF2");
        assertThat(skill.metadata().allowedTools()).containsExactly("read", "grep");
        assertThat(skill.metadata().properties())
                .containsEntry("author", "data-eng")
                .containsEntry("version", "1.2");
        assertThat(skill.metadata().disableModelInvocation()).isFalse();
        assertThat(skill.loadBody()).isEqualTo("# PDF Instructions\nUse scripts/extract.sh.");
    }

    @Test
    void handlesLiteralBlockScalarsFlowSyntaxAndValidationDiagnostics() {
        String literal = """
                ---
                name: Bad--Name-
                description: |
                  Line one
                  Line two
                allowed-tools: [read, "bash"]
                metadata: {team: core, tier: "1"}
                compatibility: %s
                ---
                Body text
                """.formatted("x".repeat(510));

        Skill.ParseResult parsed =
                SkillFrontmatter.parse(literal, "fallback", "expected-dir", "test/SKILL.md", "", null);
        assertThat(parsed.skill()).isPresent();
        Skill s = parsed.skill().orElseThrow();
        assertThat(s.description()).isEqualTo("Line one\nLine two");
        assertThat(s.metadata().allowedTools()).containsExactly("read", "bash");
        assertThat(s.metadata().properties()).containsEntry("team", "core").containsEntry("tier", "1");
        assertThat(parsed.diagnostics())
                .extracting(Skill.Diagnostic::message)
                .anyMatch(m -> m.contains("invalid characters"))
                .anyMatch(m -> m.contains("start or end with a hyphen"))
                .anyMatch(m -> m.contains("consecutive hyphens"))
                .anyMatch(m -> m.contains("does not match parent directory"))
                .anyMatch(m -> m.contains("compatibility exceeds 500"));

        // Missing description skips loading and emits ERROR diagnostic
        Skill.ParseResult noDesc = Skill.parse("---\nname: review\n---\nBody");
        assertThat(noDesc.skill()).isEmpty();
        assertThat(noDesc.diagnostics()).anyMatch(d -> d.error() && d.message().contains("description is required"));

        // Unclosed frontmatter emits parse error
        Skill.ParseResult unclosed = Skill.parse("---\nname: broken\ndescription: hi\n");
        assertThat(unclosed.skill()).isEmpty();
        assertThat(unclosed.diagnostics())
                .anyMatch(d -> d.error() && d.message().contains("Unclosed YAML frontmatter"));

        // Escaped single-character quote parses cleanly; unterminated quote emits YAML error without crashing
        Skill.ParseResult validQuote = Skill.parse("---\nname: review\ndescription: \"\\\"\"\n---\nBody");
        assertThat(validQuote.skill()).isPresent();
        assertThat(validQuote.skill().orElseThrow().description()).isEqualTo("\"");

        Skill.ParseResult malformedQuote = Skill.parse("---\nname: review\ndescription: \"\n---\nBody");
        assertThat(malformedQuote.skill()).isEmpty();
        assertThat(malformedQuote.diagnostics())
                .anyMatch(d -> d.error() && d.message().contains("Invalid YAML frontmatter"));
    }

    @Test
    void progressiveDisclosureEndToEndActivatesReadsResourcesAndTracksRunContext() {
        Skill sql = Skill.builder("sql-review", "Review SQL migrations for locking and index safety.")
                .baseDir(".agents/skills/sql-review")
                .body("Check references/locks.md before approving ALTER TABLE statements.")
                .resource("references/locks.md", "Always use CREATE INDEX CONCURRENTLY on PostgreSQL.")
                .build();
        Skill secret = Skill.builder("release-ops", "Internal release checklist.")
                .disableModelInvocation(true)
                .body("Run release checklist.")
                .build();

        Skills skills = Skills.of(sql, secret);
        assertThat(skills.all()).hasSize(2);
        assertThat(skills.modelVisible()).extracting(Skill::name).containsExactly("sql-review");

        List<ChatModel.Request> requests = new ArrayList<>();
        ChatModel model = scriptedModel(
                requests,
                assistantMsg(
                        StopReason.TOOL_USE,
                        Content.toolCall("c1", Skills.ACTIVATE_TOOL_NAME, Map.of("name", "sql-review"))),
                assistantMsg(
                        StopReason.TOOL_USE,
                        Content.toolCall(
                                "c2",
                                Skills.READ_RESOURCE_TOOL_NAME,
                                Map.of("skill", "sql-review", "path", "references/locks.md"))),
                assistantMsg(StopReason.STOP, Content.text("Use CONCURRENTLY.")));

        AtomicReference<Set<String>> activatedInRun = new AtomicReference<>();
        Agent agent = Agent.builder(model)
                .systemPrompt("Base.")
                .plugin(skills)
                .interceptor(AgentInterceptor.afterRun((call, res) -> {
                    activatedInRun.set(call.context().get(Skills.ACTIVATED_KEY));
                    return res;
                }))
                .build();

        assertThat(agent.tools())
                .extracting(AgentTool::name)
                .containsExactlyInAnyOrder(Skills.ACTIVATE_TOOL_NAME, Skills.READ_RESOURCE_TOOL_NAME);
        assertThat(agent.tools()).allMatch(t -> t.metadata().annotations().readOnly());

        AgentResponse response = agent.run("Please review my migration.");
        assertThat(response.text()).isEqualTo("Use CONCURRENTLY.");
        assertThat(activatedInRun.get()).containsExactly("sql-review");

        // System prompt stays static across all turns (KV-cache stability) and hides disableModelInvocation skills
        String sys0 = requests.get(0).prompt().systemPrompt();
        assertThat(sys0)
                .contains("<available_skills>")
                .contains("<name>sql-review</name>")
                .doesNotContain("release-ops")
                .doesNotContain("CREATE INDEX CONCURRENTLY");
        assertThat(requests.get(1).prompt().systemPrompt()).isEqualTo(sys0);
        assertThat(requests.get(2).prompt().systemPrompt()).isEqualTo(sys0);

        // Activation tool result includes base_dir and resource listing
        List<Message.ToolResult> toolResults = response.newMessages().stream()
                .filter(Message.ToolResult.class::isInstance)
                .map(Message.ToolResult.class::cast)
                .toList();
        assertThat(toolResults).hasSize(2);
        assertThat(toolResults.get(0).text())
                .contains("<skill_content name=\"sql-review\" base_dir=\".agents/skills/sql-review\">")
                .contains("<file>references/locks.md</file>");
        assertThat(toolResults.get(1).text()).contains("CREATE INDEX CONCURRENTLY");
    }

    @Test
    void omitsReadResourceToolWhenNoSkillHasResourcesAndRejectsTraversal() {
        Skill simple = Skill.of("concise", "Write concise summaries.", "Keep answers under 3 bullets.");
        Agent simpleAgent = Agent.builder(scriptedModel(new ArrayList<>()))
                .plugin(Skills.of(simple))
                .build();
        assertThat(simpleAgent.tools()).extracting(AgentTool::name).containsExactly(Skills.ACTIVATE_TOOL_NAME);

        // Resource path traversal is rejected as a clean tool error
        Skill withRes = Skill.builder("docs", "Doc helper.")
                .body("Body")
                .resource("references/a.md", "ok")
                .build();
        List<ChatModel.Request> reqs = new ArrayList<>();
        ChatModel model = scriptedModel(
                reqs,
                assistantMsg(
                        StopReason.TOOL_USE,
                        Content.toolCall(
                                "c1",
                                Skills.READ_RESOURCE_TOOL_NAME,
                                Map.of("skill", "docs", "path", "../secret.txt"))),
                assistantMsg(StopReason.STOP, Content.text("blocked")));
        AgentResponse res =
                Agent.builder(model).plugin(Skills.of(withRes)).build().run("try");
        Message.ToolResult tr = res.newMessages().stream()
                .filter(Message.ToolResult.class::isInstance)
                .map(Message.ToolResult.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(tr.isError()).isTrue();
        assertThat(tr.text()).contains("Invalid relative resource path");

        // Binary resource detection rejects NUL bytes
        assertThatThrownBy(() -> Skill.decodeTextResource(new byte[] {'a', 0, 'b'}, "assets/img.bin"))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("binary");
    }

    @Test
    void supportsSlashCommandAndExplicitInvocationForDisableModelInvocationSkills() {
        Skill deploy = Skill.builder("deploy-prod", "Production deployment checklist.")
                .disableModelInvocation(true)
                .body("Read references/checklist.md first.")
                .resource("references/checklist.md", "Verify canary metrics before promoting.")
                .build();
        Skills skills = Skills.builder().skill(deploy).enableSlashCommands().build();

        assertThat(skills.renderCatalog()).isEmpty();
        assertThat(skills.expandCommand("/skill:deploy-prod roll out v2"))
                .isPresent()
                .get()
                .asString()
                .contains("<skill_content name=\"deploy-prod\">")
                .contains("roll out v2");
        assertThat(((Message.User) skills.invokeMessage("deploy-prod", "now")).text())
                .contains("Read references/checklist.md first.")
                .contains("now");

        // Slash-activated disable-model-invocation skill can still read its own bundled resources!
        List<ChatModel.Request> reqs = new ArrayList<>();
        ChatModel model = scriptedModel(
                reqs,
                assistantMsg(
                        StopReason.TOOL_USE,
                        Content.toolCall(
                                "c1",
                                Skills.READ_RESOURCE_TOOL_NAME,
                                Map.of("skill", "deploy-prod", "path", "references/checklist.md"))),
                assistantMsg(StopReason.STOP, Content.text("Canary verified.")));

        Agent agent = Agent.builder(model).plugin(skills).build();
        assertThat(agent.tools()).extracting(AgentTool::name).containsExactly(Skills.READ_RESOURCE_TOOL_NAME);

        AgentResponse response = agent.run("/skill:deploy-prod ship release 42");
        assertThat(response.text()).isEqualTo("Canary verified.");
        assertThat(((Message.User) reqs.get(0).prompt().messages().getFirst()).text())
                .contains("<skill_content name=\"deploy-prod\">")
                .contains("ship release 42");
    }

    @Test
    void bm25SearchModeActivatesAboveThresholdWithCamelCaseAndCjkSupport() {
        Skill s1 = Skill.of("order-refund", "处理订单退款与原路退回流程。", "Refund guide.");
        Skill s2 = Skill.of("k8s-debug", "Debug Kubernetes pods and CrashLoopBackOff issues.", "K8s guide.");
        Skill s3 = Skill.of("sql-tuning", "Optimize slow PostgreSQL queries.", "SQL guide.");

        Skills skills = Skills.builder().skills(s1, s2, s3).searchThreshold(2).build();

        assertThat(skills.isSearchActive()).isTrue();
        assertThat(skills.search("订单退款", 3)).extracting(Skill::name).containsExactly("order-refund");
        assertThat(skills.search("crash loop", 3)).extracting(Skill::name).containsExactly("k8s-debug");

        List<ChatModel.Request> reqs = new ArrayList<>();
        ChatModel model = scriptedModel(
                reqs,
                assistantMsg(
                        StopReason.TOOL_USE, Content.toolCall("c1", Skills.SEARCH_TOOL_NAME, Map.of("query", "订单退款"))),
                assistantMsg(
                        StopReason.TOOL_USE,
                        Content.toolCall("c2", Skills.ACTIVATE_TOOL_NAME, Map.of("name", "order-refund"))),
                assistantMsg(StopReason.STOP, Content.text("done")));

        Agent agent = Agent.builder(model).plugin(skills).build();
        assertThat(agent.tools())
                .extracting(AgentTool::name)
                .containsExactlyInAnyOrder(Skills.SEARCH_TOOL_NAME, Skills.ACTIVATE_TOOL_NAME);

        AgentResponse res = agent.run("怎么处理订单退款？");
        assertThat(res.text()).isEqualTo("done");
        assertThat(reqs.get(0).prompt().systemPrompt())
                .contains("search_skills")
                .doesNotContain("<available_skills>");
    }

    @Test
    void collisionPoliciesStrictValidationAndPromptOnlyModeWorkAsSpecified() {
        Skill first = Skill.builder("dup", "First version.")
                .location("a/SKILL.md")
                .body("v1")
                .build();
        Skill second = Skill.builder("dup", "Second version.")
                .location("b/SKILL.md")
                .body("v2")
                .build();

        Skills firstWins = Skills.builder().skill(first).skill(second).build();
        assertThat(firstWins.find("dup").orElseThrow().loadBody()).isEqualTo("v1");
        assertThat(firstWins.diagnostics()).hasSize(1);
        assertThat(firstWins.diagnostics().getFirst().error()).isFalse();
        assertThat(firstWins.diagnostics().getFirst().message()).contains("Duplicate skill");

        Skills lastWins = Skills.builder()
                .collisionPolicy(Skills.CollisionPolicy.LAST_WINS)
                .skill(first)
                .skill(second)
                .build();
        assertThat(lastWins.find("dup").orElseThrow().loadBody()).isEqualTo("v2");

        assertThatThrownBy(() -> Skills.builder()
                        .collisionPolicy(Skills.CollisionPolicy.FAIL_FAST)
                        .skill(first)
                        .skill(second)
                        .build())
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.INVALID_CONFIG);

        assertThatThrownBy(() -> Skills.builder()
                        .strictValidation(true)
                        .skill(Skill.of("Bad_Name", "desc", "body"))
                        .build())
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.INVALID_CONFIG);

        // PROMPT_ONLY registers zero tools and emits <location>
        Skills promptOnly = Skills.builder()
                .disclosure(Skills.DisclosureMode.PROMPT_ONLY)
                .skill(first)
                .build();
        Agent agent = Agent.builder(scriptedModel(new ArrayList<>()))
                .plugin(promptOnly)
                .build();
        assertThat(agent.tools()).isEmpty();
        assertThat(agent.systemPrompt()).contains("<location>a/SKILL.md</location>");

        // Empty Skills plugin is a complete no-op
        Agent emptyAgent = Agent.builder(scriptedModel(new ArrayList<>()))
                .plugin(Skills.empty())
                .build();
        assertThat(emptyAgent.tools()).isEmpty();
        assertThat(emptyAgent.systemPrompt()).isEmpty();
    }

    @Test
    void enforcesAaifFrontmatterKeysMissingNameDiagnosticAndUnicodeNames() {
        // 1. Unknown top-level frontmatter field warns in permissive mode and fails in strict mode
        Skill.ParseResult unknownField = SkillFrontmatter.parse(
                "---\nname: valid-skill\ndescription: desc\ncustom-key: oops\n---\nbody",
                "valid-skill",
                "valid-skill",
                "valid-skill/SKILL.md",
                "",
                null);
        assertThat(unknownField.skill()).isPresent();
        assertThat(unknownField.diagnostics())
                .extracting(Skill.Diagnostic::message)
                .anyMatch(m -> m.contains("Unknown top-level frontmatter field 'custom-key'"));
        assertThatThrownBy(() -> Skills.builder()
                        .strictValidation(true)
                        .source(() -> new Skill.LoadResult(
                                unknownField.skill().stream().toList(), unknownField.diagnostics()))
                        .build())
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.INVALID_CONFIG);

        // 2. Omitting name with directory fallback emits warning and fails in strict mode
        Skill.ParseResult missingName = SkillFrontmatter.parse(
                "---\ndescription: desc\n---\nbody", "dir-fallback", "dir-fallback", "dir-fallback/SKILL.md", "", null);
        assertThat(missingName.skill()).isPresent();
        assertThat(missingName.diagnostics())
                .extracting(Skill.Diagnostic::message)
                .anyMatch(m -> m.contains("name is required in YAML frontmatter"));
        assertThatThrownBy(() -> Skills.builder()
                        .strictValidation(true)
                        .source(() -> new Skill.LoadResult(
                                missingName.skill().stream().toList(), missingName.diagnostics()))
                        .build())
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.INVALID_CONFIG);

        // 3. Unicode lowercase alphanumeric names pass with zero diagnostics and NFKC directory match
        String nfcDir = "caf\u00E9-助手";
        String nfdName = "cafe\u0301-助手";
        Skill.ParseResult unicodeOk = SkillFrontmatter.parse(
                "---\nname: " + nfdName + "\ndescription: Unicode skill.\n---\nbody",
                nfcDir,
                nfcDir,
                nfcDir + "/SKILL.md",
                "",
                null);
        assertThat(unicodeOk.skill()).isPresent();
        assertThat(unicodeOk.diagnostics()).isEmpty();

        Skill.ParseResult cjkOk = SkillFrontmatter.parse(
                "---\nname: 订单-退款\ndescription: CJK skill.\n---\nbody", "订单-退款", "订单-退款", "订单-退款/SKILL.md", "", null);
        assertThat(cjkOk.skill()).isPresent();
        assertThat(cjkOk.diagnostics()).isEmpty();

        // 4. Uppercase Unicode fails validation
        Skill.ParseResult upperUnicode = SkillFrontmatter.parse(
                "---\nname: Café\ndescription: Bad case.\n---\nbody", "Café", "Café", "Café/SKILL.md", "", null);
        assertThat(upperUnicode.diagnostics())
                .extracting(Skill.Diagnostic::message)
                .anyMatch(m -> m.contains("invalid characters"));
        assertThatThrownBy(() -> Skills.builder()
                        .strictValidation(true)
                        .skill(Skill.of("Café", "desc", "body"))
                        .build())
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.INVALID_CONFIG);
    }

    @Test
    void respectsCancellationWhenLoadingBodyOrResource() {
        CancellationToken cancelled = CancellationToken.linked();
        cancelled.cancel();
        Skill s = Skill.of("test", "desc", "body");
        assertThatThrownBy(() -> s.loadBody(cancelled))
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.ABORTED);
    }

    private static Message.Assistant assistantMsg(StopReason reason, Content... blocks) {
        return new Message.Assistant(List.of(blocks), "stub", "stub-model", Usage.ZERO, reason, null);
    }

    private static ChatModel scriptedModel(List<ChatModel.Request> captured, Message.Assistant... responses) {
        Queue<Message.Assistant> queue = new ArrayDeque<>(List.of(responses));
        ModelInfo info = new ModelInfo("stub", "stub-model", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                captured.add(request);
                return queue.isEmpty() ? assistantMsg(StopReason.STOP, Content.text("ok")) : queue.poll();
            }
        };
    }
}
