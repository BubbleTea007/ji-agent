package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

import static org.assertj.core.api.Assertions.assertThat;

class SessionStoreLoadSessionTest {

    @Test
    void openAndOpenExistingUseOneLoadSessionRead() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("ok");
        Agent agent = Agent.of(model);
        CountingStore store = new CountingStore(SessionStore.inMemory());
        try (SessionManager manager = SessionManager.builder(agent, store).build()) {
            AgentSession session = manager.open("single-read");
            assertThat(store.loadSessionCalls).isEqualTo(1);
            assertThat(store.loadCalls).isZero();
            assertThat(store.loadHeaderCalls).isZero();

            session.run("go");
            session.close();
            assertThat(store.loadSessionCalls).isEqualTo(1);
            store.reset();

            Optional<AgentSession> reopened = manager.openExisting("single-read");
            assertThat(reopened).isPresent();
            assertThat(store.loadSessionCalls).isEqualTo(1);
            assertThat(store.loadCalls).isZero();
            assertThat(store.loadHeaderCalls).isZero();
            reopened.get().close();
            store.reset();

            assertThat(manager.openExisting("missing")).isEmpty();
            assertThat(store.loadSessionCalls).isEqualTo(1);
            assertThat(store.loadCalls).isZero();
            assertThat(store.loadHeaderCalls).isZero();
        }
    }

    private static final class CountingStore implements SessionStore {
        private final SessionStore delegate;
        int loadSessionCalls;
        int loadCalls;
        int loadHeaderCalls;

        private CountingStore(SessionStore delegate) {
            this.delegate = delegate;
        }

        void reset() {
            loadSessionCalls = 0;
            loadCalls = 0;
            loadHeaderCalls = 0;
        }

        @Override
        public List<SessionEntry> load(String sessionId) {
            loadCalls++;
            return delegate.load(sessionId);
        }

        @Override
        public SessionData loadSession(String sessionId) {
            loadSessionCalls++;
            return delegate.loadSession(sessionId);
        }

        @Override
        public Optional<SessionHeader> loadHeader(String sessionId) {
            loadHeaderCalls++;
            return delegate.loadHeader(sessionId);
        }

        @Override
        public void writeHeader(String sessionId, SessionHeader header) {
            delegate.writeHeader(sessionId, header);
        }

        @Override
        public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
            delegate.appendAll(sessionId, entries);
        }

        @Override
        public void append(String sessionId, SessionEntry entry) {
            delegate.append(sessionId, entry);
        }

        @Override
        public void delete(String sessionId) {
            delegate.delete(sessionId);
        }

        @Override
        public Set<String> listIds() {
            return delegate.listIds();
        }

        @Override
        public boolean supportsConditionalAppend() {
            return delegate.supportsConditionalAppend();
        }

        @Override
        public boolean appendIfLeaf(String sessionId, String expectedLeafId, List<? extends SessionEntry> entries) {
            return delegate.appendIfLeaf(sessionId, expectedLeafId, entries);
        }
    }
}
