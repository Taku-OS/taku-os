package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONArray;

/**
 * What a phone tool may carry off the device without the user's say.
 *
 * <p>A read-only ("observation") tool runs in read-only conversations and without an approval card in
 * ask conversations. A tool that sends text the model wrote to a network service is never one, whatever
 * it returns: the text can hold anything the conversation has seen. {@link #sendsModelText} names them;
 * NativeBridge treats them as actions, so a read-only conversation refuses them and an ask conversation
 * shows the card.
 *
 * <p>{@code fetch_card_image} stays an observation so read-only cards can show a picture, but the address
 * it fetches is the model's choice. Once a conversation has read anything from the phone or a connected
 * app (location, app usage, the screen, memories, mail), it may hold the user's data, and a read-only
 * conversation then no longer fetches. Every phone tool counts as such a read except
 * {@link #PUBLIC_RESULTS}, so a new reader is covered without being listed. Kept across restarts, as the
 * conversation is.
 */
final class OffDevicePolicy {
    /**
     * Tools that send a model-written query, question or link to a cloud service: video analysis, and the
     * searches that go through Taku Workers to SerpAPI.
     */
    private static final Set<String> MODEL_TEXT = Set.of("understand_video", "public_discussion", "shopping_compare");
    /** Tools whose result holds nothing of the user's: rules, a picture reference, provider status. */
    private static final Set<String> PUBLIC_RESULTS = Set.of("card_layout_guide", "fetch_card_image", "crop_card_image",
            "video_provider_status");
    /** At most this many conversations are remembered; the oldest is forgotten first. */
    static final int MAX_THREADS = 512;

    private static volatile OffDevicePolicy shared;

    private final File directory;
    /** Guarded by {@code this}; null until first read from {@code threads.json}. */
    private LinkedHashSet<String> threads;

    OffDevicePolicy(File directory) { this.directory = directory; }

    /** The broker's record, {@code /data/local/agentos/private-reads}. */
    static OffDevicePolicy shared() {
        OffDevicePolicy current = shared;
        if (current == null) {
            synchronized (OffDevicePolicy.class) {
                current = shared;
                if (current == null) shared = current = new OffDevicePolicy(new File("/data/local/agentos/private-reads"));
            }
        }
        return current;
    }

    /** Host tests keep the record in their own directory. */
    static void useForTest(OffDevicePolicy policy) { shared = policy; }

    static boolean sendsModelText(String tool) { return matches(tool, MODEL_TEXT); }

    /** Whether running this tool may put the user's data in the conversation. */
    static boolean readsPrivateData(String tool) { return !matches(tool, PUBLIC_RESULTS); }

    private static boolean matches(String tool, Set<String> names) {
        for (String name : names) if (NativeBridge.matchesTool(tool, name)) return true;
        return false;
    }

    /** Remembers that this conversation ran a tool that may have returned the user's data. */
    synchronized void recordPrivateRead(String thread) {
        if (thread.isEmpty()) return;
        LinkedHashSet<String> known = threadsLocked();
        if (!known.add(thread)) return;
        while (known.size() > MAX_THREADS) known.remove(known.iterator().next());
        try {
            write(new JSONArray(known).toString());
        } catch (IOException unwritable) {
            // Still remembered until the broker restarts.
        }
    }

    /** Whether {@link #recordPrivateRead} was called for this conversation. */
    synchronized boolean holdsPrivateData(String thread) { return threadsLocked().contains(thread); }

    private LinkedHashSet<String> threadsLocked() {
        if (threads == null) {
            threads = new LinkedHashSet<>();
            try {
                File file = new File(directory, "threads.json");
                if (file.isFile()) {
                    JSONArray saved = new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                    for (int i = 0; i < saved.length(); i++) if (!saved.optString(i).isEmpty()) threads.add(saved.optString(i));
                }
            } catch (Exception unreadable) {
                // A damaged file starts the record again.
            }
        }
        return threads;
    }

    /** Replaces the owner-only record in one step. */
    private void write(String text) throws IOException {
        Path root = directory.toPath();
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX test file systems.
        }
        Path temp = Files.createTempFile(root, ".write-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX test file systems.
            }
            Files.write(temp, text.getBytes(StandardCharsets.UTF_8));
            Files.move(temp, root.resolve("threads.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
