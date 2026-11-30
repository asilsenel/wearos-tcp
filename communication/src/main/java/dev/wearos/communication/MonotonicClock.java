package dev.wearos.communication;

/** Supplies monotonic nanoseconds; values are for elapsed-time calculations, never wall time. */
public interface MonotonicClock {
    long nanoTime();
}
