package org.taku.musicwidgets;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MusicControlTest {
    private static final String CLIENT = "org.agentos.permission.AGENT_CLIENT";
    private static final String VIDEO = "Zi_XLOBDo_Y";
    private static final String OVERRIDE = "kffacxfA7G4";

    private static JSONObject call(Context ctx, String method, JSONObject input) {
        MusicControlProvider provider = new MusicControlProvider();
        provider.attach(ctx);
        return new JSONObject(provider.call(method, input.toString(), null).getString("result", ""));
    }

    public static void bind(Context ctx, int id, String source) {
        ctx.grantPermission(CLIENT, true);
        JSONObject reply = call(ctx, "configure", new JSONObject().put("appWidgetId", id).put("source", source));
        equal(true, reply.getBoolean("ok"));
    }

    public static void run(Context ctx) {
        AppWidgetManager.reset();
        AppWidgetManager widgets = AppWidgetManager.getInstance(ctx);
        widgets.register(21, new ComponentName(ctx, Vinyl.class));
        widgets.register(22, new ComponentName(ctx, Video.class));
        widgets.register(23, new ComponentName(ctx, Vinyl.class));
        android.app.PendingIntent menu = Widget.pi(ctx, 22, "menu", Sessions.Y, true);
        equal(Setup.class, menu.intent.componentClass);
        equal(true, (menu.flags & android.app.PendingIntent.FLAG_IMMUTABLE) != 0);
        equal(22, menu.intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1));

        Setup setup = new Setup();
        setup.setPrefsDir(ctx.getPrefsDir());
        setup.setIntent(new android.content.Intent("android.appwidget.action.APPWIDGET_CONFIGURE")
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 22));
        setup.onCreate(null);
        equal(false, setup.finished);
        setup.finishSave("video", Sessions.Y);
        equal(android.app.Activity.RESULT_OK, setup.resultCode);
        equal(22, setup.resultIntent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1));
        Setup unknown = new Setup();
        unknown.setIntent(new android.content.Intent("android.appwidget.action.APPWIDGET_CONFIGURE")
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 999));
        unknown.onCreate(null);
        equal(true, unknown.finished);
        equal(android.app.Activity.RESULT_CANCELED, unknown.resultCode);

        JSONObject vinyl = new JSONObject().put("appWidgetId", 21);
        JSONObject video = new JSONObject().put("appWidgetId", 22);
        try {
            call(ctx, "configure", vinyl);
            throw new AssertionError("Unsigned caller configured a widget");
        } catch (SecurityException expected) {}
        ctx.grantPermission(CLIENT, true);
        equal("spotify", call(ctx, "configure", vinyl).getJSONObject("result").getString("source"));
        equal("youtube_music", call(ctx, "configure", video).getJSONObject("result").getString("source"));
        equal("SOURCE_IN_USE", call(ctx, "configure", vinyl.put("source", "youtube_music")).getString("code"));
        equal("SOURCE_IN_USE", call(ctx, "configure", new JSONObject().put("appWidgetId", 23).put("source", "spotify")).getString("code"));
        equal("UNSUPPORTED_SOURCE", call(ctx, "configure", video.put("source", "spotify")).getString("code"));
        equal(Sessions.S, Widget.source(ctx, 21));
        equal(Sessions.Y, Widget.source(ctx, 22));
        // The picker releases the old binding through the very same guard.
        Bindings.save(ctx, 22, "entry", "");
        equal("youtube_music", call(ctx, "configure", vinyl).getJSONObject("result").getString("source"));

        MediaController song = controller("Billie Jean", "Michael Jackson");
        ctx.getApplicationContext().getSystemService(MediaSessionManager.class).setActiveSessions(Collections.singletonList(song));
        String catalogue = catalogue();
        equal(VIDEO, YouTubeMusicSearch.candidate(new JSONObject(catalogue), "Billie Jean", "Michael Jackson"));
        equal(VIDEO, YouTubeMusicSearch.candidate(new JSONObject(catalogue.replace("Billie Jean", "Billie Jean (Official Video)")), "Billie Jean", "Michael Jackson"));
        equal(null, YouTubeMusicSearch.candidate(new JSONObject(catalogue), "Billie Jean (Live)", "Michael Jackson"));
        equal(null, YouTubeMusicSearch.candidate(new JSONObject(catalogue), "Billie Jean", "Someone Else"));
        equal(null, YouTubeMusicSearch.candidate(new JSONObject(catalogue.replace("TYPE_OMV", "TYPE_UGC")), "Billie Jean", "Michael Jackson"));
        JSONObject embed = new JSONObject().put("type", "video").put("html", "<iframe src=\"https://www.youtube.com/embed/" + VIDEO + "?feature=oembed\"></iframe>");
        equal(true, YouTubeMusicSearch.offersEmbed(embed, VIDEO));
        equal(false, YouTubeMusicSearch.offersEmbed(embed, OVERRIDE));

        ArrayDeque<Runnable> workers = new ArrayDeque<>();
        AtomicInteger attempts = new AtomicInteger();
        AtomicLong clock = new AtomicLong();
        Bindings.save(ctx, 21, "entry", "");
        Bindings.save(ctx, 22, "video", Sessions.Y);
        ArrayDeque<Runnable> wakeups = new ArrayDeque<>();
        VideoLookup lookup = new VideoLookup((title, artist) -> attempts.incrementAndGet() == 1 ? null : VIDEO, workers::add, clock::get, (task, delay) -> {
            equal(VideoLookup.COOLDOWN_MS, delay);
            wakeups.add(task);
        });
        VideoSource.Track track = VideoSource.current(song);
        lookup.request(ctx, track);
        lookup.request(ctx, track);
        equal(1, workers.size());
        equal(0, attempts.get());
        workers.remove().run();
        for (int i = 0; i < 100; i++) lookup.request(ctx, track);
        equal(0, workers.size());
        equal(1, wakeups.size());
        clock.addAndGet(VideoLookup.COOLDOWN_MS);
        wakeups.remove().run();
        workers.remove().run();
        equal(2, attempts.get());
        equal("youtube/" + VIDEO, VideoSource.widgetDescriptor(ctx, song));
        Context restarted = new Context();
        restarted.setPrefsDir(ctx.getPrefsDir());
        equal("youtube/" + VIDEO, VideoSource.descriptor(restarted, song));
        equal("unavailable", VideoSource.descriptor(ctx, controller("Billie Jean (Live)", "Michael Jackson")));

        equal("INVALID_ARGUMENT", call(ctx, "link-mv", new JSONObject().put("url", "https://example.org/watch?v=" + VIDEO)).getString("code"));
        equal("TRACK_CHANGED", call(ctx, "link-mv", new JSONObject().put("videoId", OVERRIDE).put("title", "Wrong track")).getString("code"));
        JSONObject explicit = call(ctx, "link-mv", new JSONObject().put("url", "https://youtu.be/" + OVERRIDE));
        equal(OVERRIDE, explicit.getJSONObject("result").getString("videoId"));
        equal(false, VideoSource.storeSearchResult(ctx, track, VIDEO));
        equal("youtube/" + OVERRIDE, VideoSource.descriptor(ctx, song));
        ctx.getApplicationContext().getSystemService(MediaSessionManager.class).setActiveSessions(Collections.emptyList());
        equal("NO_MEDIA_SESSION", call(ctx, "link-mv", new JSONObject().put("videoId", VIDEO)).getString("code"));
        equal(true, call(ctx, "link-mv", new JSONObject().put("videoId", VIDEO).put("title", "Other").put("artist", "Artist")).getBoolean("ok"));
        equal("youtube/" + VIDEO, VideoSource.descriptor(ctx, controller("Other", "Artist")));
    }

    private static MediaController controller(String title, String artist) {
        MediaController c = new MediaController(Sessions.Y, new MediaSession.Token("session"));
        c.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist).build());
        return c;
    }

    private static String catalogue() {
        // Only the fields used from a Music web search response are needed.
        JSONObject config = new JSONObject().put("watchEndpointMusicConfig", new JSONObject().put("musicVideoType", "MUSIC_VIDEO_TYPE_OMV"));
        JSONObject watch = new JSONObject().put("videoId", VIDEO).put("watchEndpointMusicSupportedConfigs", config);
        JSONObject song = new JSONObject().put("text", "Billie Jean").put("navigationEndpoint", new JSONObject().put("watchEndpoint", watch));
        JSONObject artist = new JSONObject().put("text", "Michael Jackson");
        JSONArray columns = new JSONArray();
        for (JSONObject run : new JSONObject[]{ song, artist }) {
            JSONObject content = new JSONObject().put("text", new JSONObject().put("runs", new JSONArray().put(run)));
            columns.put(new JSONObject().put("musicResponsiveListItemFlexColumnRenderer", content));
        }
        JSONObject row = new JSONObject().put("musicResponsiveListItemRenderer", new JSONObject().put("flexColumns", columns));
        JSONObject shelf = new JSONObject().put("musicShelfRenderer", new JSONObject().put("contents", new JSONArray().put(row)));
        JSONObject section = new JSONObject().put("sectionListRenderer", new JSONObject().put("contents", new JSONArray().put(shelf)));
        JSONObject tab = new JSONObject().put("tabRenderer", new JSONObject().put("content", section));
        return new JSONObject().put("contents", new JSONObject().put("tabbedSearchResultsRenderer",
            new JSONObject().put("tabs", new JSONArray().put(tab)))).toString();
    }

    private static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
