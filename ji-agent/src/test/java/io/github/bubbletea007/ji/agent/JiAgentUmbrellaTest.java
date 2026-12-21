package io.github.bubbletea007.ji.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.jsonl.JsonlSessionStore;
import io.github.bubbletea007.ji.skills.SkillSources;
import io.github.bubbletea007.ji.skills.Skills;
import io.github.bubbletea007.ji.workspace.Workspace;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies the {@code ji-agent} umbrella bundle exposes core, workspace, JSONL sessions, and skills together. */
class JiAgentUmbrellaTest {

    @TempDir
    Path workspace;

    @Test
    void umbrellaComposesCoreWorkspaceJsonlSessionsAndSkills() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "Follow strict Java 21.");
        Path skillDir = workspace.resolve(".agents/skills/review");
        Files.createDirectories(skillDir);
        Files.writeString(
                skillDir.resolve("SKILL.md"),
                "---\nname: review\ndescription: Review Java pull requests.\n---\nCheck tests first.\n");

        ModelInfo info = new ModelInfo("stub", "stub-1", 128_000, false);
        ChatModel model = new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                return new Message.Assistant(
                        List.of(Content.text("ok")), info.provider(), info.id(), Usage.ZERO, StopReason.STOP, null);
            }
        };

        Agent agent = Agent.builder(model)
                .plugin(Workspace.of(workspace))
                .plugin(Skills.from(SkillSources.workspace(workspace)))
                .build();

        assertThat(agent.tools())
                .extracting(AgentTool::name)
                .containsExactlyInAnyOrder("read", "ls", "find", "grep", "activate_skill");

        JsonlSessionStore store = new JsonlSessionStore(workspace.resolve(".ji/sessions"));
        try (SessionManager sessions = SessionManager.builder(agent, store)
                        .cwd(workspace.toString())
                        .build();
                AgentSession session = sessions.open("umbrella-1")) {
            assertThat(session.run("hello").text()).isEqualTo("ok");
        }
        assertThat(store.load("umbrella-1")).isNotEmpty();
    }
}
