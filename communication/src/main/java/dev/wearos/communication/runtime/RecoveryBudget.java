package dev.wearos.communication.runtime;

import java.util.Objects;
import java.util.Random;

/** Bounded, owner-serialized retry timing policy. */
public final class RecoveryBudget {
    private final int maxAttempts;
    private final long deadlineMillis;
    private final long baseDelayMillis;
    private final long maxDelayMillis;
    private final Random random;

    private int attempts;
    private long startNanos;
    private long lastNowNanos;
    private boolean started;

    public RecoveryBudget(int maxAttempts, long deadlineMillis, long baseDelayMillis,
            long maxDelayMillis, Random random) {
        if (maxAttempts <= 0 || deadlineMillis < 0 || baseDelayMillis < 0
                || maxDelayMillis < baseDelayMillis) {
            throw new IllegalArgumentException("invalid recovery bounds");
        }
        this.maxAttempts = maxAttempts;
        this.deadlineMillis = deadlineMillis;
        this.baseDelayMillis = baseDelayMillis;
        this.maxDelayMillis = maxDelayMillis;
        this.random = Objects.requireNonNull(random, "random");
    }

    public void reset(long nowNanos) {
        attempts = 0;
        startNanos = nowNanos;
        lastNowNanos = nowNanos;
        started = true;
    }

    public long nextDelayMillis(long nowNanos) {
        requireStarted();
        long now = monotonicNow(nowNanos);
        long elapsedMillis = elapsedMillis(now);
        if (attempts >= maxAttempts || elapsedMillis >= deadlineMillis) return -1L;

        long nominal = exponentialDelay(attempts);
        long delay = jitter(nominal);
        long remaining = deadlineMillis - elapsedMillis;
        if (delay > remaining) delay = remaining;
        attempts++;
        return delay;
    }

    public int attempts() {
        return attempts;
    }

    public boolean expired(long nowNanos) {
        requireStarted();
        return elapsedMillis(monotonicNow(nowNanos)) >= deadlineMillis;
    }

    private void requireStarted() {
        if (!started) throw new IllegalStateException("budget has not been reset");
    }

    private long monotonicNow(long nowNanos) {
        // Subtraction preserves elapsed time across nanoTime's signed wrap.
        if (nowNanos - startNanos < 0) return nowNanos; // fail closed for ambiguous elapsed time
        if (nowNanos - lastNowNanos < 0) return lastNowNanos;
        lastNowNanos = nowNanos;
        return nowNanos;
    }

    private long elapsedMillis(long nowNanos) {
        long elapsedNanos = nowNanos - startNanos;
        if (elapsedNanos < 0L) elapsedNanos = Long.MAX_VALUE;
        return elapsedNanos / 1000000L;
    }

    private long exponentialDelay(int attempt) {
        long value = baseDelayMillis;
        for (int i = 0; i < attempt && value < maxDelayMillis; i++) {
            if (value > maxDelayMillis / 2L) return maxDelayMillis;
            value *= 2L;
        }
        return value > maxDelayMillis ? maxDelayMillis : value;
    }

    private long jitter(long cap) {
        if (cap == 0L) return 0L;
        double factor = 0.5d + random.nextDouble() * 0.5d;
        long delay = (long) Math.floor(cap * factor);
        return delay < 1L ? 1L : delay;
    }
}
