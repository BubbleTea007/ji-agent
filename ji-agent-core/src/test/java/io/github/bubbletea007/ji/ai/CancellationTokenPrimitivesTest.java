package io.github.bubbletea007.ji.ai;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CancellationTokenPrimitivesTest {

    @Test
    void awaitReturnsValueAndDoesNotCancelSharedFutureOnTokenCancellation() throws Exception {
        CancellationToken token = new CancellationToken();
        CompletableFuture<String> completed = CompletableFuture.completedFuture("ok");
        assertThat(token.await(completed)).isEqualTo("ok");

        CompletableFuture<String> shared = new CompletableFuture<>();
        Thread canceller = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(40);
            } catch (InterruptedException ignored) {
            }
            token.cancel();
        });
        assertThatThrownBy(() -> token.await(shared))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
        canceller.join(2000);
        assertThat(shared.isCancelled()).isFalse();
        shared.complete("later");
        assertThat(shared.join()).isEqualTo("later");
    }

    @Test
    void awaitAndCancelCancelsOwnedFutureOnTokenCancellation() throws Exception {
        CancellationToken token = new CancellationToken();
        CompletableFuture<String> owned = new CompletableFuture<>();
        Thread canceller = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(40);
            } catch (InterruptedException ignored) {
            }
            token.cancel();
        });
        assertThatThrownBy(() -> token.awaitAndCancel(owned))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
        canceller.join(2000);
        assertThat(owned.isCancelled()).isTrue();
    }

    @Test
    void awaitRestoresExternalInterrupt() {
        CancellationToken token = new CancellationToken();
        CompletableFuture<String> pending = new CompletableFuture<>();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> token.await(pending))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(pending.isCancelled()).isFalse();
    }

    @Test
    void runInterruptiblyRunsNormallyAndIgnoresLateCancellation() {
        CancellationToken token = new CancellationToken();
        assertThat(token.runInterruptibly(() -> "value")).isEqualTo("value");
        token.cancel();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void runInterruptiblyRejectsPreCancelledTokenWithoutRunningAction() {
        CancellationToken token = new CancellationToken();
        token.cancel();
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> token.runInterruptibly(() -> {
                    calls.incrementAndGet();
                    return "never";
                }))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
        assertThat(calls).hasValue(0);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void runInterruptiblyClearsSelfInducedInterruptOnTokenCancellation() throws Exception {
        CancellationToken token = new CancellationToken();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean interruptedAfter = new AtomicBoolean(true);
        AtomicBoolean aborted = new AtomicBoolean(false);

        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                token.runInterruptibly(() -> {
                    entered.countDown();
                    Thread.sleep(5000);
                    return "never";
                });
            } catch (JiException e) {
                aborted.set(e.code() == JiException.Code.ABORTED);
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            } finally {
                finished.countDown();
            }
        });
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        token.cancel();
        assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
        worker.join(2000);
        assertThat(aborted).isTrue();
        assertThat(interruptedAfter).isFalse();
    }

    @Test
    void runInterruptiblyPreservesExternalInterrupt() throws Exception {
        CancellationToken token = new CancellationToken();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean interruptedAfter = new AtomicBoolean(false);
        AtomicBoolean aborted = new AtomicBoolean(false);

        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                token.runInterruptibly(() -> {
                    entered.countDown();
                    Thread.sleep(5000);
                    return "never";
                });
            } catch (JiException e) {
                aborted.set(e.code() == JiException.Code.ABORTED);
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            } finally {
                finished.countDown();
            }
        });
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        worker.interrupt();
        assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
        worker.join(2000);
        assertThat(aborted).isTrue();
        assertThat(interruptedAfter).isTrue();
    }

    @Test
    void subscriptionCloseIsIdempotentEvenWhenSameRunnableRegisteredTwice() {
        CancellationToken token = new CancellationToken();
        AtomicInteger count = new AtomicInteger();
        Runnable listener = count::incrementAndGet;
        CancellationToken.Subscription s1 = token.onCancel(listener);
        CancellationToken.Subscription s2 = token.onCancel(listener);

        s1.close();
        s1.close(); // must not unregister s2
        token.cancel();
        s2.close();
        assertThat(count).hasValue(1);
    }
}
