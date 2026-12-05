// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * One device-owned BYOK credential, AES-GCM encrypted under an Android Keystore key. Each provider
 * names its own preferences file, Keystore alias and key rules; the value never enters API state.
 */
public class EncryptedKeyStore {
    private final SharedPreferences prefs;
    private final String alias, missingError;
    private final KeyRules rules;

    protected EncryptedKeyStore(Context context, String preferencesName, String alias, KeyRules rules, String missingError) {
        prefs = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE);
        this.alias = alias; this.rules = rules; this.missingError = missingError;
    }

    private SecretKey secret() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore"); store.load(null);
        if (store.containsAlias(alias)) return (SecretKey) store.getKey(alias, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
    public final synchronized boolean hasKey() { return prefs.contains("ciphertext"); }
    public final synchronized void set(String value) throws Exception {
        String key = rules.validate(value);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, secret());
        if (!prefs.edit().putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
            .putString("ciphertext", Base64.encodeToString(cipher.doFinal(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)), Base64.NO_WRAP)).commit())
            throw new java.io.IOException("无法保存凭据");
    }
    public final synchronized String get() throws Exception {
        if (!hasKey()) throw new IllegalStateException(missingError);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, secret(), new GCMParameterSpec(128, Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(prefs.getString("ciphertext", ""), Base64.NO_WRAP)), java.nio.charset.StandardCharsets.UTF_8);
    }
    public final synchronized void clear() throws java.io.IOException {
        if (!prefs.edit().clear().commit()) throw new java.io.IOException("无法移除凭据，请重试");
    }
}
