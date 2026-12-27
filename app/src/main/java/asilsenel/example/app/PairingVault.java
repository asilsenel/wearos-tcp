package asilsenel.example.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** One saved pairing. All file and AndroidKeyStore operations run on a single worker across activities. */
final class PairingVault {
    private static final String ALIAS = "wear.cmw1.pairing.v1";
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), task -> new Thread(task, "pairing-storage"));
    private final AtomicFile file;

    PairingVault(Context context) {
        file = new AtomicFile(new File(context.getNoBackupFilesDir(), "cmw1.pair"));
    }

    static boolean submit(Runnable work) {
        try { IO.execute(work); return true; }
        catch (RejectedExecutionException full) { return false; }
    }

    private static KeyStore store() throws GeneralSecurityException, IOException {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        return keys;
    }

    private static Key key(boolean create) throws GeneralSecurityException, IOException {
        Key key = store().getKey(ALIAS, null);
        if (key != null) return key;
        if (!create) throw new KeyStoreException("pairing not found");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }

    void save(String endpoint, String token) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        cipher.updateAAD(endpoint.getBytes(StandardCharsets.UTF_8));
        byte[] sealed = cipher.doFinal(token.getBytes(StandardCharsets.US_ASCII));
        if (cipher.getIV().length != 12 || sealed.length != 80) throw new IOException("unexpected record length");
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(cipher.getIV());
            stream.write(sealed);
            file.finishWrite(stream);
        } catch (IOException failure) {
            file.failWrite(stream);
            throw failure;
        }
    }

    String load(String endpoint) throws GeneralSecurityException, IOException {
        byte[] data = new byte[92];
        try (DataInputStream in = new DataInputStream(file.openRead())) {
            in.readFully(data);
            if (in.read() != -1) throw new IOException("invalid record");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, data, 0, 12));
        cipher.updateAAD(endpoint.getBytes(StandardCharsets.UTF_8));
        byte[] plain = cipher.doFinal(data, 12, 80);
        try { return new String(plain, StandardCharsets.US_ASCII); }
        finally { Arrays.fill(plain, (byte) 0); }
    }

    void forget() throws GeneralSecurityException, IOException {
        store().deleteEntry(ALIAS);
        file.delete();
    }
}
