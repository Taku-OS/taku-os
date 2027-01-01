package org.agentos.notebook;

import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import java.security.Key;
import java.security.KeyStoreSpi;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.Security;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.KeySpec;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.KeyGeneratorSpi;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactorySpi;
import javax.crypto.spec.SecretKeySpec;

/** Stands in for the platform's AndroidKeyStore provider, so the production key path runs unchanged on the host. */
public final class HostKeystore extends Provider {
    static final Map<String, SecretKey> KEYS = new HashMap<>();
    public static int level = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT;

    HostKeystore() {
        super("AndroidKeyStore", "1", "host");
        put("KeyStore.AndroidKeyStore", Store.class.getName());
        put("KeyGenerator.AES", Generator.class.getName());
        put("SecretKeyFactory.AES", Factory.class.getName());
    }

    /** Finishes the work a test started, before the next test's application exists: a provider call would reach its library. */
    public static void settle() throws Exception {
        // One piece of work may start the next on another thread, so look again until all of them are quiet.
        for (int i = 0; i < 500 && Thread.getAllStackTraces().entrySet().stream().anyMatch(HostKeystore::working); i++) Thread.sleep(10);
        var backfill = NotebookArrivalIntent.class.getDeclaredField("BACKFILL");
        backfill.setAccessible(true);
        ((java.util.concurrent.ExecutorService) backfill.get(null)).submit(() -> { }).get();
    }

    private static boolean working(Map.Entry<Thread, StackTraceElement[]> thread) {
        return switch (thread.getKey().getName()) {
            case "library-unlocked", "memory-lock" -> true;
            // The store's own queue keeps its thread, which then waits for the next task.
            case "memory-system-settings" -> java.util.Arrays.stream(thread.getValue()).noneMatch(call -> call.getMethodName().equals("getTask"));
            default -> false;
        };
    }

    /** A new phone: no keys, hardware-backed Keystore, nothing cached in the process. */
    public static void reset() throws Exception {
        KEYS.clear();
        level = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT;
        Security.removeProvider("AndroidKeyStore");
        Security.addProvider(new HostKeystore());
        for (var owned : new Object[][]{{LibraryCipher.class, "shared"}, {NotebookStore.class, "sharedCatalog"},
                {NotebookStore.class, "catalogDirectory"}}) {
            var field = ((Class<?>) owned[0]).getDeclaredField((String) owned[1]);
            field.setAccessible(true);
            field.set(null, null);
        }
        // Each test has its own application, so the lock receiver has to be registered again.
        var watching = LibraryAccess.class.getDeclaredField("watching");
        watching.setAccessible(true);
        watching.set(null, false);
        for (String waiting : new String[]{"LOCK_LISTENERS", "WAITING"}) {
            var list = LibraryAccess.class.getDeclaredField(waiting);
            list.setAccessible(true);
            ((java.util.List<?>) list.get(null)).clear();
        }
        // No older Notebook package to import from.
        var transfer = NotebookTransfer.class.getDeclaredField("status");
        transfer.setAccessible(true);
        transfer.set(null, new NotebookTransfer.Status("complete", ""));
    }

    public static final class Generator extends KeyGeneratorSpi {
        private String alias;
        @Override protected void engineInit(SecureRandom random) { throw new UnsupportedOperationException(); }
        @Override protected void engineInit(int size, SecureRandom random) { throw new UnsupportedOperationException(); }
        @Override protected void engineInit(AlgorithmParameterSpec params, SecureRandom random) {
            var spec = (android.security.keystore.KeyGenParameterSpec) params;
            if (!spec.isUnlockedDeviceRequired() || spec.getKeySize() != 256) throw new AssertionError("weak key request");
            alias = spec.getKeystoreAlias();
        }
        @Override protected SecretKey engineGenerateKey() {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            KEYS.put(alias, new SecretKeySpec(key, "AES"));
            return KEYS.get(alias);
        }
    }

    public static final class Factory extends SecretKeyFactorySpi {
        @Override protected KeySpec engineGetKeySpec(SecretKey key, Class<?> type) {
            try {
                var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
                unsafeField.setAccessible(true);
                var info = ((sun.misc.Unsafe) unsafeField.get(null)).allocateInstance(KeyInfo.class);
                var securityLevel = KeyInfo.class.getDeclaredField("mSecurityLevel");
                securityLevel.setAccessible(true);
                securityLevel.set(info, level);
                return (KeySpec) info;
            } catch (ReflectiveOperationException changed) {
                throw new AssertionError(changed);
            }
        }
        @Override protected SecretKey engineGenerateSecret(KeySpec spec) { throw new UnsupportedOperationException(); }
        @Override protected SecretKey engineTranslateKey(SecretKey key) { throw new UnsupportedOperationException(); }
    }

    public static final class Store extends KeyStoreSpi {
        @Override public Key engineGetKey(String alias, char[] password) { return KEYS.get(alias); }
        @Override public boolean engineContainsAlias(String alias) { return KEYS.containsKey(alias); }
        @Override public void engineDeleteEntry(String alias) { KEYS.remove(alias); }
        @Override public boolean engineIsKeyEntry(String alias) { return KEYS.containsKey(alias); }
        @Override public Enumeration<String> engineAliases() { return Collections.enumeration(KEYS.keySet()); }
        @Override public int engineSize() { return KEYS.size(); }
        @Override public void engineLoad(java.io.InputStream stream, char[] password) {}
        @Override public void engineStore(java.io.OutputStream stream, char[] password) {}
        @Override public java.security.cert.Certificate[] engineGetCertificateChain(String alias) { return null; }
        @Override public java.security.cert.Certificate engineGetCertificate(String alias) { return null; }
        @Override public java.util.Date engineGetCreationDate(String alias) { return null; }
        @Override public void engineSetKeyEntry(String alias, Key key, char[] password, java.security.cert.Certificate[] chain) { throw new UnsupportedOperationException(); }
        @Override public void engineSetKeyEntry(String alias, byte[] key, java.security.cert.Certificate[] chain) { throw new UnsupportedOperationException(); }
        @Override public void engineSetCertificateEntry(String alias, java.security.cert.Certificate certificate) { throw new UnsupportedOperationException(); }
        @Override public boolean engineIsCertificateEntry(String alias) { return false; }
        @Override public String engineGetCertificateAlias(java.security.cert.Certificate certificate) { return null; }
    }
}
