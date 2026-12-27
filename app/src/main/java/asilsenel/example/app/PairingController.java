package asilsenel.example.app;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import java.util.function.BiConsumer;
import dev.wearos.communication.transport.DevicePairing;
import dev.wearos.communication.transport.PairingExchange;
import dev.wearos.communication.ProtocolAdapter;
import javax.net.ssl.SSLSocketFactory;

/** Only the current foreground request can publish a pairing or start a session. */
final class PairingController {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Activity context;
    private final PeerConnection connection;
    private final BiConsumer<String, Boolean> status;
    private final Button pairDevice, forgetDevice, connectButton;
    private final PairingVault vault;
    private PairingExchange exchange;
    private long pairingGeneration;
    private Runnable saveAfterValidation;

    PairingController(Activity context, PeerConnection connection, BiConsumer<String, Boolean> status) {
        this.context = context;
        this.connection = connection;
        this.status = status;
        vault = new PairingVault(context);
        pairDevice = context.findViewById(R.id.pairDevice);
        forgetDevice = context.findViewById(R.id.forgetDevice);
        connectButton = context.findViewById(R.id.button_ip);
    }

    void setVisible(boolean visible) {
        cancel();
        pairDevice.setVisibility(visible ? View.VISIBLE : View.GONE);
        forgetDevice.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void validated() {
        if (saveAfterValidation != null) saveAfterValidation.run();
        saveAfterValidation = null;
    }

    void cancel() {
        pairingGeneration++;
        saveAfterValidation = null;
        if (exchange != null) exchange.close();
        exchange = null;
        pairDevice.setEnabled(true);
        connectButton.setEnabled(true);
    }

    void forget() {
        final long owner = pairingGeneration;
        if (!PairingVault.submit(() -> {
            try {
                vault.forget();
                mainHandler.post(() -> {
                    if (owner == pairingGeneration) status.accept(context.getString(R.string.pair_forgotten), false);
                });
            } catch (Exception failure) { storageError(owner); }
        })) storageError(owner);
    }

    private void storageError(long owner) {
        mainHandler.post(() -> {
            if (owner == pairingGeneration)
                status.accept(context.getString(R.string.pair_storage_failed), connection.isConnected());
        });
    }

    void connect(String host, int port, boolean enroll) {
        final long owner = ++pairingGeneration;
        PairingExchange request = enroll ? new PairingExchange() : null;
        exchange = request;
        pairDevice.setEnabled(false);
        String endpoint = host + "/" + port;
        connectButton.setEnabled(false);
        status.accept(context.getString(R.string.pair_loading), false);
        if (!PairingVault.submit(() -> {
            try {
                DevicePairing pair = enroll ? request.request(new ProtocolAdapter.Endpoint(host, port, 60000),
                        (SSLSocketFactory) SSLSocketFactory.getDefault(), connection.certificates(),
                        code -> mainHandler.post(() -> {
                            if (owner == pairingGeneration) status.accept(context.getString(R.string.pair_code, code), false);
                        })) : DevicePairing.importToken(vault.load(endpoint));
                mainHandler.post(() -> {
                    if (owner != pairingGeneration) { pair.close(); return; }
                    exchange = null;
                    pairDevice.setEnabled(true);
                    if (enroll) saveAfterValidation = () -> {
                        String input = pair.exportToken();
                        if (!PairingVault.submit(() -> {
                            try { vault.save(endpoint, input); }
                            catch (Exception e) { storageError(owner); }
                        })) storageError(owner);
                    };
                    connectButton.setEnabled(true);
                    connectButton.setText(R.string.disconnect);
                    connection.connectPaired(host, port, pair);
                });
            } catch (Exception failure) {
                mainHandler.post(() -> {
                    if (owner != pairingGeneration) return;
                    cancel();
                    status.accept(context.getString(R.string.pair_failed), false);
                });
            }
        })) {
            cancel();
            storageError(pairingGeneration);
        }
    }
}
