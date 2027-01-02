package org.agentos.notebook;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;

/** Key-encryption key of the current Android user. Anything Keystore does not report as hardware is refused. */
final class HardwareKeys implements KeyBackend {
    private static final String STORE = "AndroidKeyStore";
    private static final String ALIAS = "org.agentos.memory.kek.v1";
    private static final byte[] PURPOSE = "org.agentos.memory|data-key|1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    @Override public byte[] wrap(byte[] dataKey) throws GeneralSecurityException {
        KeyStore store = store();
        SecretKey key = (SecretKey) store.getKey(ALIAS, null);
        if (key == null) key = create();
        if (!hardware(key)) {
            store.deleteEntry(ALIAS);
            throw new GeneralSecurityException("LIBRARY_HARDWARE_KEY_REQUIRED");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(PURPOSE);
        byte[] body = cipher.doFinal(dataKey), iv = cipher.getIV();
        byte[] wrapped = Arrays.copyOf(iv, iv.length + body.length);
        System.arraycopy(body, 0, wrapped, iv.length, body.length);
        return wrapped;
    }

    @Override public byte[] unwrap(byte[] wrapped) throws GeneralSecurityException {
        SecretKey key = (SecretKey) store().getKey(ALIAS, null);
        if (key == null) throw new GeneralSecurityException("LIBRARY_KEY_MISSING");
        if (!hardware(key)) throw new GeneralSecurityException("LIBRARY_HARDWARE_KEY_REQUIRED");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, wrapped, 0, 12));
        cipher.updateAAD(PURPOSE);
        return cipher.doFinal(wrapped, 12, wrapped.length - 12);
    }

    private static KeyStore store() throws GeneralSecurityException {
        try {
            KeyStore store = KeyStore.getInstance(STORE);
            store.load(null);
            return store;
        } catch (IOException unavailable) {
            throw new GeneralSecurityException("LIBRARY_KEYSTORE_UNAVAILABLE", unavailable);
        }
    }

    private static boolean hardware(SecretKey key) throws GeneralSecurityException {
        var info = (KeyInfo) SecretKeyFactory.getInstance(key.getAlgorithm(), STORE).getKeySpec(key, KeyInfo.class);
        int level = info.getSecurityLevel();
        return level == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
                || level == KeyProperties.SECURITY_LEVEL_STRONGBOX;
    }

    private static SecretKey create() throws GeneralSecurityException {
        try {
            return create(true);
        } catch (StrongBoxUnavailableException noSecureElement) {
            return create(false);
        }
    }

    private static SecretKey create(boolean strongBox) throws GeneralSecurityException {
        var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).setUnlockedDeviceRequired(true)
                .setIsStrongBoxBacked(strongBox).build());
        return generator.generateKey();
    }
}
