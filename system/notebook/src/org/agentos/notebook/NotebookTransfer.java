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
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static Status status;
    record Status(String state, String error) {}

    static synchronized Status start(Context context, File target, boolean retry) {
        if (status != null && !(retry && status.state.equals("failed"))) return status;
        if (!"org.agentos.memory".equals(context.getPackageName())) return new Status("complete", "");
        status = new Status("pending", "");
        // Importing encrypts the library, which needs the key of an unlocked phone.
        LibraryAccess.whenReadable(context, () -> importLater(context, target));
        return status;
    }

    private static void importLater(Context context, File target) {
        WORKER.execute(() -> {
            Status result;
            NotebookStore store = new NotebookStore(context);
            try {
                migrate(context, target);
                store.openTransferredCatalog();
                result = new Status("complete", "");
            } catch (IOException | RuntimeException e) {
                // Every stage resumes and the old library is untouched, so this stays pending instead of failing.
                if (LibraryAccess.refused(e)) {
                    LibraryAccess.whenReadable(context, () -> importLater(context, target));
                    return;
                }
                if (LibraryCipher.KEY_UNAVAILABLE.equals(e.getMessage())) {
                    LibraryAccess.afterUnlock(context, () -> importLater(context, target));
                    return;
                }
                String reason = e.getMessage();
                result = new Status("failed", reason != null && reason.matches("(NOTEBOOK|LIBRARY)_[A-Z_]+")
                        ? reason : "NOTEBOOK_TRANSFER_FAILED");
            }
            synchronized (NotebookTransfer.class) { status = result; }
            context.getContentResolver().notifyChange(NotebookStore.URI, null);
            if (result.state.equals("complete")) confirmSealed(context, store);
        });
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
        if (receipt.getBoolean("done")) {
            Files.deleteIfExists(pending.toPath());
            return;
        }
        if (receipt.getInt("protocol") != 3) throw new IOException("NOTEBOOK_BRIDGE_REQUIRED");
        if (pending.exists()) {
            // Crash between installation and acknowledgement. This directory has never
            // accepted writes. Rebuild its SQLite state from the still-frozen source.
            Files.move(target.toPath(), staging.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } else if (target.exists()) {
            throw new IOException("NOTEBOOK_TARGET_ALREADY_EXISTS");
        }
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
        var done = resolver.call(SOURCE, "complete", null, null);
        if (done == null || !done.getBoolean("done")) throw new IOException("NOTEBOOK_RECEIPT_FAILED");
        Files.delete(pending.toPath());
    }

    /**
     * The second receipt, and the only one that lets the old package delete its plain copy: the encrypted library is the
     * one in use and every image in it opens and matches. Anything less keeps the old copy, and the next start asks again.
     * The library is already usable meanwhile; an entry purged during the check only postpones the receipt.
     */
    static void confirmSealed(Context context, NotebookStore store) {
        if (context.getPackageManager().resolveContentProvider(SOURCE.getAuthority(), 0) == null) return;
        var resolver = context.getContentResolver();
        try {
            var receipt = resolver.call(SOURCE, "status", null, null);
            if (receipt == null || receipt.getInt("protocol") != 3 || !receipt.getBoolean("done")
                    || !receipt.getBoolean("plainCopy")) return;
            store.verifyTransferred();
            resolver.call(SOURCE, "sealed", null, null);
        } catch (IOException | RuntimeException unavailable) {
            android.util.Log.w("NotebookTransfer", "Old plain copy is still present: " + LibraryAccess.code(unavailable));
            if (LibraryAccess.refused(unavailable))
                LibraryAccess.whenReadable(context, () -> WORKER.execute(() -> confirmSealed(context, store)));
        }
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
