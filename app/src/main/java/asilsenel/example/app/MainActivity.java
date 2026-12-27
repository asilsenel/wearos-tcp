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

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Foreground-only UI for protocol selection, one {@link PeerConnection}, and opt-in sensors. */
public final class MainActivity extends Activity {
    private static final String LEGACY_OK_SUFFIX = " is OK";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<Network> availableNetworks = new HashSet<>();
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
    private TextView sessionStatus;
    private TextView certificateStatus;
    private PairingController pairing;
    private TextView sensorStatus;
    private TextView connectivityStatus;
    private Button connectButton;
    private Button sensorButton;
    private EditText endpointInput;
    private EditText endpointPortInput;
    private EditText secondEndpointInput;
    private EditText secondEndpointPortInput;
    private Spinner modeSpinner;
    private CheckBox labConsent;
    private MediaPlayer incomingPlayer;
    private MediaPlayer okPlayer;
    private SensorSampler sensorSampler;
    private final PeerConnection connection = new PeerConnection(mainHandler::post, new PeerConnection.Listener() {
        @Override public void onStatus(String text, boolean connected) { showStatus(text, connected); }
        @Override public void onMessage(String text) { showIncoming(text); }
        @Override public void onCertificate(String host, long expiry, boolean due) {
            String date = android.text.format.DateFormat.getDateFormat(MainActivity.this).format(new java.util.Date(expiry));
            certificateStatus.setText(getString(due ? R.string.certificate_due : R.string.certificate_valid, host, date));
            certificateStatus.setVisibility(View.VISIBLE);
        }
        @Override public void onPaired() { pairing.validated(); }
    });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_main);
        root = findViewById(R.id.mainLayout);
        messageView = findViewById(R.id.textView);
        sessionStatus = findViewById(R.id.sessionStatus);
        certificateStatus = findViewById(R.id.certificateStatus);
        sensorStatus = findViewById(R.id.sensorStatus);
        connectivityStatus = findViewById(R.id.connectivityStatus);
        connectButton = findViewById(R.id.button_ip);
        pairing = new PairingController(this, connection, this::showStatus);
        findViewById(R.id.pairDevice).setOnClickListener(v -> {
            disconnect(getString(R.string.disconnected));
            connectSelectedMode(true);
        });
        findViewById(R.id.forgetDevice).setOnClickListener(v -> {
            disconnect(getString(R.string.disconnected));
            pairing.forget();
        });
        sensorButton = findViewById(R.id.sensorButton);
        endpointInput = findViewById(R.id.editTextIp);
        endpointPortInput = findViewById(R.id.editTextPort);
        secondEndpointInput = findViewById(R.id.editTextSecondIp);
        secondEndpointPortInput = findViewById(R.id.editTextSecondPort);
        modeSpinner = findViewById(R.id.protocolMode);
        labConsent = findViewById(R.id.labConsent);
        incomingPlayer = MediaPlayer.create(this, R.raw.samsung);
        okPlayer = MediaPlayer.create(this, R.raw.ding);
        sensorSampler = new SensorSampler(this, SensorSampler.MAX_SAMPLE_RATE_HZ, new SensorSampler.Listener() {
            @Override public void onSample(SensorSampler.Sample sample) { onSensorSample(sample); }
        });
        connectButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (connection.mode() != null) disconnect("Disconnected"); else connectSelectedMode(false);
            }
        });
        findViewById(R.id.button).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { sendOk(); }
        });
        sensorButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { toggleSensorOptIn(); }
        });
        labConsent.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!labConsent.isChecked() && connection.mode() != null && connection.mode().requiresLabConsent())
                    disconnect("Lab consent withdrawn; disconnected");
            }
        });
        modeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                pairing.setVisible(modeAt(position) == CommunicationMode.PAIRED_DTLS);
                boolean secureAdaptive = modeAt(position) == CommunicationMode.ADAPTIVE_SECURE_TCP;
                secondEndpointInput.setVisibility(secureAdaptive ? View.VISIBLE : View.GONE);
                secondEndpointPortInput.setVisibility(secureAdaptive ? View.VISIBLE : View.GONE);
                if (connection.mode() != null && connection.mode() != modeAt(position)) disconnect("Mode changed; reconnect to apply");
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        sessionStatus.setText(R.string.disconnected);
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
                connection.networkChanged(true);
                updateNetworkStatus();
            }
            @Override public void onLost(Network network) {
                if (generation != networkGeneration) return;
                availableNetworks.remove(network);
                if (availableNetworks.isEmpty()) connection.networkChanged(false);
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
        if (sensorOptedIn) startSensor();
    }

    @Override protected void onPause() {
        foreground = false;
        pairing.cancel();
        stopSensor();
        if (connection.mode() != null) disconnect("Paused; foreground streaming stopped");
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

    private void connectSelectedMode(boolean enroll) {
        CommunicationMode mode = modeAt(modeSpinner.getSelectedItemPosition());
        if (mode.requiresLabConsent() && !labConsent.isChecked()) {
            showStatus("Enable explicit lab consent before using this mode", false);
            return;
        }
        String host = endpointInput.getText().toString().trim();
        if (host.isEmpty()) { showStatus("Enter server IP address", false); return; }
        Integer endpointPortValue = CommunicationMode.parsePort(endpointPortInput.getText().toString(), PeerConnection.DEFAULT_PORT);
        if (endpointPortValue == null) { showStatus("Enter a valid server port (1–65535)", false); return; }
        int endpointPort = endpointPortValue;
        Integer secondPort = CommunicationMode.parsePort(secondEndpointPortInput.getText().toString(), -1);
        if (mode == CommunicationMode.ADAPTIVE_SECURE_TCP
                && (secondEndpointInput.getText().toString().trim().isEmpty()
                || secondPort == null || secondPort < 1)) {
            showStatus("Secure adaptive mode requires two host/port endpoints", false);
            return;
        }
        messageView.setText(R.string.no_message);
        if (mode == CommunicationMode.PAIRED_DTLS) {
            pairing.connect(host, endpointPort, enroll);
            return;
        }
        connectButton.setText(R.string.disconnect);
        connection.connect(mode, host, endpointPort, secondEndpointInput.getText().toString().trim(),
                mode == CommunicationMode.ADAPTIVE_SECURE_TCP ? secondPort : endpointPort);
    }

    private void disconnect(String status) {
        pairing.cancel();
        certificateStatus.setVisibility(View.GONE);
        connection.disconnect();
        connectButton.setText(R.string.set);
        showStatus(status, false);
    }

    private void sendOk() {
        if (!connection.isConnected()) { showStatus("Connect before sending OK", false); return; }
        connection.send(localWifiIp() + LEGACY_OK_SUFFIX, () -> play(okPlayer));
    }

    private void onSensorSample(SensorSampler.Sample sample) {
        final long captureGeneration = sensorGeneration;
        latestUiSample.set(sample);
        if (!samplePosted.compareAndSet(false, true)) return;
        if (!mainHandler.post(new Runnable() { @Override public void run() {
            SensorSampler.Sample latest = latestUiSample.getAndSet(null);
            samplePosted.set(false);
            if (!foreground || !sensorOptedIn || captureGeneration != sensorGeneration || latest == null) return;
            float[] values = latest.getValues();
            if (values.length < 3) return;
            String payload = PeerConnection.SENSOR_PREFIX + latest.getTimestampNanos() + "," + latest.getSensorType()
                    + "," + values[0] + "," + values[1] + "," + values[2] + "," + latest.getUnit();
            boolean connected = connection.isConnected();
            if (connected) connection.send(payload, () -> { });
            sensorStatus.setText(connected ? R.string.sensor_sending : R.string.sensor_offline);
        } })) samplePosted.set(false);
    }

    private void toggleSensorOptIn() {
        sensorOptedIn = !sensorOptedIn;
        sensorButton.setText(sensorOptedIn ? R.string.sensor_opt_out : R.string.sensor_opt_in);
        if (!sensorOptedIn) { stopSensor(); sensorStatus.setText(R.string.sensor_off); }
        else if (foreground) startSensor();
    }

    private void startSensor() {
        boolean started = sensorSampler.start();
        sensorStatus.setText(started ? R.string.sensor_waiting : R.string.sensor_unavailable);
        if (!started) { sensorOptedIn = false; sensorButton.setText(R.string.sensor_opt_in); }
    }

    private void stopSensor() {
        ++sensorGeneration;
        if (sensorSampler != null) sensorSampler.stop();
        latestUiSample.set(null);
    }

    private String localWifiIp() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi == null || wifi.getConnectionInfo() == null) return "0.0.0.0";
            return Formatter.formatIpAddress(wifi.getConnectionInfo().getIpAddress());
        } catch (SecurityException denied) { return "0.0.0.0"; }
    }

    private void showStatus(String text, boolean connected) {
        sessionStatus.setText(text);
        if (!connected) certificateStatus.setVisibility(View.GONE);
        root.setBackgroundColor(connected ? Color.rgb(0, 122, 0) : Color.rgb(139, 0, 0));
    }

    private void showIncoming(String text) {
        messageView.setText(getString(R.string.incoming_message, text));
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

    private CommunicationMode modeAt(int index) {
        CommunicationMode[] values = CommunicationMode.values();
        if (index < 0 || index >= values.length) return CommunicationMode.LEGACY_TCP_NEWLINE;
        return values[index];
    }

    private static void releasePlayer(MediaPlayer player) { if (player != null) { try { player.release(); } catch (RuntimeException ignored) { } } }

    private static void pausePlayer(MediaPlayer player) {
        if (player == null) return;
        try { if (player.isPlaying()) player.pause(); player.seekTo(0); } catch (IllegalStateException ignored) { }
    }
}
