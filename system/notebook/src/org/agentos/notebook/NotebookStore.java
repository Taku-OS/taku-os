package org.agentos.notebook;

import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.database.sqlite.SQLiteException;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.agentos.ai.NotebookSocialSource;
import org.json.JSONException;
import org.json.JSONObject;

public final class NotebookStore {
    static final String AUTHORITY = "org.agentos.notebook";
    static final Uri URI = Uri.parse("content://" + AUTHORITY);
    static final Uri ENTRIES_URI = URI.buildUpon().appendPath("entries").build();
    static final Uri LISTS_URI = URI.buildUpon().appendPath("lists").build();
    static final String INBOX_ID = "inbox";
    private static final String NOTE = "knowledge";
    /** An item the user saved in another app. */
    static final String FOUND = "saved";
    static final String SOURCE_PENDING = "pending";
    static final String SOURCE_LINKED = "linked";
    static final String SOURCE_NOT_FOUND = "not_found";
    static final String SOURCE_UNAVAILABLE = "unavailable";
    public static final int MAX_PAGE_SIZE = 50;
    static final List<DefaultList> DEFAULT_LISTS = List.of(
            new DefaultList(INBOX_ID, "Temporary",
                    "Keep saved items here when none of the other lists fit.", "Inbox"),
            new DefaultList("places-to-go", "Places to Go",
                    "Destinations, sights, parks, museums, or outings I want to visit. Put dining spots in Restaurant.", null),
            new DefaultList("restaurants", "Restaurant",
                    "Restaurants, cafés, bakeries, bars, and dishes worth going somewhere to try. Put home recipes in Weekend Recipes.", "Restaurants"),
            new DefaultList("open-source", "Open Source",
                    "Public code repositories, open-source projects, and their libraries, tools, or releases.", "Open source"),
            new DefaultList("wishlist", "Wish List",
                    "Products, gear, or gifts I might buy or want to compare.", "Wishlist"),
            new DefaultList("watch-later", "Watch Later",
                    "Videos, films, shows, talks, and other things I want to watch later.", "Watch later"),
            new DefaultList("photo-studies", "Photo Studies",
                    "Photography references for poses, composition, lighting, viewpoints, or editing.", null),
            new DefaultList("weekend-recipes", "Weekend Recipes",
                    "Recipes, ingredients, and cooking techniques I want to try at home.", null),
            new DefaultList("design-notes", "Design Notes",
                    "Design inspiration for interfaces, interactions, typography, layouts, and visual systems.", null));
    static final long MAX_IMAGE_BYTES = 64L * 1024 * 1024;
    private static final Pattern MEDIA_IMAGE = Pattern.compile(
            "content://media/[a-zA-Z0-9_-]+/images/media/[1-9][0-9]{0,18}");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern LIST_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern X_POST_PATH = Pattern.compile(
            "/(?:[A-Za-z0-9_]{1,15}|i/web)/status/[1-9][0-9]{0,19}/?");
    private static final Pattern TRACKING = Pattern.compile("(?i)(?:utm_[a-z_]+|fbclid|gclid|igsh|igshid)(?:=|$)");
    private static final Pattern FILING_EXAMPLE_REFERENCES = Pattern.compile(
            "(?i)\\b(?:[a-z][a-z0-9+.-]*://|mailto:|tel:|data:|www\\.)\\S+|\\b[0-9a-f]{64}\\b");
    private static final Pattern FILING_EXAMPLE_WHITESPACE = Pattern.compile("[\\p{Cc}\\s]+");
    private static final String METADATA = "entry.json";
    static final String PLAIN_IMAGE = "original";
    static final String CHANGED_DURING_CHECK = "NOTEBOOK_CHANGED_DURING_CHECK";
    /** How long a deleted entry can still be restored. */
    public static final long UNDO_MS = 24 * 60 * 60_000L;
    static final long FOUND_REPEAT_MS = 60_000L;
    private static final String PENDING_PREFIX = ".pending-";
    private static final String TAG = "NotebookStore";
    private static final int MAX_TITLE_LENGTH = 300;
    private static final int MAX_LIST_NAME_LENGTH = 100;
    private static final int MAX_RULE_LENGTH = 4000;
    private static final int MAX_DESCRIPTION_LENGTH = 4000;
    private static final int MAX_FILING_EXAMPLE_LENGTH = 100;
    private static final Object STORE_LOCK = new Object();
    private static File catalogDirectory;
    private static NotebookCatalog sharedCatalog;

    @FunctionalInterface
    private interface CatalogWork<T> {
        T run(NotebookCatalog catalog) throws IOException;
    }

    private final Context context;
    private final File directory;
    private final LibraryCipher cipher;

    public NotebookStore(Context context) {
        this.context = context.getApplicationContext();
        cipher = LibraryCipher.get(this.context);
        directory = new File(this.context.getNoBackupFilesDir(), "notebook");
    }

    record DefaultList(String id, String name, String rule, String legacyName) {}

    public static final class SavedList {
        public final String id;
        public final String name;
        public final String rule;
        public final int count;
        public final boolean system;

        SavedList(String id, String name, String rule, int count) {
            this.id = id;
            this.name = name;
            this.rule = rule;
            this.count = count;
            system = INBOX_ID.equals(id);
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject().put("id", id).put("name", name).put("rule", rule)
                    .put("count", count).put("system", system);
        }
    }

    record FilingExample(String title, String summary) {
        FilingExample {
            title = filingExampleText(title);
            summary = filingExampleText(summary);
        }
    }

    record FilingList(String id, String name, String rule, List<FilingExample> examples) {}

    public static final class Entry {
        public final int revision;
        public final String id;
        public final String kind;
        public final String title;
        public final String category;
        public final String sourcePackage;
        public final String sourceLabel;
        public final String sourceHandle;
        public final String sourceUrl;
        public final String sourceResolution;
        public final long capturedAt;
        public final Uri imageUri;
        public final String sha256;
        public final String mimeType;
        public final long sizeBytes;
        public final String summary;
        public final String listId;
        public final String description;
        public final long savedAt;
        public final boolean filingPending;
        final boolean titleEdited;
        final boolean listEdited;
        final int sourceAttempts;
        final String sourceZone;
        final String sourceEvidence;
        public final String originalText;
        public final String facts;
        public final boolean placeReminder;

        Entry(String id, String title, String category, String sourcePackage, String sourceLabel,
                String sourceUrl, long capturedAt, String sha256, String mimeType, long sizeBytes,
                String summary, String listId, String description, long savedAt,
                boolean titleEdited, boolean listEdited, String sourceResolution, int sourceAttempts,
                String sourceZone, boolean filingPending, String sourceEvidence) {
            this(id, title, category, sourcePackage, sourceLabel, sourceUrl, capturedAt, sha256, mimeType, sizeBytes, summary, listId, description, savedAt, titleEdited, listEdited, sourceResolution, sourceAttempts, sourceZone, filingPending, sourceEvidence, "screenshot", 1);
        }

        Entry(String id, String title, String category, String sourcePackage, String sourceLabel,
                String sourceUrl, long capturedAt, String sha256, String mimeType, long sizeBytes,
                String summary, String listId, String description, long savedAt,
                boolean titleEdited, boolean listEdited, String sourceResolution, int sourceAttempts,
                String sourceZone, boolean filingPending, String sourceEvidence, String kind, int revision) {
            this(id, title, category, sourcePackage, sourceLabel, sourceUrl, capturedAt, sha256, mimeType, sizeBytes, summary, listId, description, savedAt, titleEdited, listEdited, sourceResolution, sourceAttempts, sourceZone, filingPending, sourceEvidence, kind, revision, "", "{}", false);
        }

        Entry(String id, String title, String category, String sourcePackage, String sourceLabel,
                String sourceUrl, long capturedAt, String sha256, String mimeType, long sizeBytes,
                String summary, String listId, String description, long savedAt,
                boolean titleEdited, boolean listEdited, String sourceResolution, int sourceAttempts,
                String sourceZone, boolean filingPending, String sourceEvidence, String kind, int revision,
                String originalText, String facts, boolean placeReminder) {
            this.originalText = originalText;
            this.facts = facts;
            this.placeReminder = placeReminder;
            this.revision = revision;
            this.kind = kind;
            this.id = id;
            this.title = title;
            this.category = category;
            this.sourcePackage = sourcePackage;
            this.sourceLabel = sourceLabel;
            this.sourceUrl = sourceUrl;
            // Older text notes recorded a screenshot lookup outcome without running a lookup.
            this.sourceResolution = NOTE.equals(kind) ? "" : sourceResolution;
            this.capturedAt = capturedAt;
            this.sha256 = sha256;
            this.mimeType = mimeType;
            this.sizeBytes = sizeBytes;
            this.summary = summary;
            this.listId = listId;
            this.description = description;
            this.savedAt = savedAt;
            this.filingPending = filingPending;
            this.titleEdited = titleEdited;
            this.listEdited = listEdited;
            this.sourceAttempts = sourceAttempts;
            this.sourceZone = sourceZone;
            this.sourceEvidence = sourceEvidence;
            var platform = NotebookPostEvidence.platform(sourcePackage, sourceUrl);
            String linkedHandle = platform == null ? "" : platform.handleFromPostUrl(sourceUrl);
            sourceHandle = linkedHandle.isEmpty() ? NotebookPostEvidence.handle(sourceEvidence, platform) : linkedHandle;
            imageUri = URI.buildUpon().appendPath("images").appendPath(id).build();
        }

        public boolean hasImage() { return mimeType.startsWith("image/"); }

        boolean needsSourceEvidence() {
            if (!hasImage()) return false;
            return sourceHandle.isEmpty() && !NotebookPostEvidence.accountRead(sourceEvidence)
                    && NotebookPostEvidence.supportsAccount(sourcePackage,
                            NotebookPostEvidence.platform(sourcePackage, sourceUrl));
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject().put("id", id).put("title", title)
                    .put("category", filingPending ? JSONObject.NULL : category)
                    .put("sourcePackage", sourcePackage).put("sourceLabel", sourceLabel)
                    .put("sourceHandle", sourceHandle)
                    .put("sourceUrl", sourceUrl == null ? JSONObject.NULL : sourceUrl)
                    .put("capturedAt", capturedAt).put("kind", kind).put("revision",revision).put("hasImage", hasImage())
                    .put("imageUri", hasImage() ? imageUri.toString() : JSONObject.NULL)
                    .put("sha256", sha256).put("mimeType", mimeType).put("sizeBytes", sizeBytes)
                    .put("summary", summary).put("listId", filingPending ? JSONObject.NULL : listId)
                    .put("description", description).put("savedAt", savedAt)
                    .put("sourceResolution", sourceResolution).put("filingPending", filingPending)
                    .put("placeReminder", placeReminder);
        }

        /** One entry in full. Lists leave the original text out because it can fill a whole response. */
        JSONObject detailJson() throws JSONException {
            return toJson().put("originalText", originalText).put("facts", new JSONObject(facts));
        }
    }

    private static Entry currentNote(NotebookCatalog catalog, String id, int revision) throws IOException {
        Entry entry = requireEntry(catalog, id);
        if (!NOTE.equals(entry.kind)) throw new IllegalArgumentException("NOT_A_TEXT_NOTE");
        if (revision != entry.revision) throw new IllegalArgumentException("NOTE_CHANGED");
        return entry;
    }

    public void deleteNote(String id, int revision) throws IOException {
        requireEntryId(id);
        withCatalog(catalog -> {
            currentNote(catalog, id, revision);
            return softDelete(catalog, List.of(id));
        });
        NotebookArrivalJob.onEntryChanged(context);
    }

    public Entry updateNote(String id, int revision, JSONObject input) throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> {
            Entry entry = currentNote(catalog,id,revision);
            // An omitted field retains its value. An explicit empty string clears it.
            try {
                if (!input.has("summary")) input.put("summary",entry.summary);
                if (!input.has("sourceUrl") && entry.sourceUrl != null) input.put("sourceUrl",entry.sourceUrl);
            } catch (JSONException invalid) {
                throw new IllegalArgumentException("INVALID_NOTE_ARGUMENT",invalid);
            }
            NotebookNoteRequest note = NotebookNoteRequest.parse(input);
            ContentValues values = new ContentValues();
            values.put("title", SensitiveText.accept(note.title()));
            values.put("summary", SensitiveText.accept(note.summary()));
            if (note.sourceUrl().isEmpty()) values.putNull("source_url");
            // An edit of the text must not fail over a link saved before this check existed.
            else if (!note.sourceUrl().equals(entry.sourceUrl)) values.put("source_url", SensitiveText.acceptLink(note.sourceUrl()));
            catalog.updateEntries(List.of(id), values);
            notifyEntryChanges(List.of(id), false);
            return catalog.getEntry(id);
        });
    }

    public Entry saveNote(JSONObject input) throws IOException {
        NotebookNoteRequest note = NotebookNoteRequest.parse(input);
        return withCatalog(catalog -> {
            String listId = note.listId();
            if (!input.has("listId") && catalog.getList(listId) == null) listId = INBOX_ID;
            SavedList list = requireList(catalog, listId);
            long now = System.currentTimeMillis();
            String id = hex(sha256().digest(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)));
            Entry entry = new Entry(id, SensitiveText.accept(note.title()), list.name, "", "Note",
                    note.sourceUrl().isEmpty() ? null : SensitiveText.acceptLink(note.sourceUrl()), now, "", "text/plain", 0,
                    SensitiveText.accept(note.summary()), list.id, SensitiveText.accept(note.description()), now, true, true,
                    "", 0,
                    ZoneId.systemDefault().getId(), false, "", note.kind(), 1);
            catalog.insertEntry(entry);
            notifyEntryChanges(List.of(id), true);
            return entry;
        });
    }

    /**
     * Something the user has just saved in another app, kept as a title and a link in the inbox. Refused as a whole when
     * either holds a credential or the link a personal number.
     * @param author tells items of the same title apart; may be empty, and is not kept
     * @param link may be empty or no link at all. Only a link identifies an item for good: different posts share a title,
     *             so without one just the same save reported again within {@link #FOUND_REPEAT_MS} is left out
     * @param allowed asked again once the library is about to change
     * @return null when it is no longer allowed or the library already has it
     */
    public Entry saveFound(String sourcePackage, String sourceLabel, String title, String author, String link,
            java.util.function.BooleanSupplier allowed) throws IOException {
        String name = SensitiveText.accept(checkedText(title, MAX_TITLE_LENGTH, false, "INVALID_TITLE"));
        String url = SensitiveText.acceptLink(link).isEmpty() ? null : plainLink(link);
        int user = android.os.Process.myUserHandle().hashCode();
        String item = cipher.blind("found|" + user + "|" + sourcePackage + "|"
                + (url == null ? "author:" + author + "\ntitle:" + name : url));
        String id = hex(sha256().digest(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)));
        return withCatalog(catalog -> {
            long now = System.currentTimeMillis();
            if (!allowed.getAsBoolean()
                    || (url == null ? catalog.capturedBetween(item, now - FOUND_REPEAT_MS, now) : catalog.captured(item))) return null;
            Entry entry = new Entry(id, name, requireList(catalog, INBOX_ID).name, sourcePackage, foundLabel(sourceLabel, 200, ""),
                    url, now, "", "text/plain", 0, "", INBOX_ID, "", now, false, false, url == null ? "" : SOURCE_LINKED, 0,
                    "", false, "", FOUND, 1);
            catalog.insertEntry(entry, url == null ? NotebookCatalog.momentKey(item, now) : item);
            notifyEntryChanges(List.of(id), true);
            return entry;
        });
    }

    /** How many items saved in these apps have been kept since {@code from}. */
    public int found(java.util.Collection<String> packages, long from) throws IOException {
        return withCatalog(catalog -> catalog.found(packages, from));
    }

    /** The same page has one link: a post's permanent address, otherwise without what only tracks the visit. */
    private static String plainLink(String value) {
        String url = verifiedWebUrl(value);
        if (url == null) return null;
        NotebookSocialSource platform = NotebookSocialSource.byUrl(url);
        if (platform != null) return platform.canonicalUrl(url);
        Uri link = Uri.parse(url);
        Uri.Builder plain = link.buildUpon().fragment(null).clearQuery();
        String query = link.getEncodedQuery();
        if (query == null) return plain.build().toString();
        String kept = Arrays.stream(query.split("&")).filter(part -> !TRACKING.matcher(part).lookingAt())
                .collect(java.util.stream.Collectors.joining("&"));
        return (kept.isEmpty() ? plain : plain.encodedQuery(kept)).build().toString();
    }

    public Entry save(Uri original, String title, String category, String sourcePackage,
            String sourceLabel, String sourceUrl, long capturedAt) throws IOException {
        return save(original, title, category, sourcePackage, sourceLabel, sourceUrl, capturedAt, false, "");
    }

    public Entry saveScreenshot(Uri original, String title, String sourcePackage,
            String sourceLabel, String sourceUrl, long capturedAt, String sourceEvidence) throws IOException {
        return save(original, title, INBOX_ID, sourcePackage, sourceLabel, sourceUrl, capturedAt, true,
                sourceEvidence);
    }

    /**
     * Save a text note / highlighted passage (e.g. from AI Sidekick or a Taku Shortcut) into
     * Notebook with a crisp rendered quote-card image so it participates natively in library,
     * detail, search, and recall flows.
     */
    public Entry saveNote(String title, String body, String category, String sourcePackage,
            String sourceLabel, String sourceUrl) throws IOException {
        String cleanBody = body == null ? "" : SensitiveText.accept(body.trim());
        if (cleanBody.isEmpty()) throw new IOException("INVALID_ARGUMENT");
        if (cleanBody.length() > MAX_DESCRIPTION_LENGTH) {
            cleanBody = cleanBody.substring(0, MAX_DESCRIPTION_LENGTH);
        }
        String resolvedTitle = label(title == null ? null : SensitiveText.accept(title), MAX_TITLE_LENGTH,
                cleanBody.length() > 64 ? cleanBody.substring(0, 64) + "…" : cleanBody);
        String pkg = label(sourcePackage, 200, "");
        String srcLabel = foundLabel(sourceLabel, 200, pkg.isEmpty() ? "Sidekick" : pkg);
        String url = SensitiveText.acceptUrl(verifiedWebUrl(sourceUrl));
        long now = System.currentTimeMillis();
        String idSeed = "note:" + now + ":" + UUID.randomUUID() + ":" + resolvedTitle + ":" + cleanBody;
        String id = hex(sha256().digest(idSeed.getBytes(StandardCharsets.UTF_8)));

        final String finalBody = cleanBody;
        return withCatalog(catalog -> {
            File folder = new File(directory, id);
            if (folder.exists()) clearFolder(folder);
            File pending = Files.createTempDirectory(directory.toPath(), PENDING_PREFIX).toFile();
            try {
                SavedList list = resolveCategory(catalog,
                        (category == null || category.trim().isEmpty()) ? INBOX_ID : category.trim());
                byte[] card = renderNoteCard(resolvedTitle, finalBody, srcLabel);
                SealedImage.write(cipher, new File(pending, SealedImage.NAME), id, card);
                Entry entry = new Entry(id, resolvedTitle, list.name,
                        pkg, srcLabel, url, now, digest(card), "image/png", card.length,
                        finalBody, list.id, finalBody, now,
                        true, false, url == null ? "" : SOURCE_LINKED, 0,
                        ZoneId.systemDefault().getId(), false, "");
                syncDirectory(pending);
                Os.rename(pending.getPath(), folder.getPath());
                syncDirectory(directory);
                catalog.insertEntry(entry);
                notifyEntryChanges(List.of(entry.id), true);
                return entry;
            } catch (ErrnoException e) {
                throw new IOException("NOTEBOOK_COMMIT_FAILED", e);
            } finally {
                cleanFolder(pending);
            }
        });
    }

    private static byte[] renderNoteCard(String title, String body, String sourceLabel) throws IOException {
        int width = 720;
        int height = 480;
        Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(Color.parseColor("#F6F4EE"));

        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        border.setColor(Color.parseColor("#FFFFFF"));
        canvas.drawRoundRect(new RectF(28, 28, width - 28, height - 28), 28, 28, border);

        Paint accent = new Paint(Paint.ANTI_ALIAS_FLAG);
        accent.setColor(Color.parseColor("#FF5A1F"));
        canvas.drawRoundRect(new RectF(56, 60, 64, 140), 4, 4, accent);

        Paint meta = new Paint(Paint.ANTI_ALIAS_FLAG);
        meta.setColor(Color.parseColor("#67645E"));
        meta.setTextSize(22f);
        meta.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        canvas.drawText(sourceLabel.toUpperCase(Locale.ROOT), 82, 86, meta);

        Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.parseColor("#18181B"));
        titlePaint.setTextSize(30f);
        titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        String shortTitle = title.length() > 36 ? title.substring(0, 35) + "…" : title;
        canvas.drawText(shortTitle, 82, 130, titlePaint);

        Paint bodyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bodyPaint.setColor(Color.parseColor("#2A2927"));
        bodyPaint.setTextSize(26f);
        float maxW = width - 120f;
        float y = 192f;
        int maxLines = 7;
        int lines = 0;
        String[] words = body.replace('\n', ' ').split("\\s+");
        StringBuilder line = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) continue;
            String candidate = line.length() == 0 ? w : line + " " + w;
            if (bodyPaint.measureText(candidate) > maxW && line.length() > 0) {
                canvas.drawText(line.toString(), 60, y, bodyPaint);
                y += 36f;
                lines++;
                line.setLength(0);
                if (lines >= maxLines - 1) {
                    line.append(w);
                    break;
                }
                line.append(w);
            } else {
                line.setLength(0);
                line.append(candidate);
            }
        }
        if (line.length() > 0 && lines < maxLines) {
            String last = line.toString();
            while (bodyPaint.measureText(last) > maxW && last.length() > 4) {
                last = last.substring(0, last.length() - 2) + "…";
            }
            canvas.drawText(last, 60, y, bodyPaint);
        }

        var out = new ByteArrayOutputStream();
        try {
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IOException("NOTEBOOK_IMAGE_ENCODE_FAILED");
            }
        } finally {
            bmp.recycle();
        }
        return out.toByteArray();
    }

    private Entry save(Uri original, String title, String category, String sourcePackage,
            String sourceLabel, String sourceUrl, long capturedAt, boolean filingPending, String sourceEvidence)
            throws IOException {
        if (original == null || !MEDIA_IMAGE.matcher(original.toString()).matches()) {
            throw new IOException("INVALID_SCREENSHOT_URI");
        }

        String id = hex(sha256().digest(original.toString().getBytes(StandardCharsets.UTF_8)));
        return withCatalog(catalog -> {
            Entry previous = catalog.getEntry(id);
            if (previous != null) return previous;
            purge(catalog);
            // Saving it again within the undo period undoes the deletion: the record, its image and its edits are all still here.
            if (catalog.deleted(id)) {
                catalog.restore(List.of(id), 0);
                notifyEntryChanges(List.of(id), true);
                return catalog.getEntry(id);
            }
            if (capturedAt <= 0) throw new IOException("INVALID_CAPTURE_TIME");

            File folder = new File(directory, id);
            if (folder.exists()) clearFolder(folder);
            File pending = Files.createTempDirectory(directory.toPath(), PENDING_PREFIX).toFile();
            try {
                SavedList list = resolveCategory(catalog, category);
                long savedAt = System.currentTimeMillis();
                Entry entry = stage(pending, original, id, title, list, sourcePackage, sourceLabel,
                        sourceUrl, capturedAt, savedAt, filingPending && NotebookSettings.filing(context), sourceEvidence);
                // Commit the durable image before publishing the entry that references it.
                syncDirectory(pending);
                Os.rename(pending.getPath(), folder.getPath());
                syncDirectory(directory);
                catalog.insertEntry(entry);
                notifyEntryChanges(List.of(entry.id), !entry.filingPending);
                return entry;
            } catch (ErrnoException e) {
                throw new IOException("NOTEBOOK_COMMIT_FAILED", e);
            } finally {
                cleanFolder(pending);
            }
        });
    }

    private Entry stage(File pending, Uri original, String id, String title, SavedList list,
            String sourcePackage, String sourceLabel, String sourceUrl, long capturedAt, long savedAt,
            boolean filingPending, String sourceEvidence) throws IOException {
        byte[] image = readOriginal(original);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outMimeType == null
                || !bounds.outMimeType.startsWith("image/")) {
            throw new IOException("INVALID_SCREENSHOT_IMAGE");
        }
        SealedImage.write(cipher, new File(pending, SealedImage.NAME), id, image);
        String packageName = label(sourcePackage, 200, "");
        String url = SensitiveText.acceptUrl(verifiedWebUrl(sourceUrl));
        boolean automatic = NotebookSocialSource.byPackage(packageName) != null;
        return new Entry(id, foundLabel(title, MAX_TITLE_LENGTH, "Screenshot"), list.name,
                packageName, foundLabel(sourceLabel, 200, ""), url,
                capturedAt, digest(image), bounds.outMimeType, image.length, "", list.id, "", savedAt,
                false, false, automatic ? (url == null ? SOURCE_PENDING : SOURCE_LINKED) : "", 0,
                automatic ? ZoneId.systemDefault().getId() : "", filingPending,
                automatic && url == null ? SensitiveText.acceptFound(sourceEvidence, "") : "",
                "screenshot", 1, "", "{}", NotebookArrivals.enabled(context));
    }

    boolean enrich(String id, NotebookAnalysis.Identification details, List<FilingList> snapshot)
            throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> {
            Entry entry = catalog.getEntry(id);
            if (entry == null) return false;
            ContentValues values = new ContentValues();
            if (!details.title().isEmpty() && !entry.titleEdited && hasGenericTitle(entry)) {
                values.put("title", foundLabel(details.title(), MAX_TITLE_LENGTH, entry.title));
            }
            String filedListId = details.listId();
            boolean filed = entry.filingPending && !entry.listEdited && filedListId != null
                    && snapshot != null && snapshot.stream().anyMatch(list -> filedListId.equals(list.id()))
                    && snapshot.equals(filingLists(catalog, id));
            if (filed) {
                values.put("list_id", filedListId);
                values.put("filing_pending", false);
            }
            if (entry.summary.isEmpty() && !details.summary().isEmpty())
                values.put("summary", SensitiveText.acceptFound(details.summary(), SensitiveText.MASK));
            if (entry.needsSourceEvidence() && !details.sourceEvidence().isEmpty()) {
                try {
                    values.put("source_evidence", NotebookPostEvidence.withAccountRead(
                            entry.sourceEvidence, SensitiveText.acceptFound(details.sourceEvidence(), "{}")));
                } catch (JSONException invalid) {
                    throw new IOException("INVALID_SOURCE_EVIDENCE", invalid);
                }
            }
            if (values.size() != 0) {
                catalog.updateEntries(List.of(id), values);
                notifyEntryChanges(List.of(id), filed);
            }
            return true;
        });
    }

    private static boolean hasGenericTitle(Entry entry) {
        return "Screenshot".equalsIgnoreCase(entry.title)
                || (!entry.sourceLabel.isEmpty()
                        && (entry.sourceLabel + " screenshot").equalsIgnoreCase(entry.title));
    }

    public Entry attachSource(String id, String url) throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> {
            Entry entry = requireEntry(catalog, id);
            if (entry.sourceUrl != null && !entry.sourceUrl.isBlank()) {
                throw new IOException("SOURCE_ALREADY_SET");
            }
            if (NotebookSocialSource.byPackage(entry.sourcePackage) != null) {
                throw new IOException("SOURCE_AUTOMATIC_ONLY");
            }
            String source = sourceUrlFor(entry, url);
            if (source == null) throw new IOException("INVALID_SOURCE_URL");
            ContentValues values = new ContentValues();
            values.put("source_url", SensitiveText.acceptLink(source));
            catalog.updateEntries(List.of(id), values);
            notifyEntryChanges(List.of(id), false);
            return catalog.getEntry(id);
        });
    }

    private static String sourceUrlFor(Entry entry, String value) {
        String url = verifiedWebUrl(value == null ? null : value.strip());
        if (url == null) return null;
        if (!"X".equalsIgnoreCase(entry.sourceLabel)) return url;
        return isXPostUrl(url) ? url : null;
    }

    Entry nextSourceLookup() throws IOException {
        return withCatalog(NotebookCatalog::nextSourceLookup);
    }

    Entry retrySourceLookup(String id) throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> {
            Entry entry = requireEntry(catalog, id);
            if (entry.sourceUrl != null && !entry.sourceUrl.isBlank()) throw new IOException("SOURCE_ALREADY_SET");
            if (NotebookSocialSource.byPackage(entry.sourcePackage) == null) throw new IOException("SOURCE_RETRY_UNAVAILABLE");
            if (SOURCE_PENDING.equals(entry.sourceResolution)) return entry;
            if (!SOURCE_NOT_FOUND.equals(entry.sourceResolution) && !SOURCE_UNAVAILABLE.equals(entry.sourceResolution)) {
                throw new IOException("SOURCE_RETRY_UNAVAILABLE");
            }
            ContentValues values = new ContentValues();
            values.put("source_resolution", SOURCE_PENDING);
            values.put("source_attempts", 0);
            catalog.updateEntries(List.of(id), values);
            notifyEntryChanges(List.of(id), false);
            return catalog.getEntry(id);
        });
    }

    boolean hasPendingSourceLookups() throws IOException {
        return nextSourceLookup() != null;
    }

    boolean updateSourceLookup(Entry lookup, String state, String verifiedUrl) throws IOException {
        return updateSourceLookup(lookup, state, verifiedUrl, null);
    }

    boolean updateSourceLookup(Entry lookup, String found, String verifiedUrl, JSONObject evidence) throws IOException {
        // A post reachable only through a link with a credential in it has no link worth keeping.
        boolean unusable = SOURCE_LINKED.equals(found) && verifiedWebUrl(verifiedUrl) != null
                && SensitiveText.acceptUrl(verifiedUrl) == null;
        String state = unusable ? SOURCE_NOT_FOUND : found;
        NotebookSocialSource source = NotebookSocialSource.byPackage(lookup.sourcePackage);
        if (source == null) throw new IllegalArgumentException("INVALID_SOURCE_PACKAGE");
        ContentValues values = new ContentValues();
        values.put("source_resolution", state);
        switch (state) {
            case SOURCE_PENDING -> values.put("source_attempts", lookup.sourceAttempts + 1);
            case SOURCE_LINKED -> {
                String url = verifiedWebUrl(verifiedUrl);
                if (url == null || source.canonicalUrl(url) == null) throw new IOException("INVALID_SOURCE_URL");
                values.put("source_url", url);
            }
            case SOURCE_NOT_FOUND, SOURCE_UNAVAILABLE -> { }
            default -> throw new IllegalArgumentException("INVALID_SOURCE_RESOLUTION");
        }
        return withCatalog(catalog -> {
            if (evidence != null) {
                String sourceEvidence = SensitiveText.acceptFound(evidence.toString(), "");
                if (!NotebookPostEvidence.handle(sourceEvidence, source).isEmpty()) {
                    Entry current = catalog.getEntry(lookup.id);
                    if (current != null && current.sourceHandle.isEmpty()) {
                        values.put("source_evidence", sourceEvidence);
                    }
                }
            }
            boolean updated = catalog.updateSourceLookup(lookup, values);
            if (updated) notifyEntryChanges(List.of(lookup.id), false);
            return updated;
        });
    }

    static boolean isXPostUrl(String value) {
        String url = verifiedWebUrl(value);
        if (url == null) return false;
        try {
            URI uri = new URI(url);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            boolean xHost = host.equals("x.com") || host.equals("www.x.com") || host.equals("mobile.x.com")
                    || host.equals("twitter.com") || host.equals("www.twitter.com")
                    || host.equals("mobile.twitter.com");
            return "https".equals(uri.getScheme()) && xHost && (uri.getPort() == -1 || uri.getPort() == 443)
                    && X_POST_PATH.matcher(uri.getRawPath()).matches();
        } catch (URISyntaxException failure) {
            return false;
        }
    }

    // Both providers share the same application process and catalog lock. A cold
    // Memory process always reconciles persisted links before its first read.
    private static volatile long catalogGeneration;
    public static long generation() { return catalogGeneration; }

    /** @param removals how often the entry has been deleted so far, whether or not it was restored */
    public record NoteState(boolean present, int revision, int removals) {}

    /** One state for each of these entries, all from the same moment. */
    public java.util.Map<String,NoteState> noteStates(List<String> ids) throws IOException {
        return withCatalog(catalog -> catalog.noteStates(ids));
    }

    private void notifyEntryChanges(List<String> ids, boolean listCountsChanged) {
        List<Uri> changed = new ArrayList<>();
        for (String id : ids) changed.add(ENTRIES_URI.buildUpon().appendPath(id).build());
        if (listCountsChanged) changed.add(LISTS_URI);
        notifyChanges(changed);
    }

    /** Every write to the catalog ends here, under the store lock. */
    private void notifyChanges(List<Uri> changed) {
        catalogGeneration++;
        context.getContentResolver().notifyChange(changed, null, 0);
    }

    private byte[] readOriginal(Uri original) throws IOException {
        ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(original, "r");
        if (descriptor == null) throw new FileNotFoundException("SCREENSHOT_UNAVAILABLE");
        try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            var output = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_IMAGE_BYTES) throw new IOException("SCREENSHOT_TOO_LARGE");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    public List<Entry> list() throws IOException {
        return list(MAX_PAGE_SIZE, 0);
    }

    public List<Entry> list(int limit, int offset) throws IOException {
        requirePage(limit, offset);
        return withCatalog(catalog -> catalog.entries(null, null, null, "e.captured_at DESC",
                limit, offset, null));
    }

    List<Entry> recall(String category, String query, int limit) throws IOException {
        return recall(category, query, List.of(), limit, false);
    }

    List<Entry> recall(String category, String query, List<String> aliases, int limit) throws IOException {
        return recall(category, query, aliases, limit, true);
    }

    private List<Entry> recall(String category, String query, List<String> aliases, int limit,
            boolean includeSamePost) throws IOException {
        String wantedCategory = normalized(category);
        var phrases = new HashSet<String>();
        phrases.add(normalized(query));
        for (String alternative : aliases) phrases.add(normalized(alternative));
        phrases.remove("");
        if (wantedCategory.isEmpty() && phrases.isEmpty()) {
            throw new IllegalArgumentException("RECALL_FILTER_REQUIRED");
        }
        requirePage(limit, 0);
        return withCatalog(catalog -> {
            String alias = defaultListId(wantedCategory);
            var matchingPosts = NotebookRecall.matchingPostKeys(phrases, includeSamePost,
                    matches -> catalog.entries(null, null, null, "e.captured_at DESC", Integer.MAX_VALUE, 0, matches));
            return catalog.entries(null, null, null, "e.captured_at DESC", limit, 0,
                    entry -> (wantedCategory.isEmpty() || (!entry.filingPending
                            && (wantedCategory.equals(normalized(entry.category)) || entry.listId.equals(alias))))
                            && (phrases.isEmpty()
                            || phrases.stream().anyMatch(phrase -> matchesRecallPhrase(entry, phrase))
                            || NotebookRecall.hasMatchingSource(entry, matchingPosts)));
        });
    }

    static boolean matchesRecallPhrase(Entry entry, String phrase) {
        return phrase.isEmpty() || (!entry.filingPending && entry.category.toLowerCase(Locale.ROOT).contains(phrase))
                || entry.title.toLowerCase(Locale.ROOT).contains(phrase)
                || entry.summary.toLowerCase(Locale.ROOT).contains(phrase)
                || entry.description.toLowerCase(Locale.ROOT).contains(phrase)
                || entry.sourceLabel.toLowerCase(Locale.ROOT).contains(phrase)
                || entry.sourcePackage.toLowerCase(Locale.ROOT).contains(phrase)
                || (!entry.sourceHandle.isEmpty() && ("@" + entry.sourceHandle).toLowerCase(Locale.ROOT).contains(phrase))
                || (entry.sourceUrl != null && entry.sourceUrl.toLowerCase(Locale.ROOT).contains(phrase));
    }

    public List<Entry> queryEntries(String query, String source, String listId, Long from, Long to,
            String sort, int limit, int offset) throws IOException {
        requirePage(limit, offset);
        if ((from != null && from < 0) || (to != null && to < 0)
                || (from != null && to != null && from > to)) {
            throw new IllegalArgumentException("INVALID_DATE_RANGE");
        }
        String order = switch (sort == null ? "newest" : sort) {
            case "newest" -> "e.saved_at DESC";
            case "oldest" -> "e.saved_at ASC";
            default -> throw new IllegalArgumentException("INVALID_SORT");
        };
        String phrase = normalized(query);
        String sourceFilter = normalized(source);
        if (listId != null) requireListId(listId);
        return withCatalog(catalog -> {
            if (listId != null) requireList(catalog, listId);
            return catalog.entries(listId, from, to, order, limit, offset,
                    phrase.isEmpty() && sourceFilter.isEmpty() ? null
                            : entry -> matchesRecallPhrase(entry, phrase) && matchesSource(entry, sourceFilter));
        });
    }

    /** Entries the user asked to be reminded of nearby. */
    public List<Entry> placeReminders() throws IOException {
        return withCatalog(catalog -> catalog.entries(null, null, null, "e.saved_at DESC", MAX_PAGE_SIZE, 0,
                entry -> entry.placeReminder));
    }

    /** Entries since {@code from}, newest first: the user's own notes, everything else, or both when {@code notes} is null. */
    public List<Entry> recent(Boolean notes, long from, int limit, int offset) throws IOException {
        requirePage(limit, offset);
        return withCatalog(catalog -> catalog.entries(null, from, null, "e.saved_at DESC", limit, offset,
                notes == null ? null : entry -> notes == NOTE.equals(entry.kind)));
    }

    private static boolean matchesSource(Entry entry, String source) {
        return source.isEmpty() || source.equals(normalized(entry.sourceLabel))
                || source.equals(normalized(entry.sourcePackage))
                || (entry.sourceUrl != null && normalized(entry.sourceUrl).contains(source));
    }

    private static void requirePage(int limit, int offset) {
        if (limit < 1 || limit > MAX_PAGE_SIZE || offset < 0) {
            throw new IllegalArgumentException("INVALID_PAGE");
        }
    }

    List<Entry> listAll() throws IOException {
        return withCatalog(catalog -> catalog.entries(null, null, null, "e.captured_at DESC",
                Integer.MAX_VALUE, 0, null));
    }

    List<Entry> pendingAnalysisEntries(int limit) throws IOException {
        requirePage(limit, 0);
        return withCatalog(catalog -> catalog.pendingAnalysisEntries(limit));
    }

    @FunctionalInterface
    public interface ExcerptWriter<T> {
        T save(Entry current, int removals) throws Exception;
    }

    // Callers acquire the owning MemoryStore first. Notebook writers never acquire
    // MemoryStore. Keep this monitor through the linked-memory transaction.
    public <T> T withCurrentNote(String id, int revision, ExcerptWriter<T> writer) throws Exception {
        synchronized (STORE_LOCK) {
            Entry current = get(id);
            if (current == null || current.revision != revision) throw new IllegalArgumentException("NOTE_CHANGED");
            return writer.save(current, withCatalog(catalog -> catalog.removals(id, cipher)));
        }
    }

    public Entry get(String id) throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> catalog.getEntry(id));
    }

    List<SavedList> listLists() throws IOException {
        return withCatalog(NotebookCatalog::lists);
    }

    List<FilingList> filingLists(String excludedEntryId) throws IOException {
        requireEntryId(excludedEntryId);
        return withCatalog(catalog -> filingLists(catalog, excludedEntryId));
    }

    private static List<FilingList> filingLists(NotebookCatalog catalog, String excludedEntryId) {
        List<FilingList> snapshot = new ArrayList<>();
        for (SavedList list : catalog.lists()) {
            snapshot.add(new FilingList(list.id, list.name, list.rule,
                    catalog.filingExamples(list.id, excludedEntryId)));
        }
        return List.copyOf(snapshot);
    }

    SavedList getList(String id) throws IOException {
        requireListId(id);
        return withCatalog(catalog -> catalog.getList(id));
    }

    SavedList createList(String name, String rule) throws IOException {
        String requestedName = SensitiveText.accept(checkedText(name, MAX_LIST_NAME_LENGTH, false, "INVALID_LIST_NAME"));
        String requestedRule = SensitiveText.accept(checkedText(rule == null ? "" : rule, MAX_RULE_LENGTH, true,
                "INVALID_LIST_RULE"));
        return withCatalog(catalog -> {
            requireUniqueListName(catalog, requestedName, null);
            String id = "list-" + UUID.randomUUID();
            catalog.insertList(id, requestedName, requestedRule);
            notifyChanges(List.of(LISTS_URI));
            return catalog.getList(id);
        });
    }

    SavedList updateList(String id, String name, String rule) throws IOException {
        requireListId(id);
        if (name == null && rule == null) throw new IllegalArgumentException("EDIT_REQUIRED");
        return withCatalog(catalog -> {
            SavedList current = requireList(catalog, id);
            String nextName = name == null ? current.name
                    : SensitiveText.accept(checkedText(name, MAX_LIST_NAME_LENGTH, false, "INVALID_LIST_NAME"));
            String nextRule = rule == null ? current.rule
                    : SensitiveText.accept(checkedText(rule, MAX_RULE_LENGTH, true, "INVALID_LIST_RULE"));
            requireUniqueListName(catalog, nextName, id);
            catalog.updateList(id, nextName, nextRule);
            notifyChanges(nextName.equals(current.name) ? List.of(LISTS_URI) : List.of(LISTS_URI, ENTRIES_URI));
            return catalog.getList(id);
        });
    }

    /** The list's entries return to the inbox, where automatic filing may place them again. */
    void deleteList(String id) throws IOException {
        requireListId(id);
        if (INBOX_ID.equals(id)) throw new IllegalArgumentException("SYSTEM_LIST");
        withCatalog(catalog -> {
            requireList(catalog, id);
            catalog.removeList(id);
            notifyChanges(List.of(LISTS_URI, ENTRIES_URI));
            return null;
        });
    }

    /** @param ids every list once, in the order to show them */
    List<SavedList> reorderLists(List<String> ids) throws IOException {
        return withCatalog(catalog -> {
            List<String> current = new ArrayList<>();
            for (SavedList list : catalog.lists()) current.add(list.id);
            if (ids.size() != current.size() || !new HashSet<>(ids).equals(new HashSet<>(current)))
                throw new IllegalArgumentException("INVALID_LIST_ORDER");
            catalog.orderLists(ids);
            notifyChanges(List.of(LISTS_URI));
            return catalog.lists();
        });
    }

    Entry setReminder(String id, boolean enabled) throws IOException {
        requireEntryId(id);
        Entry changed = withCatalog(catalog -> {
            requireEntry(catalog, id);
            ContentValues values = new ContentValues();
            values.put("place_reminder", enabled);
            catalog.updateEntries(List.of(id), values);
            notifyEntryChanges(List.of(id), false);
            return catalog.getEntry(id);
        });
        NotebookArrivalJob.onEntryChanged(context);
        return changed;
    }

    /** Nightly: looks again at what automatic filing could not place. */
    public void reviewInbox() throws IOException {
        if (NotebookSettings.filing(context) && withCatalog(catalog -> {
            boolean offered = catalog.reviewInbox();
            if (offered) catalogGeneration++;
            return offered;
        })) NotebookFilingJob.schedule(context);
    }

    /** @param description replaces the note when not null, including with an empty one; it excludes appending */
    Entry editEntry(String id, String title, String appendDescription, String description, String listId) throws IOException {
        requireEntryId(id);
        if (appendDescription != null && description != null) throw new IllegalArgumentException("INVALID_DESCRIPTION");
        if (title == null && appendDescription == null && description == null && listId == null) {
            throw new IllegalArgumentException("EDIT_REQUIRED");
        }
        Entry edited = withCatalog(catalog -> {
            Entry entry = requireEntry(catalog, id);
            ContentValues values = new ContentValues();
            if (title != null) {
                values.put("title", SensitiveText.accept(checkedText(title, MAX_TITLE_LENGTH, false, "INVALID_TITLE")));
                values.put("title_edited", true);
            }
            if (appendDescription != null) {
                String appended = SensitiveText.accept(checkedText(appendDescription, MAX_DESCRIPTION_LENGTH, false,
                        "INVALID_DESCRIPTION"));
                String combined = entry.description.isEmpty() ? appended : entry.description + "\n" + appended;
                if (combined.length() > MAX_DESCRIPTION_LENGTH) {
                    throw new IllegalArgumentException("DESCRIPTION_TOO_LONG");
                }
                values.put("description", combined);
            }
            if (description != null) values.put("description", SensitiveText.accept(
                    checkedText(description, MAX_DESCRIPTION_LENGTH, true, "INVALID_DESCRIPTION")));
            if (listId != null) putManualList(catalog, listId, values);
            catalog.updateEntries(List.of(id), values);
            notifyEntryChanges(List.of(id), listId != null
                    && (entry.filingPending || !entry.listId.equals(listId)));
            return catalog.getEntry(id);
        });
        if ((title != null || appendDescription != null || description != null) && !edited.summary.isEmpty()) {
            NotebookArrivalIntent.prepare(context, edited);
            NotebookArrivalJob.onEntryChanged(context);
        }
        return edited;
    }

    List<Entry> moveEntries(List<String> ids, String listId) throws IOException {
        List<String> batch = requireBatch(ids);
        return withCatalog(catalog -> {
            requireEntries(catalog, batch);
            ContentValues values = new ContentValues();
            putManualList(catalog, listId, values);
            catalog.updateEntries(batch, values);
            notifyEntryChanges(batch, true);
            return catalog.getEntries(batch);
        });
    }

    public List<Entry> removeEntries(List<String> ids) throws IOException {
        List<String> batch = requireBatch(ids);
        List<Entry> removed = withCatalog(catalog -> softDelete(catalog, batch));
        NotebookArrivalJob.onEntryChanged(context);
        return removed;
    }

    /** The only way an entry leaves the library. Images already handed out stop working with it. */
    private List<Entry> softDelete(NotebookCatalog catalog, List<String> ids) throws IOException {
        List<Entry> entries = requireEntries(catalog, ids);
        catalog.markDeleted(ids, System.currentTimeMillis());
        // Before anything below can fail: what was read from the old state must stop counting as current.
        catalogGeneration++;
        purge(catalog);
        SealedImage.close(ids);
        for (Entry entry : entries) context.revokeUriPermission(entry.imageUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        notifyEntryChanges(ids, true);
        return entries;
    }

    private static volatile String imageGrants = UUID.randomUUID().toString();
    /** Changes whenever every image grant is withdrawn, so whoever passes grants on knows to ask for them again. */
    static String imageGrants() { return imageGrants; }

    /** Locking the phone ends every image already handed out. Revoking the parent address covers every entry. */
    private static void withdrawImages(Context context) {
        imageGrants = UUID.randomUUID().toString();
        SealedImage.closeAll();
        context.revokeUriPermission(URI.buildUpon().appendPath("images").build(), Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    public List<Entry> restoreEntries(List<String> ids) throws IOException {
        List<String> batch = requireBatch(ids);
        List<Entry> restored = withCatalog(catalog -> {
            catalog.restore(batch, System.currentTimeMillis() - UNDO_MS);
            notifyEntryChanges(batch, true);
            return catalog.getEntries(batch);
        });
        NotebookArrivalJob.onEntryChanged(context);
        return restored;
    }

    /** Removes rows and images whose undo period is over. */
    public void purgeDeleted() throws IOException {
        withCatalog(catalog -> { purge(catalog); return null; });
    }

    private void purge(NotebookCatalog catalog) {
        List<String> purged = catalog.purge(System.currentTimeMillis() - UNDO_MS);
        if (!purged.isEmpty()) catalogGeneration++;
        for (String id : purged) cleanFolder(new File(directory, id));
    }

    private static void putManualList(NotebookCatalog catalog, String listId, ContentValues values)
            throws IOException {
        requireListId(listId);
        requireList(catalog, listId);
        values.put("list_id", listId);
        values.put("list_edited", true);
        values.put("filing_pending", false);
        values.put("filed_at", System.currentTimeMillis());
    }

    private static List<String> requireBatch(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_PAGE_SIZE
                || new HashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException("INVALID_BATCH");
        }
        for (String id : ids) requireEntryId(id);
        return List.copyOf(ids);
    }

    private static List<Entry> requireEntries(NotebookCatalog catalog, List<String> ids) throws IOException {
        List<Entry> entries = catalog.getEntries(ids);
        if (entries.size() != ids.size()) throw new IOException("ENTRY_NOT_FOUND");
        return entries;
    }

    private static Entry requireEntry(NotebookCatalog catalog, String id) throws IOException {
        Entry entry = catalog.getEntry(id);
        if (entry == null) throw new FileNotFoundException("ENTRY_NOT_FOUND");
        return entry;
    }

    private static SavedList requireList(NotebookCatalog catalog, String id) throws IOException {
        SavedList list = catalog.getList(id);
        if (list == null) throw new IOException("LIST_NOT_FOUND");
        return list;
    }

    private static void requireUniqueListName(NotebookCatalog catalog, String name, String id) {
        SavedList match = catalog.listNamed(name);
        if (match != null && !match.id.equals(id)) throw new IllegalArgumentException("LIST_NAME_EXISTS");
    }

    Bitmap previewImage(String id, int maxEdge) throws IOException {
        byte[] image = readImage(id);
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
        int edge = Math.max(bounds.outWidth, bounds.outHeight);
        if (edge <= 0) return null;
        var sample = new BitmapFactory.Options();
        sample.inSampleSize = 1;
        while ((long) maxEdge * sample.inSampleSize < edge) sample.inSampleSize *= 2;
        return BitmapFactory.decodeByteArray(image, 0, image.length, sample);
    }

    byte[] readImage(String id) throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> {
            if (!requireEntry(catalog, id).hasImage()) throw new IOException("IMAGE_UNAVAILABLE");
            return SealedImage.read(cipher, sealedImage(id), id);
        });
    }

    ParcelFileDescriptor openImage(String id) throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> {
            if (!requireEntry(catalog, id).hasImage()) throw new IOException("IMAGE_UNAVAILABLE");
            return SealedImage.descriptor(context, cipher, sealedImage(id), id, () -> live(id));
        });
    }

    private boolean live(String id) throws IOException { return withCatalog(catalog -> catalog.live(id)); }

    Entry getPoseSource(String id) throws IOException {
        requireEntryId(id);
        return withCatalog(catalog -> {
            Entry entry = requireEntry(catalog, id);
            if (!validId(entry.sha256) || entry.sizeBytes <= 0
                    || SealedImage.size(sealedImage(id)) != entry.sizeBytes) throw new IOException("IMAGE_UNAVAILABLE");
            return entry;
        });
    }

    private File sealedImage(String id) throws IOException {
        File image = new File(new File(directory, id), SealedImage.NAME);
        if (!image.isFile()) throw new IOException("IMAGE_UNAVAILABLE");
        return image;
    }

    static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    private static void requireEntryId(String id) {
        if (!validId(id)) throw new IllegalArgumentException("INVALID_ENTRY_ID");
    }

    private static void requireListId(String id) {
        if (id == null || !LIST_ID.matcher(id).matches()) throw new IllegalArgumentException("INVALID_LIST_ID");
    }

    static String verifiedWebUrl(String value) {
        return NotebookSocialSource.verifiedWebUrl(value);
    }

    private static String label(String value, int limit, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        String text = value.strip();
        return text.substring(0, Math.min(text.length(), limit));
    }

    private static String foundLabel(String value, int limit, String fallback) {
        return label(SensitiveText.acceptFound(value, null), limit, fallback);
    }

    private static String filingExampleText(String value) {
        String text = FILING_EXAMPLE_REFERENCES.matcher(value).replaceAll(" ");
        text = FILING_EXAMPLE_WHITESPACE.matcher(text).replaceAll(" ").strip();
        int length = Math.min(text.codePointCount(0, text.length()), MAX_FILING_EXAMPLE_LENGTH);
        return text.substring(0, text.offsetByCodePoints(0, length));
    }

    private static String checkedText(String value, int limit, boolean allowBlank, String error) {
        if (value == null) throw new IllegalArgumentException(error);
        String text = value.strip();
        if ((!allowBlank && text.isEmpty()) || text.length() > limit || text.indexOf(0) >= 0) {
            throw new IllegalArgumentException(error);
        }
        return text;
    }

    private static String normalized(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    private static String defaultListId(String category) {
        for (DefaultList list : DEFAULT_LISTS) {
            if (list.id().equals(category)
                    || (list.legacyName() != null && normalized(list.legacyName()).equals(category))) {
                return list.id();
            }
        }
        return null;
    }

    private static SavedList resolveCategory(NotebookCatalog catalog, String category) {
        String normalizedCategory = normalized(category);
        String defaultId = defaultListId(normalizedCategory);
        SavedList known = defaultId == null ? null : catalog.getList(defaultId);
        if (known == null) known = catalog.listNamed(normalizedCategory);
        return known != null ? known : catalog.getList(INBOX_ID);
    }

    void startTransfer() {
        NotebookTransfer.start(context, directory, false);
    }

    public JSONObject transferStatus(boolean retry) throws JSONException {
        var state = NotebookTransfer.start(context, directory, retry);
        return new JSONObject().put("state", state.state()).put("error", state.error()).put("oldCopy", state.oldCopy());
    }

    static String digest(byte[] content) { return hex(sha256().digest(content)); }

    /** Seals an imported copy, or reopens one that is already sealed. Every original must be present and intact. */
    static void validateTransfer(Context context, File directory) throws IOException {
        openCatalog(context, directory, true).close();
    }

    // Called by the sole transfer worker before publishing "complete". Expensive
    // folder recovery must not serialize provider reads behind STORE_LOCK.
    void openTransferredCatalog() throws IOException {
        NotebookCatalog opened = openCatalog(context, directory, false);
        synchronized (STORE_LOCK) { publish(opened); }
    }

    private void publish(NotebookCatalog opened) {
        sharedCatalog = opened;
        catalogDirectory = directory;
        SealedCache.discardPlain(context);
        LibraryAccess.onLock(context, () -> withdrawImages(context));
    }

    /** @param manifest what the old package says its library holds; returns only if this library holds all of it, readable */
    void requireAll(byte[] manifest) throws IOException {
        // Reading every image takes a while, so it does not hold the store lock. A change meanwhile voids the check.
        long generation = catalogGeneration;
        NotebookCatalog opened = withCatalog(catalog -> catalog);
        LibraryCipher key = cipher.fromDisk();
        try {
            JSONObject old = new JSONObject(new String(manifest, StandardCharsets.UTF_8));
            opened.requireAll(directory, key, old.getJSONArray("entries"), old.getJSONArray("lists"));
        } catch (JSONException cutOff) {
            throw new IOException("NOTEBOOK_MANIFEST_UNAVAILABLE", cutOff);
        } catch (SQLiteException failure) {
            throw new IOException("NOTEBOOK_UNAVAILABLE", failure);
        } finally {
            key.clear();
        }
        withCatalog(catalog -> {
            if (catalog != opened || generation != catalogGeneration) throw new IOException(CHANGED_DURING_CHECK);
            return null;
        });
    }

    private static NotebookCatalog openCatalog(Context context, File directory, boolean strictImages) throws IOException {
        LibraryAccess.require(context);
        Files.createDirectories(directory.toPath());
        NotebookCatalog opened = NotebookCatalog.open(directory, LibraryCipher.get(context),
                db -> importLegacyEntries(directory, db), strictImages, NotebookArrivals.enabled(context));
        try {
            recoverFolders(directory, opened);
            return opened;
        } catch (RuntimeException failure) {
            opened.close();
            throw failure;
        }
    }

    /** Every read and write passes here: unlocked before the catalog is touched, and still unlocked when it answers. */
    private <T> T withCatalog(CatalogWork<T> work) throws IOException {
        LibraryAccess.require(context);
        T result = openedCatalog(work);
        LibraryAccess.require(context);
        return result;
    }

    private <T> T openedCatalog(CatalogWork<T> work) throws IOException {
        var state = NotebookTransfer.start(context, directory, false);
        if (state.state().equals("pending")) throw new IOException("NOTEBOOK_TRANSFER_PENDING");
        if (state.state().equals("failed")) throw new IOException(state.error());
        synchronized (STORE_LOCK) {
            try {
                if (!directory.equals(catalogDirectory)) {
                    // Standalone legacy fixture only. Memory opens on the worker.
                    if (sharedCatalog != null) sharedCatalog.close();
                    publish(openCatalog(context, directory, false));
                }
                return work.run(sharedCatalog);
            } catch (SQLiteException failure) {
                throw new IOException("NOTEBOOK_UNAVAILABLE", failure);
            }
        }
    }

    private static void importLegacyEntries(File directory, NotebookCatalog catalog) throws IOException {
        File[] folders = directory.listFiles(file -> file.isDirectory() && validId(file.getName()));
        if (folders == null) throw new IOException("NOTEBOOK_UNAVAILABLE");
        Arrays.sort(folders, Comparator.comparing(File::getName));
        for (File folder : folders) {
            catalog.insertEntry(readLegacyEntry(catalog, folder));
        }
    }

    private static Entry readLegacyEntry(NotebookCatalog catalog, File folder) throws IOException {
        try {
            byte[] snapshot = Files.readAllBytes(new File(folder, METADATA).toPath());
            JSONObject data = new JSONObject(new String(snapshot, StandardCharsets.UTF_8));
            String id = data.getString("id");
            if (!folder.getName().equals(id)) throw new IOException("INVALID_ENTRY_ID");
            SavedList list = importCategory(catalog, data.getString("category"));
            long capturedAt = data.getLong("capturedAt");
            return new Entry(id, data.getString("title"), list.name, data.getString("sourcePackage"),
                    data.getString("sourceLabel"), data.isNull("sourceUrl") ? null : data.getString("sourceUrl"),
                    capturedAt, data.getString("sha256"), data.getString("mimeType"),
                    data.getLong("sizeBytes"), data.optString("summary"), list.id, "", capturedAt,
                    false, false, "", 0, "", false, "");
        } catch (JSONException e) {
            throw new IOException("NOTEBOOK_METADATA_FAILED", e);
        }
    }

    private static SavedList importCategory(NotebookCatalog catalog, String category) {
        SavedList known = resolveCategory(catalog, category);
        if (!INBOX_ID.equals(known.id) || normalized(category).isEmpty()
                || INBOX_ID.equals(defaultListId(normalized(category)))) return known;
        String id = "legacy-" + hex(sha256().digest(normalized(category).getBytes(StandardCharsets.UTF_8)))
                .substring(0, 48);
        catalog.insertList(id, category.strip(), "");
        return catalog.getList(id);
    }

    // A deleted entry keeps its image until the undo period ends, so ask what is stored, not what is visible.
    private static void recoverFolders(File directory, NotebookCatalog catalog) {
        File[] folders = directory.listFiles(File::isDirectory);
        if (folders == null) return;
        for (File folder : folders) {
            String id = folder.getName();
            if (id.startsWith(PENDING_PREFIX) || (validId(id) && !catalog.stored(id))) {
                cleanFolder(folder);
            } else if (validId(id)) {
                try {
                    clearPlainFiles(folder);
                } catch (IOException failure) {
                    Log.w(TAG, "Unable to clear migrated metadata: " + LibraryAccess.code(failure));
                }
            }
        }
    }

    // Reached only once the sealed catalog is open, so the encrypted copies have been verified.
    private static void clearPlainFiles(File folder) throws IOException {
        if (new File(folder, SealedImage.NAME).isFile()) Files.deleteIfExists(new File(folder, PLAIN_IMAGE).toPath());
        Files.deleteIfExists(new File(folder, METADATA).toPath());
        Files.deleteIfExists(new File(folder, METADATA + ".tmp").toPath());
    }

    private static void clearFolder(File folder) throws IOException {
        Files.deleteIfExists(new File(folder, SealedImage.NAME).toPath());
        Files.deleteIfExists(new File(folder, PLAIN_IMAGE).toPath());
        clearPlainFiles(folder);
        Files.deleteIfExists(folder.toPath());
    }

    private static void cleanFolder(File folder) {
        try {
            clearFolder(folder);
        } catch (IOException failure) {
            Log.w(TAG, "Unable to clear an unreferenced screenshot: " + LibraryAccess.code(failure));
        }
    }

    private static void syncDirectory(File directory) throws ErrnoException {
        FileDescriptor fd = Os.open(directory.getPath(), OsConstants.O_RDONLY, 0);
        try {
            Os.fsync(fd);
        } finally {
            Os.close(fd);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder out = new StringBuilder(digest.length * 2);
        for (byte value : digest) out.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return out.toString();
    }
}
