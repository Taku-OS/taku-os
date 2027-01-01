package org.agentos.notebook;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Process-local state for the current Android user. Only the importer may touch a pending target. */
final class NotebookTransfer {
    private static final Uri SOURCE = Uri.parse("content://org.agentos.notebook.transfer");
    private static final String PACKAGE = "org.agentos.notebook";
    private static final String RECEIPT = ".receipt-pending";
    private static final int PROTOCOL = 4;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static Status status;
    /** @param oldCopy why the old package still keeps its plain library, or empty */
    record Status(String state, String error, String oldCopy) {
        Status(String state, String error) { this(state, error, ""); }
    }

    static synchronized Status start(Context context, File target, boolean retry) {
        if (status != null && !(retry && status.state.equals("failed"))) return status;
        if (!"org.agentos.memory".equals(context.getPackageName())) return new Status("complete", "");
        status = new Status("pending", "");
        // Importing encrypts the library, which needs the key of an unlocked phone.
        LibraryAccess.whenReadable(context, WORKER, () -> importLibrary(context, target));
        return status;
    }

    private static void importLibrary(Context context, File target) {
        Status result;
        NotebookStore store = new NotebookStore(context);
        try {
            migrate(context, target);
            store.openTransferredCatalog();
            result = new Status("complete", "");
        } catch (IOException | RuntimeException e) {
            // The old library is untouched and the move can start over, so this stays pending instead of failing.
            if (LibraryAccess.refused(e)) {
                LibraryAccess.whenReadable(context, WORKER, () -> importLibrary(context, target));
                return;
            }
            if (LibraryCipher.KEY_UNAVAILABLE.equals(e.getMessage())) {
                LibraryAccess.afterUnlock(context, WORKER, () -> importLibrary(context, target));
                return;
            }
            String reason = e.getMessage();
            result = new Status("failed", reason != null && reason.matches("(NOTEBOOK|LIBRARY)_[A-Z_]+")
                    ? reason : "NOTEBOOK_TRANSFER_FAILED");
        }
        synchronized (NotebookTransfer.class) { status = result; }
        context.getContentResolver().notifyChange(NotebookStore.URI, null);
        if (result.state.equals("complete")) confirmSealed(context, store);
    }

    private static void migrate(Context context, File target) throws IOException {
        var pm = context.getPackageManager();
        var source = pm.resolveContentProvider(SOURCE.getAuthority(), 0);
        File pending = new File(target, RECEIPT);
        File staging = new File(target.getParentFile(), "notebook-transfer");
        if (source == null) {
            try {
                pm.getApplicationInfo(PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES);
            } catch (PackageManager.NameNotFoundException absent) {
                // Standalone development installs without any previous Notebook package.
                if (!pending.exists() && !staging.exists()) return;
            }
            throw new IOException("NOTEBOOK_BRIDGE_REQUIRED");
        }
        if (!PACKAGE.equals(source.packageName) ||
                pm.checkSignatures(PACKAGE, context.getPackageName()) != PackageManager.SIGNATURE_MATCH)
            throw new IOException("NOTEBOOK_UNTRUSTED_TRANSFER");
        var resolver = context.getContentResolver();
        var receipt = resolver.call(SOURCE, "status", null, null);
        if (receipt == null) throw new IOException("NOTEBOOK_TRANSFER_UNAVAILABLE");
        if (receipt.getInt("protocol") != PROTOCOL) throw new IOException("NOTEBOOK_BRIDGE_REQUIRED");
        boolean done = receipt.getBoolean("done");
        if (done) {
            if (NotebookCatalog.version(target) != 0) {
                Files.deleteIfExists(pending.toPath());
                return;
            }
            // Opening it now would start an empty library in place of the one that was moved.
            if (receipt.getBoolean("sealed") || !receipt.getBoolean("plainCopy"))
                throw new IOException(new File(target, "catalog.db").exists() ? "NOTEBOOK_LIBRARY_DAMAGED" : "NOTEBOOK_LIBRARY_MISSING");
        }
        // From here on the source is known to be whole, so nothing in staging is an only copy.
        try {
            LibraryCipher.get(context).requireKey();
            if (done) {
                // The move starts over. Images without a catalog are not ours to throw away.
                if (target.exists()) Files.move(target.toPath(),
                        new File(target.getParentFile(), "notebook-without-catalog-" + System.currentTimeMillis()).toPath());
            } else if (pending.exists()) {
                // Crash between installation and acknowledgement. This directory has never
                // accepted writes. Rebuild its SQLite state from the still-frozen source.
                Files.move(target.toPath(), staging.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } else if (target.exists()) {
                throw new IOException("NOTEBOOK_TARGET_ALREADY_EXISTS");
            }
            install(context, resolver, staging, target);
        } finally {
            // Installed, it is gone already. Otherwise it holds plain text. Only a killed process leaves it, for the next start.
            discard(staging);
        }
        var acknowledged = resolver.call(SOURCE, "complete", null, null);
        if (acknowledged == null || !acknowledged.getBoolean("done")) throw new IOException("NOTEBOOK_RECEIPT_FAILED");
        Files.delete(pending.toPath());
    }

    private static void install(Context context, ContentResolver resolver, File staging, File target) throws IOException {
        Files.createDirectories(staging.toPath());
        File validating = new File(staging, RECEIPT);
        if (validating.exists()) {
            for (String suffix : new String[]{"", "-journal", "-wal", "-shm"})
                Files.deleteIfExists(new File(staging, "catalog.db" + suffix).toPath());
            Files.delete(validating.toPath());
        }
        copyInventory(resolver, staging);
        Files.createFile(validating.toPath());
        NotebookStore.validateTransfer(context, staging);
        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        // Open at the installed path too. Never expose the catalog before acknowledging it.
        // The verified files moved atomically. Only SQLite needs reopening.
        NotebookStore.validateTransfer(context, target);
    }

    private static void discard(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) discard(child);
        if (file.exists() && !file.delete()) android.util.Log.w("NotebookTransfer", "Plain staging copy remains");
    }

    /** The digest of the old package's manifest, once the library in use is known to hold everything it lists. */
    private static String proveTransferred(ContentResolver resolver, NotebookStore store) throws IOException {
        byte[] manifest;
        try (var stream = resolver.openInputStream(SOURCE.buildUpon().appendPath("manifest").build())) {
            if (stream == null) throw new IOException("NOTEBOOK_MANIFEST_UNAVAILABLE");
            manifest = stream.readAllBytes();
        }
        store.requireAll(manifest);
        return NotebookStore.digest(manifest);
    }

    /**
     * The second receipt, and the only one that lets the old package delete its plain copy. It carries the manifest the
     * library was checked against, which the old package computes again. Anything less keeps the old copy and its reason.
     * The library is already usable meanwhile; a change or a lock during the check only postpones the receipt.
     */
    static void confirmSealed(Context context, NotebookStore store) {
        if (context.getPackageManager().resolveContentProvider(SOURCE.getAuthority(), 0) == null) return;
        var resolver = context.getContentResolver();
        try {
            var receipt = resolver.call(SOURCE, "status", null, null);
            if (receipt == null || receipt.getInt("protocol") != PROTOCOL || !receipt.getBoolean("done")
                    || receipt.getBoolean("sealed") || !receipt.getBoolean("plainCopy")) return;
            resolver.call(SOURCE, "sealed", proveTransferred(resolver, store), null);
            kept("");
        } catch (IOException | RuntimeException unproven) {
            String reason = LibraryAccess.code(unproven);
            android.util.Log.w("NotebookTransfer", "Old plain copy is still present: " + reason);
            kept(reason);
            if (LibraryAccess.refused(unproven)) LibraryAccess.whenReadable(context, WORKER, () -> confirmSealed(context, store));
            else if (NotebookStore.CHANGED_DURING_CHECK.equals(reason) || LibraryCipher.KEY_UNAVAILABLE.equals(reason))
                LibraryAccess.afterUnlock(context, WORKER, () -> confirmSealed(context, store));
        }
    }

    private static synchronized void kept(String reason) {
        if (status != null) status = new Status(status.state, status.error, reason);
    }

    private static void copyInventory(ContentResolver resolver, File staging) throws IOException {
        try (var stream = resolver.openInputStream(SOURCE.buildUpon().appendPath("inventory").build())) {
            if (stream == null) throw new IOException("NOTEBOOK_TRANSFER_UNAVAILABLE");
            var in = new DataInputStream(new BufferedInputStream(stream));
            byte[] buffer = new byte[65536];
            for (String name; !(name = in.readUTF()).isEmpty();) {
                if (!name.matches("catalog[.]db(-journal|-wal)?|[0-9a-f]{64}/(original|entry[.]json)"))
                    throw new IOException("NOTEBOOK_INVALID_FILE");
                long length = in.readLong();
                File file = new File(staging, name);
                if (file.isFile() && file.length() == length) continue;
                Files.createDirectories(file.getParentFile().toPath());
                File partial = new File(file.getPath() + ".part");
                Uri uri = SOURCE.buildUpon().appendPath(name).build();
                var fd = resolver.openFileDescriptor(uri, "r");
                if (fd == null) throw new IOException("NOTEBOOK_TRANSFER_UNAVAILABLE");
                try (var input = new ParcelFileDescriptor.AutoCloseInputStream(fd);
                     var output = new FileOutputStream(partial, partial.length() < length)) {
                    long offset = output.getChannel().size();
                    input.getChannel().position(offset);
                    for (long remaining = length - offset; remaining > 0;) {
                        int n = input.read(buffer, 0, (int)Math.min(remaining, buffer.length));
                        if (n < 0) throw new EOFException("NOTEBOOK_TRANSFER_INTERRUPTED");
                        output.write(buffer, 0, n);
                        remaining -= n;
                    }
                    output.getFD().sync();
                }
                Files.move(partial.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
            }
        }
    }
}
