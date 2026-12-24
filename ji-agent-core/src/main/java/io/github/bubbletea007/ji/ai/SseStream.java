package io.github.bubbletea007.ji.ai;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import tools.jackson.databind.JsonNode;

/** Package-private bounded SSE reader and virtual-thread-safe idle/total stream watchdog. */
final class SseStream {
    private static final int READ_BUFFER_BYTES = 8 * 1024;
    static final int MAX_ERROR_BODY_BYTES = 64 * 1024;

    private SseStream() {}

    static void read(
            InputStream body,
            HttpHeaders headers,
            CancellationToken cancel,
            AssistantStream stream,
            HttpChatModel.Protocol protocol,
            HttpInterceptor.SseObserver sseObserver,
            Watchdog watchdog,
            boolean hasTotal,
            long totalDeadlineNanos,
            Duration totalBudget,
            int maxSseFrameBytes)
            throws IOException {
        String contentType = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        if (contentType.contains("application/json")) {
            String raw = readBounded(body, MAX_ERROR_BODY_BYTES).trim();
            if (!raw.isEmpty()) {
                JsonNode node = null;
                try {
                    node = JsonCodec.parse(raw);
                } catch (JiException ignored) {
                    // Truncated or malformed error JSON falls through as a PROVIDER error below.
                }
                if (node != null && node.hasNonNull("error")) {
                    JsonNode errNode = node.path("error");
                    String err = errNode.isString()
                            ? errNode.asString(raw)
                            : errNode.path("message").asString(raw);
                    String type = errNode.path("type").asString("");
                    if (type.isEmpty()) type = errNode.path("status").asString("");
                    boolean retryable = ProtocolSupport.isRetryableStreamError(
                            type, errNode.path("code").asString(""), err);
                    throw new JiException(JiException.Code.PROVIDER, "Provider error: " + err, null, retryable, null);
                }
            }
            throw new JiException(
                    JiException.Code.PROVIDER,
                    "Unexpected JSON response instead of SSE stream" + (raw.isEmpty() ? "" : ": " + raw));
        }
        BoundedLineReader reader = new BoundedLineReader(body, maxSseFrameBytes + 16, watchdog);
        String eventType = null;
        StringBuilder data = new StringBuilder();
        int frameBytes = 0;
        boolean firstLine = true;
        for (BoundedLineReader.Line next; (next = reader.readLine()) != null; ) {
            cancel.throwIfCancelled();
            checkWatchdogAndDeadline(watchdog, hasTotal, totalDeadlineNanos, totalBudget);
            String line = next.text();
            int byteLen = next.byteLength();
            if (firstLine) {
                firstLine = false;
                if (line.startsWith("\uFEFF")) {
                    line = line.substring(1);
                    byteLen = Math.max(0, byteLen - 3);
                }
            }
            if (line.isEmpty()) {
                if (!data.isEmpty()) {
                    dispatchFrame(eventType, data.toString(), stream, protocol, sseObserver);
                    data.setLength(0);
                }
                eventType = null;
                frameBytes = 0;
            } else if (line.startsWith("event:")) {
                eventType = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                String chunk = line.substring(5);
                int prefixBytes = 5;
                if (chunk.startsWith(" ")) {
                    chunk = chunk.substring(1);
                    prefixBytes = 6;
                }
                int chunkBytes = Math.max(0, byteLen - prefixBytes);
                frameBytes += chunkBytes + (data.isEmpty() ? 0 : 1);
                if (frameBytes > maxSseFrameBytes) {
                    throw new JiException(
                            JiException.Code.PROVIDER,
                            "SSE frame exceeds maximum size (" + maxSseFrameBytes + " bytes)");
                }
                if (!data.isEmpty()) data.append('\n');
                data.append(chunk);
            }
        }
        if (!data.isEmpty()) {
            cancel.throwIfCancelled();
            checkWatchdogAndDeadline(watchdog, hasTotal, totalDeadlineNanos, totalBudget);
            dispatchFrame(eventType, data.toString(), stream, protocol, sseObserver);
        }
    }

    private static void checkWatchdogAndDeadline(
            Watchdog watchdog, boolean hasTotal, long totalDeadlineNanos, Duration totalBudget) {
        if (watchdog != null) {
            Watchdog.Reason reason = watchdog.reason();
            if (reason == Watchdog.Reason.TOTAL) {
                throw JiException.retryable(
                        JiException.Code.TIMEOUT, "Total request timed out after " + totalBudget, null, null);
            }
            if (reason == Watchdog.Reason.IDLE) {
                throw JiException.retryable(JiException.Code.TIMEOUT, "Response body idle timed out", null, null);
            }
        }
        if (hasTotal && System.nanoTime() - totalDeadlineNanos >= 0) {
            throw JiException.retryable(
                    JiException.Code.TIMEOUT, "Total request timed out after " + totalBudget, null, null);
        }
    }

    static String readBounded(InputStream in, int maxBytes) throws IOException {
        byte[] buf = in.readNBytes(maxBytes);
        return new String(buf, StandardCharsets.UTF_8);
    }

    static void closeQuietly(InputStream s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static void dispatchFrame(
            String eventType,
            String payload,
            AssistantStream stream,
            HttpChatModel.Protocol protocol,
            HttpInterceptor.SseObserver sseObserver) {
        if (sseObserver != null) sseObserver.onEvent(eventType, payload);
        if (payload == null || payload.isBlank()) return;
        if ("[DONE]".equals(payload.trim())) {
            stream.markDone();
            return;
        }
        protocol.onSseEvent(stream, eventType, payload);
    }

    static final class Watchdog implements AutoCloseable {
        enum Reason {
            NONE,
            IDLE,
            TOTAL
        }

        private final long idleNanos;
        private final boolean hasTotal;
        private final long totalDeadlineNanos;
        private final InputStream stream;
        private final AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        private final AtomicReference<Reason> reason = new AtomicReference<>(Reason.NONE);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> pending = new AtomicReference<>();

        Watchdog(long idleNanos, boolean hasTotal, long totalDeadlineNanos, InputStream stream) {
            this.idleNanos = idleNanos;
            this.hasTotal = hasTotal;
            this.totalDeadlineNanos = totalDeadlineNanos;
            this.stream = stream;
            long initial = nextDelayNanos(System.nanoTime());
            if (initial <= 0) {
                check();
            } else {
                arm(initial);
            }
        }

        void touch() {
            lastActivity.set(System.nanoTime());
        }

        Reason reason() {
            return reason.get();
        }

        private long nextDelayNanos(long now) {
            long delay = Long.MAX_VALUE;
            if (idleNanos > 0) {
                delay = Math.min(delay, idleNanos - (now - lastActivity.get()));
            }
            if (hasTotal) {
                delay = Math.min(delay, totalDeadlineNanos - now);
            }
            return delay;
        }

        private void arm(long delayNanos) {
            if (closed.get() || delayNanos == Long.MAX_VALUE) return;
            ScheduledFuture<?> next =
                    CancellationToken.schedule(this::check, Math.max(1L, delayNanos), TimeUnit.NANOSECONDS);
            ScheduledFuture<?> prev = pending.getAndSet(next);
            if (prev != null) prev.cancel(false);
            if (closed.get()) next.cancel(false);
        }

        private void check() {
            if (closed.get()) return;
            long now = System.nanoTime();
            if (hasTotal && now - totalDeadlineNanos >= 0) {
                if (reason.compareAndSet(Reason.NONE, Reason.TOTAL)) closeStreamAsync();
                return;
            }
            if (idleNanos > 0 && now - lastActivity.get() >= idleNanos) {
                if (reason.compareAndSet(Reason.NONE, Reason.IDLE)) closeStreamAsync();
                return;
            }
            arm(nextDelayNanos(now));
        }

        private void closeStreamAsync() {
            Thread.ofVirtual().name("ji-sse-watchdog-close").start(() -> closeQuietly(stream));
        }

        @Override
        public void close() {
            closed.set(true);
            ScheduledFuture<?> f = pending.getAndSet(null);
            if (f != null) f.cancel(false);
        }
    }

    /** Byte-bounded UTF-8 line reader preventing OOM on streams without newline delimiters. */
    private static final class BoundedLineReader {
        record Line(String text, int byteLength) {}

        private final InputStream in;
        private final int maxLineBytes;
        private final Watchdog watchdog;
        private final byte[] buf = new byte[READ_BUFFER_BYTES];
        private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
        private int pos;
        private int len;
        private boolean eof;

        BoundedLineReader(InputStream in, int maxLineBytes, Watchdog watchdog) {
            this.in = in;
            this.maxLineBytes = maxLineBytes;
            this.watchdog = watchdog;
        }

        Line readLine() throws IOException {
            if (eof && pos >= len) return null;
            lineBuf.reset();
            boolean sawAny = false;
            while (true) {
                if (pos >= len) {
                    int n = in.read(buf);
                    if (n < 0) {
                        eof = true;
                        return sawAny ? finishLine() : null;
                    }
                    if (watchdog != null) watchdog.touch();
                    pos = 0;
                    len = n;
                }
                sawAny = true;
                int start = pos;
                while (pos < len) {
                    byte b = buf[pos++];
                    if (b == '\n') {
                        int count = pos - start - 1;
                        appendChecked(start, count);
                        return finishLine();
                    }
                }
                appendChecked(start, pos - start);
            }
        }

        private void appendChecked(int offset, int count) {
            if (count <= 0) return;
            if (lineBuf.size() + count > maxLineBytes) {
                throw new JiException(
                        JiException.Code.PROVIDER, "SSE line exceeds maximum size (" + maxLineBytes + " bytes)");
            }
            lineBuf.write(buf, offset, count);
        }

        private Line finishLine() {
            byte[] raw = lineBuf.toByteArray();
            int end = raw.length;
            if (end > 0 && raw[end - 1] == '\r') end--;
            return new Line(new String(raw, 0, end, StandardCharsets.UTF_8), end);
        }
    }
}
