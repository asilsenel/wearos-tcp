package asilsenel.example.app;

import android.app.Activity;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.text.format.Formatter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.RelativeLayout;
import android.widget.Spinner;
import android.widget.TextView;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.CommunicationPolicy;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.MonotonicClock;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.runtime.AdaptiveRuntime;
import dev.wearos.communication.session.SessionManager;
import dev.wearos.communication.transport.SocketProtocolAdapter;
import dev.wearos.communication.transport.UdpProtocolAdapter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Foreground-only UI owner for protocol selection, a single session, and opt-in sensors. */
public final class MainActivity extends Activity {
    private static final int SERVER_PORT = 5555;
    private static final String LEGACY_OK_SUFFIX = " is OK";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<Network> availableNetworks = new HashSet<>();
    private volatile long activityGeneration;
    private volatile long sensorGeneration;
    private final AtomicReference<SensorSampler.Sample> latestUiSample = new AtomicReference<>();
    private final AtomicBoolean samplePosted = new AtomicBoolean();
    private long networkGeneration;
    private boolean foreground;
    private boolean networkCallbackRegistered;
    private boolean sensorOptedIn;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private RelativeLayout root;
    private TextView messageView;
    private TextView sensorStatus;
    private TextView connectivityStatus;
    private Button connectButton;
    private Button sensorButton;
    private EditText endpointInput;
    private Spinner modeSpinner;
    private CheckBox labConsent;
    private MediaPlayer incomingPlayer;
    private MediaPlayer okPlayer;
    private SensorSampler sensorSampler;
    private ThreadPoolExecutor ioExecutor;
    private ScheduledExecutorService scheduler;
    private Executor callbackExecutor;
    private SessionManager sessionManager;
    private ProtocolAdapter legacyAdapter;
    private CommunicationMode activeMode;
    private String endpointHost;
    private AdaptiveRuntime adaptiveRuntime;

    private final MonotonicClock clock = new MonotonicClock() {
        @Override public long nanoTime() { return System.nanoTime(); }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_main);
        root = findViewById(R.id.mainLayout);
        messageView = findViewById(R.id.textView);
        sensorStatus = findViewById(R.id.sensorStatus);
        connectivityStatus = findViewById(R.id.connectivityStatus);
        connectButton = findViewById(R.id.button_ip);
        sensorButton = findViewById(R.id.sensorButton);
        endpointInput = findViewById(R.id.editTextIp);
        modeSpinner = findViewById(R.id.protocolMode);
        labConsent = findViewById(R.id.labConsent);
        incomingPlayer = MediaPlayer.create(this, R.raw.samsung);
        okPlayer = MediaPlayer.create(this, R.raw.ding);
        sensorSampler = new SensorSampler(this, SensorSampler.MAX_SAMPLE_RATE_HZ, new SensorSampler.Listener() {
            @Override public void onSample(SensorSampler.Sample sample) { onSensorSample(sample); }
        });
        connectButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (isTransportActive()) disconnectTransport("Disconnected"); else connectSelectedMode();
            }
        });
        findViewById(R.id.button).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { sendOkConvention(); }
        });
        sensorButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { toggleSensorOptIn(); }
        });
        labConsent.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!labConsent.isChecked() && activeMode != null && activeMode.requiresLabConsent())
                    disconnectTransport("Lab consent withdrawn; disconnected");
            }
        });
        modeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (isTransportBusy() && activeMode != modeAt(position)) disconnectTransport("Mode changed; reconnect to apply");
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        messageView.setText(R.string.disconnected);
    }

    @Override protected void onStart() {
        super.onStart();
        connectivityManager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (connectivityManager == null || networkCallbackRegistered) return;
        final long generation = ++networkGeneration;
        availableNetworks.clear();
        connectivityStatus.setText(R.string.network_waiting);
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                if (generation != networkGeneration) return;
                availableNetworks.clear();
                availableNetworks.add(network);
                if (adaptiveRuntime != null) adaptiveRuntime.networkChanged(true);
                updateNetworkStatus();
            }
            @Override public void onLost(Network network) {
                if (generation != networkGeneration) return;
                availableNetworks.remove(network);
                if (adaptiveRuntime != null && availableNetworks.isEmpty()) adaptiveRuntime.networkChanged(false);
                updateNetworkStatus();
            }
        };
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback, mainHandler);
            networkCallbackRegistered = true;
        } catch (RuntimeException unavailable) {
            connectivityStatus.setText(R.string.network_unavailable);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        final long generation = ++activityGeneration;
        if (sensorOptedIn) startSensor(generation);
    }

    @Override protected void onPause() {
        foreground = false;
        ++activityGeneration;
        stopSensor();
        disconnectTransport("Paused; foreground streaming stopped");
        pausePlayer(incomingPlayer);
        pausePlayer(okPlayer);
        super.onPause();
    }

    @Override protected void onStop() {
        ++networkGeneration;
        if (connectivityManager != null && networkCallbackRegistered && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); } catch (RuntimeException ignored) { }
        }
        networkCallbackRegistered = false;
        networkCallback = null;
        availableNetworks.clear();
        super.onStop();
    }

    @Override protected void onDestroy() {
        stopSensor();
        if (sensorSampler != null) sensorSampler.close();
        releasePlayer(incomingPlayer);
        releasePlayer(okPlayer);
        super.onDestroy();
    }

    private void connectSelectedMode() {
        if (isTransportBusy()) { disconnectTransport("Disconnected"); return; }
        final CommunicationMode mode = modeAt(modeSpinner.getSelectedItemPosition());
        if (mode.requiresLabConsent() && !labConsent.isChecked()) {
            showStatus("Enable explicit lab consent before using this mode", false);
            return;
        }
        endpointHost = endpointInput.getText().toString().trim();
        if (endpointHost.isEmpty()) { showStatus("Enter server IP address", false); return; }
        activeMode = mode;
        final long generation = ++activityGeneration;
        createExecutors();
        connectButton.setText(R.string.disconnect);
        showStatus("Connecting to " + endpointHost + ":" + SERVER_PORT, false);
        if (mode == CommunicationMode.LEGACY_TCP_NEWLINE) connectLegacy(generation);
        else connectSession(mode, generation);
    }

    private void createExecutors() {
        ioExecutor = new ThreadPoolExecutor(3, 3, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(24), daemonFactory("wear-transport"), new ThreadPoolExecutor.AbortPolicy());
        scheduler = Executors.newSingleThreadScheduledExecutor(daemonFactory("wear-session-timer"));
        callbackExecutor = new Executor() {
            @Override public void execute(Runnable command) {
                if (!mainHandler.post(command)) throw new IllegalStateException("main looper unavailable");
            }
        };
    }

    private void connectLegacy(final long generation) {
        final CommunicationConfiguration config = activeMode.initialConfiguration();
        legacyAdapter = new SocketProtocolAdapter(ioExecutor);
        legacyAdapter.configure(config);
        legacyAdapter.connect(new ProtocolAdapter.Endpoint(endpointHost, SERVER_PORT, 5000), legacyListener(generation),
                new ProtocolAdapter.Completion() {
                    @Override public void onComplete(CommunicationError error) {
                        if (error != null) postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Legacy TCP failed: " + error.getMessage(), false); } });
                        else postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Legacy TCP connected", true); } });
                    }
                });
    }

    private ProtocolAdapter.Listener legacyListener(final long generation) {
        return new ProtocolAdapter.Listener() {
            @Override public void onMessage(MessageEnvelope message) {
                final String text = new String(message.getPayload(), StandardCharsets.UTF_8);
                postForActivity(generation, new Runnable() { @Override public void run() { showIncoming(text); } });
            }
            @Override public void onStateChanged(final ProtocolAdapter.State state) {
                postForActivity(generation, new Runnable() { @Override public void run() {
                    if (state == ProtocolAdapter.State.CONNECTED) showStatus("Legacy TCP connected", true);
                    else if (state == ProtocolAdapter.State.DISCONNECTED || state == ProtocolAdapter.State.FAILED) showStatus("Legacy TCP disconnected", false);
                } });
            }
            @Override public void onError(final CommunicationError error) {
                postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Legacy TCP: " + error.getMessage(), false); } });
            }
        };
    }

    private void connectSession(final CommunicationMode mode, final long generation) {
        if (mode == CommunicationMode.ADAPTIVE_LAB_TCP_UDP) {
            final ProtocolAdapter.Endpoint endpoint = new ProtocolAdapter.Endpoint(endpointHost, SERVER_PORT, 5000);
            final List<CommunicationConfiguration> configs = mode.adaptiveConfigurations();
            List<AdaptiveRuntime.Candidate> candidates = new ArrayList<>();
            candidates.add(new AdaptiveRuntime.Candidate("tcp", endpoint, configs.get(0)));
            candidates.add(new AdaptiveRuntime.Candidate("udp", endpoint, configs.get(1)));
            final ThreadPoolExecutor runtimeIoExecutor = ioExecutor;
            adaptiveRuntime = new AdaptiveRuntime(new SessionManager.AdapterFactory() {
                @Override public ProtocolAdapter create(CommunicationConfiguration configuration) {
                    return configuration.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE
                            ? new UdpProtocolAdapter(runtimeIoExecutor) : new SocketProtocolAdapter(runtimeIoExecutor);
                }
            }, clock, candidates, mode.policy(), new AdaptiveRuntime.Listener() {
                @Override public void onStatus(final AdaptiveRuntime.Status status) {
                    postForActivity(generation, new Runnable() { @Override public void run() {
                        boolean connected = status.state == AdaptiveRuntime.State.ACTIVE || status.state == AdaptiveRuntime.State.DEGRADED
                                || status.state == AdaptiveRuntime.State.EVALUATING;
                        showAdaptiveStatus(status, connected);
                    } });
                }
                @Override public void onMessage(final MessageEnvelope message) {
                    postForActivity(generation, new Runnable() { @Override public void run() { onSessionMessage(message, generation); } });
                }
                @Override public void onError(final CommunicationError error) {
                    postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Adaptive: " + error.getMessage(), false); } });
                }
            });
            adaptiveRuntime.start();
            return;
        }
        final CommunicationConfiguration first = mode.initialConfiguration();
        final CommunicationPolicy policy = mode.policy();
        sessionManager = new SessionManager(new SessionManager.AdapterFactory() {
            @Override public ProtocolAdapter create(CommunicationConfiguration configuration) {
                ProtocolAdapter adapter = configuration.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE
                        ? new UdpProtocolAdapter(ioExecutor) : new SocketProtocolAdapter(ioExecutor);
                return adapter;
            }
        }, clock, scheduler, callbackExecutor, new SessionManager.Listener() {
            @Override public void onStateChanged(final SessionManager.State state) {
                if (state == SessionManager.State.ACTIVE) {
                    postForActivity(generation, new Runnable() { @Override public void run() { showStatus(mode == CommunicationMode.VERSIONED_TCP_TLS ? "Secure TLS session active" : "Validated session active", true); } });
                } else if (state == SessionManager.State.FAILED || state == SessionManager.State.CLOSED) {
                    postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Session " + state.name().toLowerCase(java.util.Locale.ROOT), false); } });
                }
            }
            @Override public void onMessage(final MessageEnvelope message) {
                postForActivity(generation, new Runnable() { @Override public void run() { onSessionMessage(message, generation); } });
            }
            @Override public void onError(final CommunicationError error, SessionManager.Stage stage) {
                postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Session: " + error.getMessage(), false); } });
            }
        }, 256);
        sessionManager.start(new ProtocolAdapter.Endpoint(endpointHost, SERVER_PORT, 5000), first, policy,
                new SessionManager.Completion() {
                    @Override public void onComplete(CommunicationError error) {
                        if (!foreground || generation != activityGeneration || sessionManager == null) return;
                        if (error != null) return;
                    }
                });
    }

    private void onSessionMessage(MessageEnvelope envelope, final long generation) {
        if (!foreground || generation != activityGeneration || (sessionManager == null && adaptiveRuntime == null)) return;
        final String text = new String(envelope.getPayload(), StandardCharsets.UTF_8);
        if (text.startsWith("SENSOR/1,")) return;
        postForActivity(generation, new Runnable() { @Override public void run() { showIncoming(text); } });
    }

    private void showAdaptiveStatus(AdaptiveRuntime.Status status, boolean connected) {
        StringBuilder text = new StringBuilder("Adaptive ").append(status.state.name().toLowerCase(java.util.Locale.ROOT));
        if (status.activeId != null) text.append(" · ").append(status.activeId);
        if (status.reason != null && !status.reason.isEmpty()) text.append(" · ").append(status.reason);
        if (status.quality != null && !Double.isNaN(status.quality.getRttMillis())
                && !Double.isNaN(status.quality.getLossFraction())) {
            text.append(String.format(java.util.Locale.US, " · %.0fms RTT %.0f%% loss",
                    status.quality.getRttMillis(), status.quality.getLossFraction() * 100.0));
        } else if (status.state == AdaptiveRuntime.State.CONNECTING
                || status.state == AdaptiveRuntime.State.EVALUATING) {
            text.append(" · measuring");
        }
        if (status.recoveryAttempts > 1) text.append(" · recovery attempts ").append(status.recoveryAttempts - 1);
        if (status.lastError != null && !status.lastError.isEmpty()) text.append(" · ").append(status.lastError);
        showStatus(text.toString(), connected);
    }

    private void sendOkConvention() {
        if (!isTransportActive()) { showStatus("Connect before sending OK", false); return; }
        final String payload = localWifiIp() + LEGACY_OK_SUFFIX;
        sendPayload(payload);
        play(okPlayer);
    }

    private void onSensorSample(SensorSampler.Sample sample) {
        final long generation = activityGeneration;
        final long captureGeneration = sensorGeneration;
        latestUiSample.set(sample);
        if (!samplePosted.compareAndSet(false, true)) return;
        if (!mainHandler.post(new Runnable() { @Override public void run() {
            SensorSampler.Sample latest = latestUiSample.getAndSet(null);
            samplePosted.set(false);
            if (!foreground || !sensorOptedIn || generation != activityGeneration
                    || captureGeneration != sensorGeneration || latest == null) return;
            float[] values = latest.getValues();
            if (values.length < 3) return;
            String payload = "SENSOR/1," + latest.getTimestampNanos() + "," + latest.getSensorType()
                    + "," + values[0] + "," + values[1] + "," + values[2] + "," + latest.getUnit();
            if (isTransportActive()) sendPayload(payload);
            sensorStatus.setText("Sensor samples ≤10 Hz" + (isTransportActive() ? " · delivery not guaranteed" : " · not connected"));
        } })) samplePosted.set(false);
    }

    private void sendPayload(String payload) {
        final long generation = activityGeneration;
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        if (adaptiveRuntime != null) {
            adaptiveRuntime.send(bytes, new SessionManager.Completion() {
                @Override public void onComplete(final CommunicationError error) {
                    if (error != null) postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Send failed: " + error.getMessage(), isTransportActive()); } });
                }
            });
        } else if (sessionManager != null && sessionManager.state() == SessionManager.State.ACTIVE) {
            sessionManager.send(bytes, new SessionManager.Completion() {
                @Override public void onComplete(final CommunicationError error) {
                    if (error != null) postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Send failed: " + error.getMessage(), isTransportActive()); } });
                }
            });
        } else if (legacyAdapter != null && legacyAdapter.state() == ProtocolAdapter.State.CONNECTED) {
            long now = System.nanoTime();
            MessageEnvelope legacy = new MessageEnvelope(1, "legacy", "app-" + UUID.randomUUID(), 0, now, bytes, 4096);
            legacyAdapter.send(legacy, new ProtocolAdapter.Completion() {
                @Override public void onComplete(final CommunicationError error) {
                    if (error != null) postForActivity(generation, new Runnable() { @Override public void run() { showStatus("Send failed: " + error.getMessage(), isTransportActive()); } });
                }
            });
        }
    }

    private void toggleSensorOptIn() {
        sensorOptedIn = !sensorOptedIn;
        sensorButton.setText(sensorOptedIn ? R.string.sensor_opt_out : R.string.sensor_opt_in);
        if (!sensorOptedIn) { stopSensor(); sensorStatus.setText(R.string.sensor_off); }
        else if (foreground) startSensor(activityGeneration);
    }

    private void startSensor(final long generation) {
        boolean started = sensorSampler.start();
        sensorStatus.setText(started ? R.string.sensor_waiting : R.string.sensor_unavailable);
        if (!started) { sensorOptedIn = false; sensorButton.setText(R.string.sensor_opt_in); }
    }

    private void stopSensor() {
        ++sensorGeneration;
        if (sensorSampler != null) sensorSampler.stop();
        latestUiSample.set(null);
    }

    private boolean isTransportActive() {
        return (adaptiveRuntime != null && (adaptiveRuntime.status().state == AdaptiveRuntime.State.ACTIVE
                || adaptiveRuntime.status().state == AdaptiveRuntime.State.DEGRADED
                || adaptiveRuntime.status().state == AdaptiveRuntime.State.EVALUATING))
                || (sessionManager != null && (sessionManager.state() == SessionManager.State.ACTIVE || sessionManager.state() == SessionManager.State.HANDING_OVER))
                || (legacyAdapter != null && legacyAdapter.state() == ProtocolAdapter.State.CONNECTED);
    }

    private boolean isTransportBusy() {
        return adaptiveRuntime != null || sessionManager != null || legacyAdapter != null || ioExecutor != null || scheduler != null;
    }

    private String localWifiIp() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi == null || wifi.getConnectionInfo() == null) return "0.0.0.0";
            return Formatter.formatIpAddress(wifi.getConnectionInfo().getIpAddress());
        } catch (SecurityException denied) { return "0.0.0.0"; }
    }

    private void disconnectTransport(String status) {
        ++activityGeneration;
        if (adaptiveRuntime != null) { adaptiveRuntime.close(); adaptiveRuntime = null; }
        if (sessionManager != null) { sessionManager.close(); sessionManager = null; }
        if (legacyAdapter != null) { legacyAdapter.close(); legacyAdapter = null; }
        if (scheduler != null) { scheduler.shutdownNow(); scheduler = null; }
        if (ioExecutor != null) { ioExecutor.shutdownNow(); ioExecutor = null; }
        connectButton.setText(R.string.set);
        root.setBackgroundColor(Color.rgb(139, 0, 0));
        if (foreground) messageView.setText(status);
        activeMode = null;
    }

    private void showStatus(String text, boolean connected) {
        messageView.setText(text);
        messageView.setTextColor(Color.WHITE);
        root.setBackgroundColor(connected ? Color.rgb(0, 122, 0) : Color.rgb(139, 0, 0));
    }

    private void showIncoming(String text) {
        messageView.setText(text);
        messageView.setTextColor(Color.WHITE);
        play(incomingPlayer);
    }

    private void play(MediaPlayer player) {
        if (player == null) return;
        try { if (player.isPlaying()) player.seekTo(0); player.start(); } catch (IllegalStateException ignored) { }
    }

    private void updateNetworkStatus() {
        connectivityStatus.setText(availableNetworks.isEmpty() ? R.string.network_unavailable : R.string.network_available_peer_unchecked);
    }

    private void postForActivity(final long generation, Runnable action) {
        mainHandler.post(new Runnable() {
            @Override public void run() { if (foreground && generation == activityGeneration) action.run(); }
        });
    }

    private CommunicationMode modeAt(int index) {
        CommunicationMode[] values = CommunicationMode.values();
        if (index < 0 || index >= values.length) return CommunicationMode.LEGACY_TCP_NEWLINE;
        return values[index];
    }

    private static ThreadFactory daemonFactory(final String prefix) {
        return new ThreadFactory() {
            private int count;
            @Override public synchronized Thread newThread(Runnable task) {
                Thread thread = new Thread(task, prefix + "-" + (++count));
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    private static void releasePlayer(MediaPlayer player) { if (player != null) { try { player.release(); } catch (RuntimeException ignored) { } } }

    private static void pausePlayer(MediaPlayer player) {
        if (player == null) return;
        try { if (player.isPlaying()) player.pause(); player.seekTo(0); } catch (IllegalStateException ignored) { }
    }
}
