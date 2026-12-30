package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The production attachment sweep: unreferenced stale files go, referenced ones stay, and their
 * storage is freed after the composer lock is released, so drafts stay readable meanwhile.
 */
public final class ComposerAttachmentsSweepTest {
    private static final long OLD = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(100);

    public static void main(String[] args) throws Exception {
        Path files = Files.createTempDirectory("composer-sweep");
        try {
            Context context = new Context(files.toFile());
            SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
            File folder = Files.createDirectories(files.resolve("composer-attachments")).toFile();
            testNewTaskPreview(context, prefs, folder);
            File leftover = new File(Files.createDirectories(files.resolve("composer-attachments/.sweep")).toFile(), UUID.randomUUID().toString());
            File unreferenced = file(folder, UUID.randomUUID().toString(), OLD);
            File referenced = file(folder, UUID.randomUUID().toString(), OLD);
            File recent = file(folder, UUID.randomUUID().toString(), System.currentTimeMillis());
            File screenshot = file(folder, "screen-" + UUID.randomUUID() + ".png", OLD);
            Files.write(leftover.toPath(), new byte[]{1});
            String thread = UUID.randomUUID().toString();
            check(prefs.edit().putString(ComposerPreferences.INSTANCE.key(thread, "attachments"),
                    new JSONArray().put(new JSONObject().put("path", referenced.getPath())).toString()).commit(), "reference an attachment");

            var freedUnlocked = new AtomicReference<Boolean>();
            var draftRead = new AtomicReference<Throwable>();
            var freed = new java.util.ArrayList<String>();
            ComposerAttachments.sweep(context, condemned -> {
                freedUnlocked.set(!Thread.holdsLock(ComposerPreferences.class));
                Thread reader = new Thread(() -> {
                    try { ComposerState.read(prefs, thread); } catch (Throwable failure) { draftRead.set(failure); }
                });
                reader.start();
                try { reader.join(2000); } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                if (reader.isAlive()) draftRead.set(new AssertionError("composer/read waited for the sweep"));
                freed.add(condemned.getName());
                condemned.delete();
                return kotlin.Unit.INSTANCE;
            });
            check(freed.equals(java.util.List.of(unreferenced.getName())), "only the unreferenced stale file is freed: " + freed);
            check(Boolean.TRUE.equals(freedUnlocked.get()), "storage is freed outside the composer lock");
            check(draftRead.get() == null, "the draft stays readable while the sweep frees storage: " + draftRead.get());
            check(!unreferenced.exists() && !new File(folder, ".sweep/" + unreferenced.getName()).exists(), "the unreferenced file is gone");
            check(referenced.isFile() && recent.isFile() && screenshot.isFile(), "referenced, recent and screenshot files stay");
            check(!leftover.exists(), "files an earlier sweep left out of place are deleted");
            testSidekickImages(context, prefs, folder);
        } finally {
            try (var paths = Files.walk(files)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS ComposerAttachmentsSweepTest: unreferenced stale files freed outside the composer lock, Sidekick root fallback and image retention");
    }

    private static void testSidekickImages(Context context, SharedPreferences prefs, File fallback) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8, 4, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", bytes);
        var shared = new File(TaskRuntime.ROOT, "composer-attachments");
        check(!shared.exists(), "no shared runtime yet");
        File expired = sidekickImage(context, bytes);
        check(expired.getParentFile().equals(fallback) && !shared.exists(), "fallback must not create a runtime directory");
        File kept = sidekickImage(context, bytes);
        File sent = sidekickImage(context, bytes);
        check(expired.setLastModified(OLD) && kept.setLastModified(OLD), "age the fallback copies");
        check(sent.setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)), "age a sent image");
        check(prefs.edit().putString("saved-draft", new JSONObject().put("path", kept.getPath()).toString()).commit(),
                "pin the old copy");
        check(shared.mkdir(), "install shared runtime");
        File next = sidekickImage(context, bytes);
        check(next.getParentFile().equals(shared), "use shared runtime when available");
        check(!expired.exists() && kept.exists() && sent.exists(), "sweep old fallback copies, preserving references and sent images");
        check(next.setLastModified(OLD), "age shared image");
        File fresh = sidekickImage(context, bytes);
        check(!next.exists() && fresh.isFile(), "Sidekick-only traffic sweeps expired shared copies");
    }

    private static File sidekickImage(Context context, java.io.ByteArrayOutputStream bytes) throws Exception {
        var item = ComposerAttachments.INSTANCE.sidekickImage(context, "image/png",
                new java.io.ByteArrayInputStream(bytes.toByteArray()));
        return new File(item.getString("path"));
    }

    private static void testNewTaskPreview(Context context, SharedPreferences prefs, File folder) throws Exception {
        File photo = new File(folder, UUID.randomUUID() + ".jpg");
        var image = new java.awt.image.BufferedImage(32, 24, java.awt.image.BufferedImage.TYPE_INT_RGB);
        javax.imageio.ImageIO.write(image, "jpg", photo);
        ComposerState.addAttachment(prefs, ComposerPreferences.NEW_TASK, "", new JSONObject()
                .put("name", "Photo").put("path", photo.getPath()).put("mime", "image/jpeg"));
        byte[] preview = ComposerAttachments.thumbnail(context, ComposerPreferences.NEW_TASK, photo.getName());
        check(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(preview)).getWidth() == 32, "New task preview");
        try {
            ComposerAttachments.thumbnail(context, "", photo.getName());
            throw new AssertionError("Home must not read the New task photo");
        } catch (Exception expected) {
            check("ATTACHMENT_UNAVAILABLE".equals(expected.getMessage()), "different draft slot");
        }
    }

    private static File file(File folder, String name, long modified) throws Exception {
        File file = new File(folder, name);
        Files.write(file.toPath(), new byte[]{1});
        check(file.setLastModified(modified), "set " + name + " modified time");
        return file;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
