package dev.wearos.communication.transport;

import java.io.IOException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded one-shot watchdog registrations for writes and connection setup. */
final class WriteWatchdog<S> {
    private static final Semaphore permits = new Semaphore(128);
    private static final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "comm-watchdog"); t.setDaemon(true); return t;
    });
    static { scheduler.setRemoveOnCancelPolicy(true); scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false); }

    private final AtomicBoolean token;
    private final ScheduledFuture<?> future;
    private WriteWatchdog(AtomicBoolean token, ScheduledFuture<?> future) { this.token = token; this.future = future; }

    static <S> WriteWatchdog<S> arm(long timeoutMillis, S socket, Runnable close) throws IOException {
        if (!permits.tryAcquire()) throw new IOException("watchdog registration limit reached");
        AtomicBoolean token = new AtomicBoolean(true);
        try {
            ScheduledFuture<?> future = scheduler.schedule(() -> {
                if (token.compareAndSet(true, false)) { try { close.run(); } finally { permits.release(); } }
            }, Math.max(1, timeoutMillis), TimeUnit.MILLISECONDS);
            return new WriteWatchdog<S>(token, future);
        } catch (RuntimeException rejected) { permits.release(); throw new IOException("watchdog unavailable", rejected); }
    }
    void cancel() { if (token.compareAndSet(true, false)) { future.cancel(false); permits.release(); } }
}
