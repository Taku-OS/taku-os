package org.agentos.notebook;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Field encryption shared by the Notebook and Memory libraries. A random data key, wrapped by the user's hardware key,
 * seals every value with AES-256-GCM, a new IV and its position as associated data, so a ciphertext cannot be moved to
 * another row or column. The unwrapped key and decrypted values live in memory only while the phone is unlocked.
 */
public final class LibraryCipher {
    private static final int VERSION = 1, IV = 12, TAG = 16, CACHE_ENTRIES = 2048, CACHE_VALUE = 32_768;
    private static final long CHECK_NANOS = 100_000_000L;
    private static LibraryCipher shared;

    private final File wrapped, issued;
    private final KeyBackend keys;
    private final BooleanSupplier readable;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, String> opened = new LinkedHashMap<>(256, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > CACHE_ENTRIES; }
    };
    private SecretKeySpec data, index;
    private long checked;

    public static synchronized LibraryCipher get(Context context) {
        if (shared == null) {
            Context app = context.getApplicationContext();
            shared = new LibraryCipher(app.getNoBackupFilesDir(), new HardwareKeys(), () -> LibraryAccess.readable(app));
            LibraryAccess.onLock(app, shared::clear);
        }
        return shared;
    }

    LibraryCipher(File directory, KeyBackend keys, BooleanSupplier readable) {
        wrapped = new File(directory, "library.key");
        issued = new File(directory, "library.key-issued");
        this.keys = keys;
        this.readable = readable;
    }

    /**
     * The key as the next start of the phone will find it: unwrapped from disk again, whatever this process still holds.
     * A missing or unusable file is an error here and never a reason to issue a key. Clear it after use.
     */
    LibraryCipher fromDisk() {
        LibraryAccess.requireReadable(readable);
        if (!wrapped.isFile()) throw new IllegalStateException("LIBRARY_KEY_MISSING");
        LibraryCipher stored = new LibraryCipher(wrapped.getParentFile(), keys, readable);
        stored.key();
        return stored;
    }

    /** Drops the data key and every decrypted value. The next permitted use unwraps the key again. */
    public synchronized void clear() {
        data = index = null;
        opened.clear();
        checked = 0;
    }

    /** Fails here if this phone cannot encrypt, before a caller writes anything that only encryption may leave behind. */
    void requireKey() { unlock(); }

    private synchronized void unlock() {
        long now = System.nanoTime();
        if (data != null && now - checked < CHECK_NANOS) return;
        if (!readable.getAsBoolean()) {
            clear();
            throw new LibraryAccess.LockedException();
        }
        checked = now;
        if (data != null) return;
        byte[] key = null;
        try {
            key = wrapped.isFile() ? keys.unwrap(Files.readAllBytes(wrapped.toPath())) : issue();
            if (key.length != 64) throw new GeneralSecurityException("LIBRARY_KEY_INVALID");
            data = new SecretKeySpec(key, 0, 32, "AES");
            index = new SecretKeySpec(key, 32, 32, "HmacSHA256");
        } catch (GeneralSecurityException | IOException | RuntimeException failure) {
            throw unavailable(failure);
        } finally {
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    static final String KEY_UNAVAILABLE = "LIBRARY_KEY_UNAVAILABLE";

    private static IllegalStateException unavailable(Exception failure) {
        String reason = failure.getMessage();
        return new IllegalStateException(reason != null && reason.matches("LIBRARY_[A-Z_]+") ? reason
                : KEY_UNAVAILABLE, failure);
    }

    /** One key per user, ever. Once issued, a missing file means lost content, never a reason to start a new library. */
    private byte[] issue() throws GeneralSecurityException, IOException {
        if (issued.exists()) throw new GeneralSecurityException("LIBRARY_KEY_MISSING");
        byte[] key = new byte[64];
        random.nextBytes(key);
        File pending = new File(wrapped.getPath() + ".new");
        try (var out = new FileOutputStream(pending)) {
            out.write(keys.wrap(key));
            out.getFD().sync();
        }
        Files.move(pending.toPath(), wrapped.toPath(), StandardCopyOption.ATOMIC_MOVE);
        try (var out = new FileOutputStream(issued)) { out.getFD().sync(); }
        return key;
    }

    public byte[] seal(String place, byte[] plain) {
        SecretKeySpec key = key();
        byte[] iv = new byte[IV];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG * 8, iv));
            cipher.updateAAD(place(place));
            byte[] out = new byte[1 + IV + cipher.getOutputSize(plain.length)];
            out[0] = VERSION;
            System.arraycopy(iv, 0, out, 1, IV);
            cipher.doFinal(plain, 0, plain.length, out, 1 + IV);
            return out;
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("LIBRARY_ENCRYPT_FAILED", failure);
        }
    }

    public byte[] open(String place, byte[] sealed) {
        SecretKeySpec key = key();
        if (sealed.length < 1 + IV + TAG || sealed[0] != VERSION) throw new IllegalStateException("LIBRARY_CONTENT_DAMAGED");
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG * 8, sealed, 1, IV));
            cipher.updateAAD(place(place));
            return cipher.doFinal(sealed, 1 + IV, sealed.length - 1 - IV);
        } catch (GeneralSecurityException tampered) {
            throw new IllegalStateException("LIBRARY_CONTENT_DAMAGED", tampered);
        }
    }

    public String sealText(String place, String plain) {
        return HexFormat.of().formatHex(seal(place, plain.getBytes(StandardCharsets.UTF_8)));
    }

    public String openText(String place, String sealed) {
        return new String(open(place, HexFormat.of().parseHex(sealed)), StandardCharsets.UTF_8);
    }

    /** A keyed fingerprint for equality lookups. Without the data key it cannot be matched against guessed text. */
    public String blind(String value) {
        SecretKeySpec key;
        synchronized (this) { unlock(); key = index; }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("LIBRARY_ENCRYPT_FAILED", failure);
        }
    }

    private synchronized SecretKeySpec key() {
        unlock();
        return data;
    }

    private static byte[] place(String place) { return (place + "|" + VERSION).getBytes(StandardCharsets.UTF_8); }

    /** SQL functions behind {@link SealedTables}. Values cross as hex: JNI strings are not plain UTF-8. */
    void register(SQLiteDatabase database) {
        database.setCustomScalarFunction("library_seal", argument -> {
            int split = argument.lastIndexOf('|');
            return HexFormat.of().formatHex(seal(argument.substring(0, split),
                    HexFormat.of().parseHex(argument, split + 1, argument.length())));
        });
        database.setCustomScalarFunction("library_open", argument -> {
            synchronized (this) {
                unlock();
                String known = opened.get(argument);
                if (known != null) return known;
            }
            int split = argument.lastIndexOf('|');
            String plain = HexFormat.of().formatHex(open(argument.substring(0, split),
                    HexFormat.of().parseHex(argument, split + 1, argument.length())));
            // A lock may have cleared the key while this value was being decrypted.
            if (plain.length() <= CACHE_VALUE) synchronized (this) { if (data != null) opened.put(argument, plain); }
            return plain;
        });
    }
}
