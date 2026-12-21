package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunAccountingTest {

    @Test
    void sealIsIdempotentAfterPersistenceFailure() {
        FailingUsageHistory history = new FailingUsageHistory();
        RunAccounting accounting = accounting(history);
        accounting.reporter().record("tool:x", "test", "m", new Usage(1, 1, 0, 0, 0, 2));

        assertThatThrownBy(accounting::seal).isInstanceOf(JiException.class);
        assertThat(history.attempts).hasValue(1);

        accounting.seal();
        accounting.drain();
        assertThat(history.attempts).hasValue(1);
    }

    @Test
    void explicitDrainFailureIsNotRetriedBySealOrLaterDrain() {
        FailingUsageHistory history = new FailingUsageHistory();
        RunAccounting accounting = accounting(history);
        accounting.reporter().record("tool:x", "test", "m", new Usage(1, 1, 0, 0, 0, 2));

        assertThatThrownBy(accounting::drain).isInstanceOf(JiException.class);
        assertThat(history.attempts).hasValue(1);

        accounting.seal();
        accounting.drain();
        accounting.reporter().record("tool:y", "test", "m", new Usage(1, 1, 0, 0, 0, 2));
        accounting.drain();
        assertThat(history.attempts).hasValue(1);
    }

    private static RunAccounting accounting(FailingUsageHistory history) {
        return new RunAccounting(0, CancellationToken.none(), history, null, "", null);
    }

    private static final class FailingUsageHistory implements AgentSession.History {
        private final AtomicInteger attempts = new AtomicInteger();

        @Override
        public List<Message> snapshot() {
            return List.of();
        }

        @Override
        public void append(Message message) {}

        @Override
        public Optional<List<Message>> compact(Compaction compaction) {
            return Optional.empty();
        }

        @Override
        public void appendUsage(String source, String provider, String modelId, Usage usage) {
            attempts.incrementAndGet();
            throw new JiException(JiException.Code.SESSION, "simulated persistence failure");
        }
    }
}
