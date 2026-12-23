package dev.wearos.communication.transport;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Monotonic, non-extending deadline helpers used by transport operations. */
final class Deadline {
    // One thread per lookup. With a queue the pool would start no second thread until that was full,
    // so a single unanswered lookup would hold up every later connection, even one to an IP address.
    static final ThreadPoolExecutor DNS = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<Runnable>(), r -> { Thread t = new Thread(r, "comm-dns"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.AbortPolicy());
    final long nanos;
    private Deadline(long nanos) { this.nanos = nanos; }
    static Deadline afterMillis(int millis) {
        long now = System.nanoTime();
        long add = TimeUnit.MILLISECONDS.toNanos(Math.max(1, millis));
        return new Deadline(now + add);
    }
    long remainingMillis() throws java.net.SocketTimeoutException {
        long n = nanos - System.nanoTime();
        if (n <= 0) throw new java.net.SocketTimeoutException("deadline exceeded");
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(n));
    }
    boolean expired() { return nanos - System.nanoTime() <= 0; }

    static InetAddress[] resolve(String host, Deadline deadline) throws IOException {
        long waitMillis = deadline.remainingMillis();
        Future<InetAddress[]> future;
        try { future = DNS.submit(() -> InetAddress.getAllByName(host)); }
        catch (RuntimeException rejected) { throw new IOException("DNS worker limit reached", rejected); }
        try {
            return future.get(waitMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            throw new java.net.SocketTimeoutException("DNS deadline exceeded");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("DNS interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof UnknownHostException) throw (UnknownHostException) cause;
            throw new IOException("DNS failed", cause == null ? failure : cause);
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }
}
