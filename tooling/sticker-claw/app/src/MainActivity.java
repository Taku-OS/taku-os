package ai.taku.lab.claw;

import android.app.*;
import android.os.Bundle;
import android.view.*;
import android.graphics.*;
import android.widget.*;
import android.content.*;
import android.text.InputType;
import java.io.*;
import java.util.concurrent.*;
import java.util.*;
import org.json.*;
import static ai.taku.lab.claw.Works.*;

public final class MainActivity extends Activity {
    static final ExecutorService TASKS = Executors.newSingleThreadExecutor();
    private static volatile VerifiedLink recent;
    private LinearLayout root;
    private GameView game;
    private WebBundle.Info web;
    private TextView note;
    private Button button, collection;
    private Library library;
    private Publisher publisher;
    private PublishIsland island;
    private String sha;
    private boolean busy;
    private boolean unlocked, connectOnly;
    private Runnable afterResume;
    private volatile boolean resumed;

    interface Job { void run() throws Exception; }
    private int dp(int n) { return Math.round(getResources().getDisplayMetrics().density * n); }
    private void ui(Runnable action) {
        runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) action.run(); });
    }

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xfffff6e6);
        root.setOnApplyWindowInsetsListener((v,w) -> {
            Insets in = w.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(in.left, in.top, in.right, in.bottom);
            return w;
        });
        setContentView(root);
        getWindow().getInsetsController().setSystemBarsAppearance(24, 24);
        collection = new Button(this, null, android.R.attr.borderlessButtonStyle);
        collection.setText("My claw machines  ▾");
        collection.setTextColor(0xff684736);
        collection.setVisibility(View.GONE);
        collection.setOnClickListener(v -> choose());
        root.addView(collection, new LinearLayout.LayoutParams(-1, dp(38)));
        note = new TextView(this);
        note.setGravity(Gravity.CENTER);
        note.setTextSize(14);
        note.setTextColor(0xff684736);
        note.setPadding(dp(16), dp(10), dp(16), dp(10));
        root.addView(note);
        button = new Button(this);
        button.setAllCaps(false);
        root.addView(button);
        try {
            Intent entry = getIntent();
            connectOnly = entry.getBooleanExtra("connectOnly", false);
            String owner = connectOnly && !Library.hasProvider(this)
                    ? entry.getStringExtra("owner") : Library.current(this);
            if (owner.isEmpty()) {
                status("Ask Taku in WhatsApp to make a claw machine. It will open here when ready.", null, null);
                return;
            }
            library = new Library(this, owner);
            if (connectOnly) {
                status("Connect to Taku Sites to check your account and available storage.\nThis step won’t create a site or upload your game.",
                        "Connect to Taku Sites", this::connectAndOpen);
                return;
            }
            boolean trusted = owner.equals(entry.getStringExtra("owner"));
            if (entry.hasExtra("owner") && !trusted) {
                AccountHelp.show(this, new IOException("account_changed"), false);
                return;
            }
            sha = trusted ? entry.getStringExtra("sha") : library.selected();
            if (sha == null || sha.isEmpty()) {
                status("No games yet. Ask Taku to make one in WhatsApp.", null, null);
                return;
            }
            // On older builds only a DUMP-protected import can open the game offline.
            if (!Library.hasProvider(this) && !trusted) {
                status("Verify your Taku Sites account to reopen this game.", "Verify account", this::connectAndOpen);
            } else {
                island = new PublishIsland(this, library.owner, sha);
                boolean fromIsland = entry.getBooleanExtra("islandShare", false);
                boolean fresh = b == null && (entry.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0;
                if (fromIsland) {
                    // A stale tap must never open the publication flow or send a cached URL for another account.
                    island.post("clear");
                    check(trusted, "account_changed");
                    checkReturn(library.state("live", sha), library.state("pending", sha), library.owner, sha);
                }
                openGame();
                if (fresh && trusted && (fromIsland || entry.getBooleanExtra("share", false)))
                    afterResume = this::share;
            }
        } catch (Exception e) { error(e); }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (library == null || isFinishing()) return;
        try { verifyOwner(); }
        catch (Exception e) {
            if (!AccountHelp.show(this, e, false)) finish();
            return;
        }
        runPending();
    }

    private void runPending() {
        if (!resumed || busy) return;
        Runnable action = afterResume;
        afterResume = null;
        if (action != null) action.run();
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (game != null) {
            root.removeView(game);
            game.destroy();
        }
        super.onDestroy();
    }

    private void openGame() throws Exception {
        if (island == null) island = new PublishIsland(this, library.owner, sha);
        library.select(sha);
        unlocked = true;
        web = library.webInfo(sha);
        if (web == null) {
            game = new GameView(this, library.html(sha), library.owner, this::share);
            root.addView(game, 1, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        collection.setVisibility(library.all().size() > 1 ? View.VISIBLE : View.GONE);
        progress("");
        // Always serialize with publish: a tap during prepacking waits for exactly
        // this output. No publisher login, account lookup over the network or upload.
        TASKS.execute(() -> {
            try {
                verifyOwner();
                if (library.state("pending", sha) != null) return;
                JSONObject live = library.state("live", sha);
                if (live != null && live.getJSONObject("works").has(sha)) return;
                if (publisher == null) publisher = new Publisher(this, library.owner);
                new Publication(library, publisher, sha, ignored -> {}).prepack();
                Publisher.safeLog("prepack", "ready");
            } catch (Exception error) {
                // The game stays usable. A later share can rerun the local packer.
                Publisher.safeLog("prepack", "deferred");
            }
        });
    }

    private void choose() {
        if (busy) return;
        try {
            List<String> all = library.all();
            String[] titles = new String[all.size()];
            for (int i=0; i<all.size(); i++) {
                String key = all.get(i);
                JSONObject live = library.state("live", key), pending = library.state("pending", key);
                String suffix = pending != null && key.equals(pending.getString("sha")) ? "Pending" :
                        live != null && live.getJSONObject("works").has(key) ? "Published" : "On device";
                titles[i] = String.format(Locale.ROOT, "%1$tm/%1$td %1$tH:%1$tM   %2$s   %3$s",
                        new Date(library.time(key)), key.substring(0, 6), suffix);
            }
            new AlertDialog.Builder(this).setTitle("My claw machines").setItems(titles, (d,i) -> {
                if (all.get(i).equals(sha)) return;
                startActivity(new Intent(this, MainActivity.class).putExtra("owner", library.owner)
                        .putExtra("sha", all.get(i)).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            }).setNegativeButton("Cancel", null).show();
        } catch (Exception e) { error(e); }
    }

    private void progress(String message) {
        if (message.isEmpty() && web != null) {
            status(web.project() + " · " + web.version().substring(0,12) + "\n"
                    + web.count() + " sticker pairs. Open the game in Taku Chat to play.\n"
                    + "Sharing makes the game code, original stickers and 3D models public.",
                    "Review sharing", this::share);
        } else status(message, null, null);
    }
    private void status(String message, String label, Runnable click) {
        ui(() -> {
            note.setText(message);
            if (library != null && sha != null) library.progress(sha, message);
            note.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
            button.setVisibility(label == null ? View.GONE : View.VISIBLE);
            button.setText(label);
            button.setOnClickListener(click == null ? null : v -> click.run());
        });
    }

    private void job(Job job) {
        if (busy) return;
        busy = true;
        TASKS.execute(() -> {
            try {
                verifyOwner();
                if (publisher == null) publisher = new Publisher(this, library.owner);
                job.run();
            } catch (Exception e) { ui(() -> error(e)); }
            finally { ui(() -> { busy = false; runPending(); }); }
        });
    }

    private void error(Exception e) {
        String code = e.getMessage();
        if (code == null || !code.matches("[a-zA-Z0-9_]{1,80}")) code = e.getClass().getSimpleName();
        Publisher.safeLog("blocked", code);
        // A local owner denial must not start browser login or resume a pending publish.
        // A mismatch in Publisher alone still uses the separate Sites authorization below.
        if ("account_changed".equals(code) && library != null) {
            try { verifyOwner(); }
            catch (IOException local) { if (AccountHelp.show(this, local, false)) return; }
        } else if (AccountHelp.show(this, e, false)) return;
        String detail = publisher == null ? "" : publisher.errorDetails();
        String text = switch (code) {
            case "account_changed" -> "Use the account that created this game to authorize Taku Sites in your browser.";
            case "invalid_slug", "protected_site", "sites_slug_unavailable" -> "That site name is unavailable. Try another one. Your existing sites are safe.";
            case "sites_not_eligible" -> detail.contains("SITE_LIMIT_REACHED")
                    ? "You’ve reached your site limit. Your games are saved. Try again once you have room for another site."
                    : "This account can’t create a site right now. Your existing sites and games are safe.";
            case "sites_login_required", "sites_scope_required" -> "Authorize this account to publish to Taku Sites in your browser.";
            case "sites_network_unavailable", "UnknownHostException" -> "Can’t connect to Taku Sites. Keep Claw Club open and check your connection.";
            case "timeout", "sites_upload_incomplete", "sites_material_incomplete" ->
                    "We couldn’t confirm publication. Your progress is saved. We’ll check the site before retrying.";
            case "deployment_failed" -> "Deployment failed or the site is disabled. Your progress is saved. Retrying will only check site status.";
            case "upload_not_authorized" -> "This account needs permission to upload assets. Check your Sites permissions in the browser.";
            case "upload_unavailable", "upload_undeclared" -> "This site doesn’t support permanent assets yet.";
            case "sites_api_error" -> detail.contains("SITE_STORAGE_LIMIT_REACHED")
                    ? "You’re out of storage for assets. Your game and progress are saved."
                    : detail.contains("SITE_LIMIT_REACHED") ? "You’ve reached your site limit. Your existing sites are safe."
                    : "Taku Sites declined the request. See details below. Your game is saved.";
            case "guest_document_changed", "guest_content_type", "guest_document_too_large" ->
                    "The public page doesn’t match this game. Sharing is paused.";
            case "guest_network", "guest_cookie_handler" -> "The site is live. We couldn’t verify the link yet. Try again.";
            case "sites_access_denied" -> "This account can’t publish to Taku Sites.";
            case "no_storage" -> "There’s not enough space for permanent assets. Your site and local game are safe.";
            case "ARTIFACT_TOO_LARGE", "artifact_too_large", "MATERIAL_LIMIT", "OBJECT_TOO_LARGE" ->
                    "This update exceeds the site limit. Your local game and previous links are safe.";
            case "release_changed", "site_not_owned", "target_changed", "history_changed", "HISTORY_DIGEST_MISMATCH" ->
                    "The site or local archive has changed. We stopped the update to protect existing links.";
            case "other_work_pending" -> "Open the pending game in My claw machines to finish publishing it first.";
            case "sites_build_changed", "sites_listing_changed", "sites_target_changed", "approval_changed" ->
                    "Review the build, destination and listing again. Your previous approval has expired.";
            case "publisher_refresh_unavailable" -> "We couldn’t renew access. Please retry. Your progress is saved.";
            default -> "Check your connection or try again later.";
        };
        if (code.startsWith("guest_http_")) text = "The site is live. The game isn’t available at the public link yet. Try again shortly.";
        if ("publisher_refresh_unavailable".equals(code) && library != null) {
            progress("We couldn’t confirm renewal. Your existing access and progress are saved.");
            new AlertDialog.Builder(this).setTitle("Couldn’t renew access")
                    .setMessage("Retry or authorize the same account again in your browser." + detail)
                    .setNegativeButton("Cancel", null)
                    .setNeutralButton("Authorize again", (dialog,i) -> authorize())
                    .setPositiveButton("Retry", (dialog,i) -> connectAndOpen()).show();
            return;
        }
        boolean login = Set.of("account_changed","sites_login_required","sites_scope_required").contains(code);
        Runnable retry = login ? this::authorize : unlocked ? this::share : this::recreate;
        status(text + "\n" + code + detail, library == null ? "Reopen" : login ? "Authorize" : "Retry", retry);
    }

    private void authorize() { job(this::login); }
    private void connectAndOpen() {
        if (!busy) {
            progress("Checking Taku Sites access…");
            job(() -> { if (publisher.connect()) proceed(); else login(); });
        }
    }
    private void share() {
        if (busy) return;
        try {
            verifyOwner();
            VerifiedLink checked = recent;
            if (checked != null && Library.hasProvider(this) && library.state("pending", sha) == null
                    && checked.valid(library.state("live", sha), library.owner, sha, android.os.SystemClock.elapsedRealtime())) {
                send(checked.url());
                return;
            }
            recent = null;
        } catch (Exception e) { error(e); return; }
        connectAndOpen();
    }


    private void login() throws Exception {
        progress("Authorize the same Taku account in your browser, then return to Claw Club.");
        publisher.reconnect(url -> ui(() -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, url).setPackage("com.android.chrome")); }
            catch (ActivityNotFoundException e) { progress("Install Chrome and try again."); }
        }));
        // Some devices suspend the app's network as soon as the browser is on top.
        // A successful callback is durable. Wait for the owner's return before whoami.
        progress("Access granted. Return to Claw Club to verify your account.");
        ui(() -> afterResume = () -> job(() -> {
            progress("Verifying your Taku Sites account…");
            check(publisher.authenticated(), "account_changed");
            proceed();
        }));
    }

    private void verifyOwner() throws IOException {
        if (!connectOnly || Library.hasProvider(this)) library.verify();
    }

    private void proceed() throws Exception {
        verifyOwner();
        if (connectOnly) {
            JSONObject contract = publisher.capacity();
            long bytes = contract.getJSONObject("owner_assets").getJSONObject("policy").getLong("availableBytes");
            long code = contract.getJSONObject("artifact_limits").getLong("releaseBytes");
            status(String.format(Locale.ROOT, "Connected to Taku Sites.\n%.2f MiB available for assets. Build limit of %.2f MiB."
                    + "\nNothing was uploaded. We’ll check your site limit when you choose a name.", bytes/1048576d, code/1048576d), "Back", this::finish);
            return;
        }
        if (!unlocked) {
            ui(() -> { try { openGame(); } catch (Exception e) { error(e); } });
            return;
        }
        Publication flow = new Publication(library, publisher, sha, this::progress);
        if (flow.published()) {
            if (!flow.legacyPage()) { deliver(flow); return; }
            ui(() -> {
                progress("");
                new AlertDialog.Builder(this).setTitle("Share Claw Club")
                        .setMessage("The current link opens in Chinese. You can publish an English version with a new link. The original will stay available.")
                        .setPositiveButton("English link", (d,i) -> job(() -> prepareShare(flow)))
                        .setNeutralButton("Original link", (d,i) -> job(() -> deliver(flow)))
                        .setNegativeButton("Cancel", null).show();
            });
            return;
        }
        prepareShare(flow);
    }

    private void prepareShare(Publication flow) throws Exception {
        flow.prepare();
        if (flow.resuming()) {
            Request request = flow.restore();
            String listing = library.state("pending", sha).getString("listing");
            if (flow.acknowledged()) runPublication(flow, request, listing);
            else showConfirmation(flow, request, listing);
        } else if (flow.slug() != null) {
            showConfirmation(flow, flow.review(flow.slug()), null);
        } else ui(() -> askName(flow));
    }

    private void askName(Publication flow) {
        progress("");
        EditText slug = new EditText(this);
        slug.setSingleLine();
        slug.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        slug.setHint("Enter the part before .taku.site");
        new AlertDialog.Builder(this).setTitle("Choose a site name")
                .setMessage("Choose a new name for your game. Your existing sites won’t be overwritten.")
                .setView(slug).setNegativeButton("Cancel", null)
                .setPositiveButton("Check name", (dialog, i) -> {
                    String choice = slug.getText().toString().trim();
                    job(() -> showConfirmation(flow, flow.review(choice), null));
                }).show();
    }

    private void showConfirmation(Publication flow, Request request, String confirmed) throws Exception {
        boolean create = request.project.isEmpty();
        JSONObject report = request.build.report;
        String summary = String.format(Locale.ROOT,
                "%s\nhttps://%s%s\n\nToys · %d     Stickers · %d     Games · %d\nWeb page and models — %.2f MiB\nPermanent public assets — %.2f MiB\nBuild %s\n\n",
                request.target, request.hostname, path(request.build.page), request.build.count, request.build.count,
                report.getJSONObject("works").length(), report.getLong("codeBytes")/1048576d,
                report.getLong("materialBytes")/1048576d, request.digest.substring(0, 12));
        if (web != null) summary += "Taku account fingerprint · " + request.owner.substring(0,12) + "\n"
                + web.project() + " · " + web.version().substring(0,12)
                + "\nGame code, models and original stickers will be publicly accessible.\n"
                + WebBundle.qualityNotice(report);
        if (!request.build.page.equals(sha)) summary += "New English link. Existing links will keep working.\n";
        if (create && confirmed == null) summary += request.slotSummary + "\n";
        if (!create) summary += "Your choice applies to the entire site.\n";
        String message = summary + (confirmed == null
                ? "Anyone with the link can play. Also list this site on Taku Marketplace?"
                : "Resume public deployment " + ("public".equals(confirmed) ? "with" : "without") + " a Marketplace listing?");
        ui(() -> {
            progress("");
            AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                    .setTitle(create ? "Publish and share" : "Update and share").setMessage(message)
                    .setNegativeButton("Cancel", null);
            if (confirmed == null) {
                dialog.setNeutralButton(create ? "Publish & list" : "Update & list",
                        (d,i) -> publish(flow, request, "public"));
                dialog.setPositiveButton(create ? "Publish only" : "Update only",
                        (d,i) -> publish(flow, request, "private"));
            } else dialog.setPositiveButton("Continue", (d,i) -> publish(flow, request, confirmed));
            dialog.show();
        });
    }

    private void publish(Publication flow, Request request, String listing) {
        if (busy) return;
        job(() -> runPublication(flow, request, listing));
    }

    private void runPublication(Publication flow, Request request, String listing) throws Exception {
        Intent service = new Intent(this,ConnectionService.class).setAction("publish");
        boolean started = false;
        try {
            try { started = startForegroundService(service) != null; }
            catch (RuntimeException unavailable) { Publisher.safeLog("transfer","foreground_unavailable"); }
            publisher.island = island;
            island.post(flow.acknowledged() ? "deploy" : "start");
            if (flow.publishRecovering(request, listing)) deliver(flow);
            else {
                island.post("clear");
                status("Deployment isn’t confirmed yet. Your progress is saved. Check again later without re-uploading.", "Check status", this::share);
            }
        } catch (Exception failure) {
            island.post("clear");
            throw failure;
        } finally {
            publisher.island = null;
            if (started) stopService(service);
        }
    }

    private void deliver(Publication flow) throws Exception {
        if (publisher.island != null) island.post("verify");
        progress("Checking the published game…");
        JSONObject record = flow.verifiedForDelivery();
        String link = link(record, library.owner, sha);
        progress("Verifying the public link…");
        GuestPage.verify(library.folder(record.getString("folder")), record, library.owner, sha);
        verifyOwner();
        recent = flow.legacyPage() ? null :
                VerifiedLink.remember(record, library.owner, sha, android.os.SystemClock.elapsedRealtime());
        Publisher.safeLog("guest", "html_verified");
        String result = "Site live · Marketplace listing " + Publication.marketplace(record.getString("marketplace"));
        if (record.optBoolean("retryListing")) {
            String decision = "public".equals(record.getString("listing")) ? "list" : "unlist";
            status(result, "Verify and share", this::share);
            runOnUiThread(() -> {
                if (!readyForShare(link)) return;
                progress(result);
                new AlertDialog.Builder(this).setTitle("Site live. Check listing.")
                        .setMessage("If you changed the listing in the dashboard, choose Share link only. Otherwise, should we " + decision + " this site on Taku Marketplace?")
                        .setNeutralButton("Share link only", (d,i) -> send(link))
                        .setPositiveButton("Retry " + decision + "ing", (d,i) -> job(() -> {
                            flow.retryListing();
                            deliver(flow);
                        })).setNegativeButton("Cancel", null).show();
            });
            return;
        }
        status(result, "Share again", this::share);
        // This callback also runs after the activity has left the foreground or been destroyed.
        runOnUiThread(() -> send(link));
    }

    private boolean readyForShare(String link) {
        try {
            verifyOwner();
            JSONObject live = library.state("live", sha);
            checkReturn(live, library.state("pending", sha), library.owner, sha);
            check(link.equals(link(live, library.owner, sha)), "target_changed");
        } catch (Exception e) {
            island.post("clear");
            ui(() -> error(e));
            return false;
        }
        boolean interactive = getSystemService(android.os.PowerManager.class).isInteractive();
        boolean locked = getSystemService(KeyguardManager.class).isKeyguardLocked();
        if (!directShare(resumed, isFinishing() || isDestroyed(), interactive, locked)) {
            island.post("ready");
            return false;
        }
        island.post("clear");
        return true;
    }

    private void send(String link) {
        if (!readyForShare(link)) return;
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "I turned my stickers into 3D toys. Come catch one in Claw Club! 🐾\n" + link);
        try { startActivity(send.setPackage("com.whatsapp")); }
        catch (ActivityNotFoundException e) { startActivity(Intent.createChooser(send.setPackage(null), "Share Claw Club")); }
    }

}
