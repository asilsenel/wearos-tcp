package asilsenel.example.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opt-in, foreground-owned accelerometer sampler. Sensor events are copied on the sensor thread;
 * consumers run on a separate worker and receive only the newest pending sample.
 */
public final class SensorSampler implements AutoCloseable {
    public static final int MAX_SAMPLE_RATE_HZ = 10;
    public static final String ACCELEROMETER_UNIT = "m/s^2";

    public interface Listener {
        /** Called on a sampler-owned worker thread and must be treated as asynchronous. */
        void onSample(Sample sample);
    }

    /** Immutable sample; values are defensively copied both on construction and access. */
    public static final class Sample {
        private final long timestampNanos;
        private final int sensorType;
        private final float[] values;
        private final String unit;

        private Sample(long timestampNanos, int sensorType, float[] values, String unit) {
            this.timestampNanos = timestampNanos;
            this.sensorType = sensorType;
            this.values = Arrays.copyOf(values, values.length);
            this.unit = unit;
        }

        /** Sensor timestamp from Android's monotonic sensor time base. */
        public long getTimestampNanos() {
            return timestampNanos;
        }

        public int getSensorType() {
            return sensorType;
        }

        public float[] getValues() {
            return Arrays.copyOf(values, values.length);
        }

        public String getUnit() {
            return unit;
        }
    }

    private static final class PendingSample {
        final long generation;
        final Sample sample;

        PendingSample(long generation, Sample sample) {
            this.generation = generation;
            this.sample = sample;
        }
    }

    private final SensorManager sensorManager;
    private final Listener listener;
    private final int samplingPeriodUs;
    private final AtomicReference<PendingSample> latestPending = new AtomicReference<>();
    private final AtomicBoolean deliveryScheduled = new AtomicBoolean();

    private volatile boolean running;
    private volatile boolean closed;
    private volatile long generation;
    private volatile long lastDeliveredTimestampNanos = Long.MIN_VALUE;
    private HandlerThread sensorThread;
    private HandlerThread callbackThread;
    private Handler callbackHandler;
    private SensorEventListener activeListener;

    public SensorSampler(Context context, int requestedRateHz, Listener listener) {
        if (context == null) throw new NullPointerException("context");
        if (listener == null) throw new NullPointerException("listener");
        if (requestedRateHz < 1) throw new IllegalArgumentException("requestedRateHz must be positive");
        int boundedRateHz = Math.min(requestedRateHz, MAX_SAMPLE_RATE_HZ);
        samplingPeriodUs = 1_000_000 / boundedRateHz;
        sensorManager = (SensorManager) context.getApplicationContext()
                .getSystemService(Context.SENSOR_SERVICE);
        this.listener = listener;
    }

    /** Starts sampling; callers should invoke only after explicit user opt-in while foregrounded. */
    public synchronized boolean start() {
        if (closed) throw new IllegalStateException("sampler is closed");
        if (running) return true;
        if (sensorManager == null) return false;

        final Sensor sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (sensor == null) return false;

        final long thisGeneration = ++generation;
        lastDeliveredTimestampNanos = Long.MIN_VALUE;
        sensorThread = new HandlerThread("WearSensorSampler");
        callbackThread = new HandlerThread("WearSensorCallback");
        sensorThread.start();
        callbackThread.start();
        callbackHandler = new Handler(callbackThread.getLooper());
        latestPending.set(null);
        deliveryScheduled.set(false);

        final HandlerThread sourceThread = sensorThread;
        activeListener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                synchronized (SensorSampler.this) {
                    if (!running || generation != thisGeneration || activeListener != this) return;
                    Sample sample = new Sample(event.timestamp, event.sensor.getType(), event.values,
                            ACCELEROMETER_UNIT);
                    latestPending.set(new PendingSample(thisGeneration, sample));
                    scheduleDelivery();
                }
            }

            @Override
            public void onAccuracyChanged(Sensor changedSensor, int accuracy) {
                // Accuracy changes do not produce measurement samples.
            }
        };

        boolean registered;
        try {
            registered = sensorManager.registerListener(activeListener, sensor,
                    samplingPeriodUs, 0, new Handler(sourceThread.getLooper()));
        } catch (RuntimeException unavailable) {
            registered = false;
        }
        if (!registered) {
            activeListener = null;
            stopWorkers();
            return false;
        }
        running = true;
        return true;
    }

    /** Stops sensor acquisition and invalidates pending samples. Safe to call repeatedly. */
    public synchronized void stop() {
        running = false;
        generation++;
        if (activeListener != null) {
            sensorManager.unregisterListener(activeListener);
            activeListener = null;
        }
        latestPending.set(null);
        stopWorkers();
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        stop();
        closed = true;
    }

    private synchronized void scheduleDelivery() {
        Handler target = callbackHandler;
        final long deliveryGeneration = generation;
        if (target != null && deliveryScheduled.compareAndSet(false, true)) {
            if (!target.post(new Runnable() {
                @Override
                public void run() {
                    deliverLatest(deliveryGeneration);
                }
            })) deliveryScheduled.set(false);
        }
    }

    private synchronized void deliverLatest(long deliveryGeneration) {
        if (deliveryGeneration != generation) return;
        PendingSample pending = latestPending.getAndSet(null);
        try {
            if (pending != null && running && pending.generation == generation) {
                long timestamp = pending.sample.getTimestampNanos();
                long minimumInterval = samplingPeriodUs * 1000L;
                long previous = lastDeliveredTimestampNanos;
                if (previous == Long.MIN_VALUE || timestamp - previous >= minimumInterval) {
                    lastDeliveredTimestampNanos = timestamp;
                    listener.onSample(pending.sample);
                }
            }
        } catch (RuntimeException ignored) {
            // A consumer failure must not terminate future sample delivery.
        } finally {
            if (deliveryGeneration == generation) {
                deliveryScheduled.set(false);
                if (latestPending.get() != null) scheduleDelivery();
            }
        }
    }

    private void stopWorkers() {
        HandlerThread oldSensorThread = sensorThread;
        HandlerThread oldCallbackThread = callbackThread;
        sensorThread = null;
        callbackThread = null;
        callbackHandler = null;
        if (oldSensorThread != null) oldSensorThread.quitSafely();
        if (oldCallbackThread != null) oldCallbackThread.quitSafely();
    }
}
