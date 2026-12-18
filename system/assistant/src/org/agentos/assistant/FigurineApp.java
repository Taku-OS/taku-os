package org.agentos.assistant;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.agentos.lab.LocalAppUpload;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A figurine app the app kit packaged into READY without installing it. The chat's figurine card
 * is the way to it; the island reminds the user once, best effort, unless Home claims the island
 * for its own completion card first. Every entry goes through [VIEWS]: an installed app opens,
 * otherwise the local app installer shows its approval card and the app opens once installed. As
 * with a menu app, the installer gets what the app kit built: its approval card, signing and
 * integrity checks are the trust boundary, and `begin` names the receipt's package so it takes no
 * other. The staged APK goes once the app is installed; a declined or failed install keeps it for
 * another View until the app kit's daily sweep.
 */
final class FigurineApp {
    static final File READY = new File("/data/local/agentos/light-app-lab/figurine");
    static final String MISSING = "FIGURINE_APP_MISSING";
    static final String UNREADABLE = "FIGURINE_APP_UNREADABLE";
    static final String OPEN_FAILED = "OPEN_FAILED";
    /** A claim the disk did not keep: Home asks again rather than show a card a restart could forget. */
    static final String ISLAND_UNAVAILABLE = "FIGURINE_ISLAND_UNAVAILABLE";
    // The installer's own owner rule. The app kit records the building thread beside the APK.
    private static final Pattern OWNER = Pattern.compile("[a-zA-Z0-9_.:/-]{1,256}");
    /** The Assistant's one guard. Installs take turns on one thread, as the installer accepts one at a time. */
    static final Views VIEWS = new Views(handOffs(), Executors.newSingleThreadExecutor());

    /**
     * What the main thread hands off (the island's View and Dismiss, SystemUI's answer to an
     * expansion): two threads and at most 16 waiting, so a burst of taps never grows without bound.
     */
    private static Executor handOffs() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), task -> {
            Thread thread = new Thread(task, "figurine-views");
            thread.setDaemon(true);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** What the island shows for a figurine: the ready reminder, or why a View the island started failed. */
    record Notice(String title, String body, String view, String dismiss) {
        private static boolean chinese() {
            return Locale.getDefault().getLanguage().startsWith("zh");
        }

        static Notice reminder(String title) {
            if (chinese()) return new Notice(title + " 已就绪", "你的 3D 手办已生成，点击即可查看和打印。", "查看", "关闭");
            return new Notice(title + " is ready", "Your 3D figurine is ready to view and print.", "View", "Dismiss");
        }

        /** [title] null when the app's label cannot be read. A missing app offers no Retry: it cannot help. */
        static Notice failure(String title, String code) {
            boolean zh = chinese();
            String heading = title == null ? (zh ? "手办未能打开" : "Your figurine didn't open")
                    : title + (zh ? " 未能打开" : " didn't open");
            String body = switch (code) {
                case LocalAppUpload.Failure.INSTALLER_BUSY -> zh ? "另一个应用正在安装。" : "Another app is installing.";
                case LocalAppUpload.Failure.APPROVAL_TIMEOUT -> zh ? "安装请求已过期。" : "The install request expired.";
                case LocalAppUpload.Failure.APPROVAL_FAILED -> zh ? "安装请求无法显示。" : "The install request couldn't be shown.";
                case OPEN_FAILED -> zh ? "应用无法打开。" : "The app couldn't be opened.";
                case MISSING -> zh ? "应用已不存在。" : "The app is no longer available.";
                default -> zh ? "安装失败。" : "Installation failed.";
            };
            String retry = MISSING.equals(code) ? null : zh ? "重试" : "Retry";
            return new Notice(heading, body, retry, zh ? "关闭" : "Dismiss");
        }

        JSONObject payload() throws Exception {
            JSONArray actions = new JSONArray();
            if (view != null) actions.put("view");
            return DiningFollowupIsland.payload(title, body, actions.put("dismiss"), view == null ? null : "view");
        }
    }

    /** The package an app declares, its label and its icon as a data: URI (null when it cannot be drawn). */
    record Card(String packageName, String title, String cover) {}

    /** What a card was read from: the installed app's version, or the staged [apk]'s size, time and file. */
    record Source(File apk, String version) {
        /** The staged APK's identity; null unless it is a regular file, never a link. */
        static Source staged(File apk) {
            try {
                BasicFileAttributes file = Files.readAttributes(apk.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!file.isRegularFile()) return null;
                return new Source(apk, file.size() + "/" + file.lastModifiedTime().to(TimeUnit.NANOSECONDS) + "/" + file.fileKey());
            } catch (IOException absent) {
                return null;
            }
        }
    }

    /** The Android side: island notices, app labels and icons, the installer and the launcher. */
    interface Host {
        /** The card [apk] declares, or the installed app's when [apk] is null; null when there is none. */
        Card card(String packageName, File apk, boolean includeCover);
        /** The installed app's version, null when it is not installed. */
        String installedVersion(String packageName);
        /**
         * Posts [notice] as the figurine's one island notification and asks SystemUI to expand it while
         * [current] holds; [expanded] hears once whether SystemUI did.
         */
        void post(String packageName, Notice notice, BooleanSupplier current, Consumer<Boolean> expanded) throws Exception;
        void cancel(String packageName);
        /** Uploads [apk] without following a link in its place; the installer rejects it unless it declares [packageName]. */
        LocalAppUpload.Result install(File apk, String owner, String packageName) throws Exception;
        void open(String packageName) throws Exception;
        void failed(String packageName, Exception failure);
    }

    /**
     * Where the island stands with a figurine's ready reminder, as `figurine/island` reports it.
     * Every state but PENDING is final for the reminder and is kept beside the staged APK.
     */
    enum Island {
        PENDING("pending"),
        /** SystemUI expanded the reminder. */
        REMINDER("reminder"),
        /** Home claimed the island for its completion card before the reminder showed. */
        SUPERSEDED("card"),
        /** The user viewed the app or dismissed its reminder. */
        VIEWED("viewed");

        final String wire;

        Island(String wire) {
            this.wire = wire;
        }

        static Island stored(String word) {
            for (Island island : values()) if (island != PENDING && island.wire.equals(word)) return island;
            return null;
        }
    }

    static File apk(File ready, String packageName) {
        return new File(ready, packageName + ".apk");
    }

    private static File ownerFile(File ready, String packageName) {
        return new File(ready, packageName + ".owner");
    }

    static File islandFile(File ready, String packageName) {
        return new File(ready, packageName + ".island");
    }

    /** The APK the app kit staged, never a link or anything else put in its place. */
    private static boolean staged(File apk) {
        return Files.isRegularFile(apk.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static Island storedIsland(File ready, String packageName) {
        try (InputStream in = Files.newInputStream(islandFile(ready, packageName).toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return Island.stored(new String(in.readNBytes(16), StandardCharsets.UTF_8));
        } catch (IOException absent) {
            return null;
        }
    }

    /** Replaces the record whole, so a reader never sees half of it, and never writes through a link. */
    private static void storeIsland(File ready, String packageName, Island island) throws IOException {
        Path next = new File(ready, packageName + ".island.new").toPath();
        try {
            try (OutputStream out = Files.newOutputStream(next, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                out.write(island.wire.getBytes(StandardCharsets.UTF_8));
            }
            Files.move(next, islandFile(ready, packageName).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(next);
        }
    }

    /** The short code a failed View reports to the chat card and the island. */
    static String code(Exception failure) {
        if (failure instanceof LocalAppUpload.Failure coded) return coded.code();
        String message = failure.getMessage();
        return MISSING.equals(message) || OPEN_FAILED.equals(message) ? message : LocalAppUpload.Failure.INSTALL_FAILED;
    }

    /** One figurine. Its fields are guarded by [Views]; its own monitor orders its notices and records. */
    private static final class Entry {
        final String name;
        Island island = Island.PENDING;
        /** Whether [island] has been read from the record. */
        boolean loaded;
        /** What the record holds, null when there is none. */
        Island saved;
        /** The last notice token handed out, and the one on the island now (0 for none). */
        long notices, posted;
        boolean running;
        /** Whether a View from the island started or joined the running one: its failure shows there. */
        boolean fromIsland;
        /** The last View's failure code, null when it opened the app, was declined or is running. */
        String failure;
        Card card;
        Source cardSource;
        boolean coverRequested;
        long cardReads, cardRead;

        Entry(String name) {
            this.name = name;
        }
    }

    /**
     * The reminder, the island's state, the chat card's read and both Views of every figurine, in
     * one place. This monitor guards memory only: parsing, package lookups, notifications and
     * records run outside it, so the island's View never waits behind another figurine's reminder.
     * Each figurine's own monitor orders its notices and its record: a reminder prepares its card
     * unlocked, then takes it to check the state and post, so Home's claim either comes first and
     * the reminder posts nothing, or comes after and cancels it. One View per figurine at a time,
     * whichever surface asked: another View of an app whose View is running joins it, so the
     * installer never asks twice and the app opens once.
     */
    static final class Views {
        private final Map<String, Entry> entries = new HashMap<>();
        private final Executor handOffs, installs;

        Views(Executor handOffs, Executor installs) {
            this.handOffs = handOffs;
            this.installs = installs;
        }

        private synchronized Entry entry(String name) {
            return entries.computeIfAbsent(name, Entry::new);
        }

        synchronized boolean running(String name) {
            Entry entry = entries.get(name);
            return entry != null && entry.running;
        }

        private synchronized Island island(Entry entry) {
            return entry.island;
        }

        private synchronized boolean posted(Entry entry, long token) {
            return entry.posted == token;
        }

        /** Reads the figurine's record once. With the figurine's monitor held. */
        private void load(Entry entry, File ready) {
            synchronized (this) {
                if (entry.loaded) return;
            }
            Island stored = storedIsland(ready, entry.name);
            synchronized (this) {
                entry.loaded = true;
                entry.saved = stored;
                if (stored != null) entry.island = stored;
            }
        }

        /**
         * Records the figurine's state unless the record holds it already. The record lives beside the
         * staged APK and goes with it, so once the APK is gone there is nothing to keep. With the
         * figurine's monitor held.
         */
        private boolean persist(Entry entry, File ready) {
            Island island;
            synchronized (this) {
                if (entry.island == Island.PENDING || entry.island == entry.saved) return true;
                island = entry.island;
            }
            if (!staged(apk(ready, entry.name))) return true;
            try {
                storeIsland(ready, entry.name, island);
            } catch (IOException unwritable) {
                return false;
            }
            synchronized (this) {
                entry.saved = island;
            }
            return true;
        }

        /** Runs [task] off the main thread; a full queue drops it, as a tap the system could not deliver. */
        private void handOff(Host host, String name, Runnable task) {
            try {
                handOffs.execute(task);
            } catch (RejectedExecutionException busy) {
                host.failed(name, busy);
            }
        }

        /**
         * [source]'s card, read only when the last one cached came from elsewhere. A slower read of an
         * older source never replaces what a newer read cached.
         */
        private Card card(Host host, Entry entry, Source source, boolean includeCover) {
            long read;
            synchronized (this) {
                if (source.equals(entry.cardSource) && (!includeCover || entry.coverRequested)) return entry.card;
                read = ++entry.cardReads;
            }
            Card card = host.card(entry.name, source.apk(), includeCover);
            if (card != null) synchronized (this) {
                if (read > entry.cardRead) {
                    entry.cardRead = read;
                    entry.cardSource = source;
                    entry.coverRequested = includeCover;
                    entry.card = card;
                }
            }
            return card;
        }

        private Card installedCard(Host host, Entry entry, boolean includeCover) {
            String version = host.installedVersion(entry.name);
            return version == null ? null : card(host, entry, new Source(null, version), includeCover);
        }

        private Card card(Host host, File ready, Entry entry, boolean includeCover) throws IOException {
            Card installed = installedCard(host, entry, includeCover);
            if (installed != null) return installed;
            File apk = apk(ready, entry.name);
            Source source = Source.staged(apk);
            Card staged = source == null ? null : card(host, entry, source, includeCover);
            if (staged != null) {
                if (!entry.name.equals(staged.packageName())) throw new IOException(MISSING);
                return staged;
            }
            // A View installs the app before it removes the APK: settle whether the APK is gone, then look
            // for the app a last time, so an install finishing in between never reads as missing.
            boolean stillStaged = staged(apk);
            installed = installedCard(host, entry, includeCover);
            if (installed != null) return installed;
            throw new IOException(stillStaged ? UNREADABLE : MISSING);
        }

        /**
         * nativeFigurineReady {package}: the island reminder, unless the island has moved past it (a
         * View, a Dismiss, Home's claim) or the app is installed. The app kit's receipt never waits on
         * it, so it may arrive after any of those; it reads the card first, unlocked, and then posts
         * only if the figurine is still pending. It counts as shown once SystemUI expands it.
         */
        JSONObject remind(Host host, File ready, JSONObject request) throws Exception {
            String name = FigurinePackage.of(request);
            JSONObject skipped = new JSONObject().put("package", name).put("reminded", false);
            Entry entry = entry(name);
            synchronized (entry) {
                load(entry, ready);
            }
            if (island(entry) != Island.PENDING || host.installedVersion(name) != null) return skipped;
            Notice notice = Notice.reminder(card(host, ready, entry, false).title());
            synchronized (entry) {
                long token;
                synchronized (this) {
                    if (entry.island != Island.PENDING) return skipped;
                    token = entry.posted = ++entry.notices;
                }
                try {
                    host.post(name, notice, () -> posted(entry, token),
                            expanded -> { if (expanded) handOff(host, name, () -> shown(entry, ready, token)); });
                } catch (Exception failed) {
                    synchronized (this) {
                        if (entry.posted == token) entry.posted = 0;
                    }
                    throw failed;
                }
            }
            return new JSONObject().put("package", name).put("reminded", true);
        }

        /** SystemUI expanded reminder [token]: it is the island's message now, unless it was replaced meanwhile. */
        private void shown(Entry entry, File ready, long token) {
            synchronized (entry) {
                synchronized (this) {
                    if (entry.posted != token || entry.island != Island.PENDING) return;
                    entry.island = Island.REMINDER;
                }
                persist(entry, ready);
            }
        }

        /**
         * figurine/island {package, claim?}: what Home shows when the figurine's turn completes.
         * `viewed` (viewed, installed or dismissed) and `reminder` (SystemUI showed it) leave the island
         * as it is; `pending` means the reminder has not shown yet. A claim takes a pending island for
         * Home's own card, once kept on disk: a reminder arriving later posts nothing, and one posted
         * but not yet shown is withdrawn. Each later answer is `card`. Never reads the app's card.
         */
        JSONObject island(Host host, File ready, JSONObject request) throws Exception {
            FigurinePackage.IslandRequest ask = FigurinePackage.island(request);
            String name = ask.packageName();
            Entry entry = entry(name);
            synchronized (entry) {
                load(entry, ready);
                Island island = island(entry);
                if (island == Island.PENDING) {
                    if (host.installedVersion(name) != null) return answer(Island.VIEWED);
                    if (!staged(apk(ready, name))) throw new IOException(MISSING);
                    if (!ask.claim()) return answer(Island.PENDING);
                    synchronized (this) {
                        entry.island = island = Island.SUPERSEDED;
                        entry.posted = 0;
                    }
                    host.cancel(name);
                }
                if (island == Island.SUPERSEDED && !persist(entry, ready)) throw new IOException(ISLAND_UNAVAILABLE);
                return answer(island);
            }
        }

        private static JSONObject answer(Island island) throws Exception {
            return new JSONObject().put("island", island.wire);
        }

        /**
         * figurine/read {package}: the chat card's name and icon, whether a View of it is running and
         * how the last one failed. FIGURINE_APP_MISSING once the app is gone; FIGURINE_APP_UNREADABLE,
         * worth asking again, while its APK cannot be parsed.
         */
        JSONObject read(Host host, File ready, JSONObject request) throws Exception {
            Entry entry = entry(FigurinePackage.of(request));
            Card card = card(host, ready, entry, true);
            JSONObject reply = new JSONObject().put("title", card.title());
            synchronized (this) {
                reply.put("opening", entry.running);
                if (entry.failure != null) reply.put("outcome", "failed").put("error", entry.failure);
            }
            return card.cover() == null ? reply : reply.put("coverUri", card.cover());
        }

        /** The chat card's View: what stops it before the install is queued goes back to the card as its code. */
        void view(Host host, File ready, String packageName) throws IOException {
            start(host, ready, packageName, false);
        }

        /** The island's View, off the main thread: whatever stops it shows on the island instead. */
        void viewFromIsland(Host host, File ready, String packageName) {
            handOff(host, packageName, () -> {
                try {
                    start(host, ready, packageName, true);
                } catch (IOException shownOnTheIsland) {
                    // end() has posted the failure notice.
                }
            });
        }

        /** The island's Dismiss: the notice closes and no reminder comes back. The app stays available to View. */
        void dismiss(Host host, File ready, String packageName) {
            handOff(host, packageName, () -> {
                Entry entry = entry(packageName);
                synchronized (entry) {
                    load(entry, ready);
                    synchronized (this) {
                        if (entry.island == Island.PENDING || entry.island == Island.REMINDER) entry.island = Island.VIEWED;
                        entry.posted = 0;
                    }
                    host.cancel(packageName);
                    persist(entry, ready);
                }
            });
        }

        private void start(Host host, File ready, String name, boolean fromIsland) throws IOException {
            Entry entry = entry(name);
            synchronized (entry) {
                load(entry, ready);
                boolean joined;
                synchronized (this) {
                    entry.island = Island.VIEWED;
                    entry.posted = 0;
                    joined = entry.running;
                    if (!joined) {
                        entry.running = true;
                        entry.failure = null;
                        entry.fromIsland = false;
                    }
                    entry.fromIsland |= fromIsland;
                }
                host.cancel(name);
                persist(entry, ready);
                if (joined) return;
            }
            // Whoever starts the View ends it: this call, unless its install was queued.
            boolean queued = false;
            Exception failure = null;
            try {
                if (host.installedVersion(name) != null) open(host, name);
                else {
                    File apk = apk(ready, name);
                    if (!staged(apk)) {
                        if (host.installedVersion(name) == null) throw new IOException(MISSING);
                        open(host, name);
                        return;
                    }
                    installs.execute(() -> install(host, ready, entry, apk));
                    queued = true;
                }
            } catch (Exception thrown) {
                failure = thrown;
                throw new IOException(code(thrown), thrown);
            } finally {
                if (!queued) end(host, ready, entry, failure);
            }
        }

        /** Opens the app once the user approved its install; a declined one keeps the APK for another View. */
        private void install(Host host, File ready, Entry entry, File apk) {
            Exception failure = null;
            try {
                // While this waited its turn the app may have been installed, or its APK removed or replaced.
                if (host.installedVersion(entry.name) != null) {
                    open(host, entry.name);
                    return;
                }
                if (!staged(apk)) {
                    // A concurrent installer can finish between the lookup and the file check.
                    if (host.installedVersion(entry.name) == null) throw new IOException(MISSING);
                    open(host, entry.name);
                    return;
                }
                File ownerFile = ownerFile(ready, entry.name);
                if (!host.install(apk, owner(ownerFile), entry.name).installed()) return;
                // The installed app opens even if its staged copy cannot be removed.
                synchronized (entry) {
                    apk.delete();
                    ownerFile.delete();
                    islandFile(ready, entry.name).delete();
                }
                open(host, entry.name);
            } catch (Exception thrown) {
                failure = thrown;
            } finally {
                end(host, ready, entry, failure);
            }
        }

        private static void open(Host host, String name) throws IOException {
            try {
                host.open(name);
            } catch (Exception refused) {
                throw new IOException(OPEN_FAILED, refused);
            }
        }

        /** Ends the figurine's View; [failure] is null when the app opened or the user declined. */
        private void end(Host host, File ready, Entry entry, Exception failure) {
            String code = failure == null ? null : code(failure);
            boolean notify;
            synchronized (this) {
                entry.running = false;
                entry.failure = code;
                notify = code != null && entry.fromIsland;
            }
            if (failure == null) return;
            host.failed(entry.name, failure);
            if (notify) notifyFailure(host, ready, entry, code);
        }

        /** The island's View failed: say why there, with Retry unless the app is gone. */
        private void notifyFailure(Host host, File ready, Entry entry, String code) {
            String title;
            synchronized (this) {
                title = entry.card == null ? null : entry.card.title();
            }
            if (title == null) {
                try {
                    title = card(host, ready, entry, false).title();
                } catch (IOException unreadable) {
                    // The notice says the figurine without its name.
                }
            }
            Notice notice = Notice.failure(title, code);
            synchronized (entry) {
                long token;
                synchronized (this) {
                    // A View started since speaks for itself.
                    if (entry.running) return;
                    token = entry.posted = ++entry.notices;
                }
                try {
                    host.post(entry.name, notice, () -> posted(entry, token), expanded -> { });
                } catch (Exception unposted) {
                    synchronized (this) {
                        if (entry.posted == token) entry.posted = 0;
                    }
                    host.failed(entry.name, unposted);
                }
            }
        }
    }

    /** The thread that built the app, or null for the installer's legacy owner. */
    private static String owner(File record) {
        try (InputStream in = Files.newInputStream(record.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            String owner = new String(in.readNBytes(257), StandardCharsets.UTF_8);
            return OWNER.matcher(owner).matches() ? owner : null;
        } catch (IOException absent) {
            return null;
        }
    }

    private FigurineApp() {}
}
