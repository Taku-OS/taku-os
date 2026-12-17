package ai.taku.lab.claw;

import android.app.Activity;
import android.content.Intent;
import java.net.*;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.widget.TextView;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** DUMP-gated, one-shot import of a verified local game. No network access or publishing here. */
public final class ImportActivity extends Activity {
    private static final String TAG = "ClawLab";
    private static final int MAX_HTML = 136314880;
    private static final ExecutorService IMPORTS = Executors.newSingleThreadExecutor();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent request = getIntent();
        String owner = request.getStringExtra("owner");
        String channel = request.getStringExtra("channel");
        String sha = request.getStringExtra("sha256");
        boolean web = "ai.taku.lab.claw.IMPORT_WEB".equals(request.getAction());
        // DUMP-protected system import only. This requests a review, never consent.
        boolean review = WebBundle.requestReview(web, request.getBooleanExtra("review",false), state != null,
                (request.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0);
        if ((!web && !"ai.taku.lab.claw.IMPORT".equals(request.getAction()))
                || owner == null || !owner.matches(Works.HEX)
                || channel == null || !channel.matches("[a-f0-9]{64}")
                || sha == null || !sha.matches("[a-f0-9]{64}")) {
            Log.w(TAG, "import rejected: invalid arguments");
            finish();
            return;
        }
        TextView wait = new TextView(this);
        wait.setGravity(Gravity.CENTER);
        wait.setText("Opening Claw Club…");
        setContentView(wait);
        IMPORTS.execute(() -> {
            try {
                Library library = new Library(this, owner);
                if (web && !Library.hasProvider(this)) throw new SecurityException();
                if (Library.hasProvider(this)) library.verify();
                receive(library, channel, sha, request.getIntExtra("port",-1), web);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    startActivity(new Intent().setClassName(this, "ai.taku.lab.claw.MainActivity")
                            .putExtra("owner", owner).putExtra("sha", sha).putExtra("share", review)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
                    finish();
                });
            } catch (Exception failure) {
                // Neither the Intent, channel, digest, user content nor filesystem paths belong in logs.
                Log.e(TAG, "import failed: " + failure.getClass().getSimpleName()+" "+failure.getStackTrace()[0]);
                runOnUiThread(() -> {
                    if (!AccountHelp.show(this, failure, true)) finish();
                });
            }
        });
    }

    private void receive(Library library, String channel, String sha, int port, boolean web) throws Exception {
        if(port<1024||port>65535)throw new SecurityException();
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),port),4000);
            socket.getOutputStream().write(channel.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.setSoTimeout(15000);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int size = in.readInt();
            if (size <= 0 || size > (web ? 99 * 1048576 : MAX_HTML)) throw new InvalidLength();
            File folder = library.root;
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException();
            File temp = File.createTempFile("claw-", ".tmp", folder);
            try {
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                long end = SystemClock.elapsedRealtime() + 30000;
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    byte[] buffer = new byte[65536];
                    while (size > 0) {
                        if (SystemClock.elapsedRealtime() >= end) throw new java.net.SocketTimeoutException();
                        int n = in.read(buffer, 0, Math.min(buffer.length, size));
                        if (n <= 0) throw new java.io.EOFException();
                        hash.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                        size -= n;
                    }
                    out.getFD().sync();
                }
                StringBuilder actual = new StringBuilder(64);
                for (byte b : hash.digest()) actual.append(Integer.toHexString((b & 255) + 256).substring(1));
                if (!sha.contentEquals(actual)) throw new DigestMismatch();
                WebBundle.Info info = web ? WebBundle.inspect(temp, library.owner) : null;
                if (web) library.verify();
                File target = new File(folder, sha + (web ? WebBundle.EXT : ".html"));
                Files.move(temp.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                library.imported(sha, info);
                socket.getOutputStream().write(1);
                socket.getOutputStream().flush();
            } finally {
                if (temp.exists() && !temp.delete()) Log.w(TAG, "import temp cleanup failed");
            }
        }
    }

    private static final class InvalidLength extends IOException {}
    private static final class DigestMismatch extends IOException {}
}
