package ai.taku.lab.claw;

import android.content.*;
import android.net.Uri;
import android.database.Cursor;
import android.os.*;
import org.json.*;
import static ai.taku.lab.claw.Works.*;

/** Agent sees the same account and state as the UI. It can open the same review
 * dialog, but cannot grant browser authorization or approve a release via extras. */
public final class CollectionProvider extends ContentProvider {
    static void trusted(Context context) {
        int uid = Binder.getCallingUid();
        if (uid != 0 && uid != 1000 && uid != 2000 && context.getPackageManager()
                .checkSignatures(uid, 1000) != android.content.pm.PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("trusted_caller_required");
    }

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Context context = getContext();
        trusted(context);
        long token = Binder.clearCallingIdentity();
        Bundle out = new Bundle();
        try {
            if ("check".equals(method) || "connect".equals(method) || "availability".equals(method)) {
                boolean availability = "availability".equals(method);
                String legacy = availability ? (extras == null ? null : extras.getString("owner")) : arg;
                String owner = Library.hasProvider(context) ? Library.current(context) : legacy;
                if (availability) host(arg == null ? "" : arg);
                check(owner != null && owner.matches(HEX), "invalid_owner");
                if ("connect".equals(method)) {
                    context.startActivity(new Intent(context, MainActivity.class)
                            .putExtra("owner", owner).putExtra("connectOnly", true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
                    out.putString("state", "opened");
                    return out;
                }
                MainActivity.TASKS.execute(() -> {
                    try {
                        Publisher cli = new Publisher(context, owner);
                        if (availability) cli.availability(arg);
                        else if (cli.connect()) cli.capacity();
                        else Publisher.safeLog("authorization", "required");
                    } catch (Exception e) {
                        String code = e.getMessage();
                        Publisher.safeLog(availability ? "availability" : "check",
                                code != null && code.matches("[a-z_]{1,60}") ? code : "unavailable");
                    }
                });
                out.putString("state", "checking");
                return out;
            }
            Library library = new Library(context, Library.current(context));
            if ("list".equals(method)) {
                JSONArray items = new JSONArray();
                for (String sha : library.all()) {
                    JSONObject live = library.state("live", sha), pending = library.state("pending", sha);
                    JSONObject item = new JSONObject().put("sha256", sha).put("at", library.time(sha))
                            .put("selected", sha.equals(library.selected()))
                            .put("progress", library.progress(sha))
                            .put("pending", pending != null && sha.equals(pending.getString("sha")));
                    WebBundle.Info web = library.webInfo(sha);
                    if (web != null) item.put("project", web.project()).put("version", web.version())
                            .put("stickers", web.count()).put("format", "web");
                    if (live != null && live.getJSONObject("works").has(sha)) {
                        item.put("lastPublishedUrl", link(live, library.owner, sha))
                                .put("lastMarketplace", live.getString("marketplace"));
                    }
                    items.put(item);
                }
                out.putString("works", items.toString());
            } else {
                check("open".equals(method) || "share".equals(method), "invalid_method");
                check(library.html(arg).isFile(), "work_missing");
                context.startActivity(new Intent(context, MainActivity.class)
                        .putExtra("owner", library.owner).putExtra("sha", arg)
                        .putExtra("share", "share".equals(method))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
                out.putString("state", "opened");
            }
        } catch (Exception e) {
            String message = e.getMessage();
            out.putString("error", message != null && message.matches("[a-z_]{1,48}") ? message : "unavailable");
        } finally { Binder.restoreCallingIdentity(token); }
        return out;
    }

    @Override public Cursor query(Uri uri,String[] p,String s,String[] a,String sort) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri,ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri,String s,String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri,ContentValues v,String s,String[] a) { throw new UnsupportedOperationException(); }
}
