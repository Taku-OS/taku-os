package org.taku.musicwidgets;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** A single user-initiated request. No persisted UI data, taps by coordinates or global actions. */
public final class VideoMode extends AccessibilityService {
    private static VideoMode service;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String source;
    private String beforeVideoId;
    private VideoSource.Track beforeTrack;
    private long deadline;
    private int expandAttempts;
    private long mayExpandAt;
    private boolean resumed;
    private boolean clickedVideo;
    private boolean reachedSource;
    private long nextScan;
    private final Runnable inspect = this::inspectPlayer;

    static void request(String source) {
        if (service != null && Sessions.valid(source)) service.begin(source);
    }

    @Override protected void onServiceConnected() { service = this; }
    @Override public void onInterrupt() { clear(); }
    @Override public void onDestroy() {
        clear();
        if (service == this) service = null;
        super.onDestroy();
    }

    private void begin(String packageName) {
        clear();
        source = packageName;
        VideoSource.Track track = Sessions.Y.equals(source) ? VideoSource.current(Sessions.pick(this, source)) : null;
        beforeVideoId = track == null ? null : VideoSource.youtubeId(track.link);
        beforeTrack = track;
        deadline = SystemClock.uptimeMillis() + 12_000;
        mayExpandAt = SystemClock.uptimeMillis() + 1100;
        schedule(320);
    }

    private void clear() {
        handler.removeCallbacks(inspect);
        source = null;
        beforeVideoId = null;
        beforeTrack = null;
        clickedVideo = reachedSource = resumed = false;
        expandAttempts = 0;
        nextScan = 0;
    }

    private void schedule(long delay) {
        if (!handler.hasCallbacks(inspect)) handler.postDelayed(inspect, delay);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (source != null && source.contentEquals(String.valueOf(event.getPackageName()))) schedule(200);
    }

    private void inspectPlayer() {
        if (source == null) return;
        long now = SystemClock.uptimeMillis();
        if (now >= deadline) {
            Log.i("TakuVideoMode", source + (clickedVideo ? " video button tapped, mode unconfirmed" : " video control unavailable"));
            clear();
            return;
        }
        if (now < nextScan) { schedule(nextScan - now); return; }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || !source.contentEquals(String.valueOf(root.getPackageName()))) {
            if (root != null && reachedSource) { clear(); return; }
            schedule(350); return;
        }
        reachedSource = true;
        List<AccessibilityNodeInfo> nodes = visibleNodes(root);
        boolean youtube = Sessions.Y.equals(source);
        for (AccessibilityNodeInfo node : nodes) {
            if (!youtube && named(node, "switch to audio", "切换到音频", "切换至音频")) { confirmed(); return; }
            if (youtube && ((youtubeToggle(node) && named(node, "now playing videos", "now playing video", "now playing music videos", "正在播放视频", "正在播放音乐视频")) ||
                (videoTab(node, nodes) && selected(node)))) { confirmed(); return; }
        }
        if (!clickedVideo) {
            for (AccessibilityNodeInfo node : nodes) {
                boolean target = youtube ? (videoTab(node, nodes) || (youtubeToggle(node) &&
                    named(node, "now playing songs", "now playing song", "正在播放歌曲"))) :
                    named(node, "switch to video", "切换到视频", "切换至视频");
                if (target && node.isEnabled() && click(node)) {
                    clickedVideo = true;
                    Log.i("TakuVideoMode", source + " tapped native video control");
                    nextScan = now + 800;
                    schedule(800); return;
                }
                if (target && !node.isEnabled()) { clear(); return; }
            }
        }
        if (youtube && !resumed) {
            for (AccessibilityNodeInfo node : nodes) {
                String id = node.getViewIdResourceName();
                if (id != null && id.endsWith("/mini_player_play_pause_replay_button") &&
                    named(node, "play", "play video", "play song", "replay", "replay video", "播放", "重新播放") &&
                    click(node)) { resumed = true; nextScan = now + 500; schedule(500); return; }
            }
        }
        if (expandAttempts < 2 && now >= mayExpandAt && !clickedVideo) {
            for (AccessibilityNodeInfo node : nodes) {
                String id = node.getViewIdResourceName();
                if (id == null) continue;
                String key = id.substring(id.lastIndexOf('/') + 1);
                if ((youtube && (key.equals("mini_player") || key.equals("mini_player_title") || key.equals("mini_player_metadata") || key.equals("player_bar_title") || key.equals("player_bar"))) ||
                    (!youtube && (key.equals("now_playing_bar_layout") || key.equals("now_playing_bar_title") ||
                    key.equals("now_playing_bar_container") || key.equals("now_playing_bar")))) {
                    if (node.isEnabled() && click(node)) {
                        expandAttempts++;
                        mayExpandAt = now + 2200;
                        Log.i("TakuVideoMode", source + " opened mini player");
                        nextScan = now + 750;
                        break;
                    }
                }
            }
        }
        schedule(440);
    }

    private void confirmed() {
        // A public watch ID by itself may be a static Art Track. The source app must also
        // report video mode. Only associate a currently displayed ID with its active session.
        if (Sessions.Y.equals(source)) {
            VideoSource.Track track = VideoSource.current(Sessions.pick(this, source));
            android.media.MediaMetadata metadata = track == null ? null : track.controller.getMetadata();
            CharSequence title = metadata == null ? null : metadata.getText(android.media.MediaMetadata.METADATA_KEY_TITLE);
            if (clickedVideo && title != null && track.link != null && visibleNodes(getRootInActiveWindow()).stream()
                .anyMatch(n -> android.text.TextUtils.equals(n.getText(), title))) {
                String id = VideoSource.youtubeId(track.link);
                // An unchanged audio ID is not proof of the alternate video. Require the
                // session to publish a new identified item after the native video switch.
                if (id != null && beforeVideoId != null && !id.equals(beforeVideoId)
                        && VideoSource.sameTrack(beforeTrack, track)) {
                    VideoSource.link(this, track, id);
                    Widget.all(this);
                }
            }
        }
        Log.i("TakuVideoMode", source + " native video mode active");
        clear();
    }

    private static List<AccessibilityNodeInfo> visibleNodes(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> visible = new ArrayList<>();
        if (root == null) return visible;
        ArrayDeque<AccessibilityNodeInfo> todo = new ArrayDeque<>(Collections.singleton(root));
        for (int count = 0; count < 450 && !todo.isEmpty(); count++) {
            AccessibilityNodeInfo node = todo.removeFirst();
            if (node.isVisibleToUser()) visible.add(node);
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) todo.addLast(child);
            }
        }
        return visible;
    }

    private static boolean named(AccessibilityNodeInfo node, String... names) {
        for (CharSequence value : new CharSequence[]{ node.getText(), node.getContentDescription() }) {
            if (value == null) continue;
            String label = value.toString().trim().toLowerCase(Locale.ROOT);
            for (String name : names) if (label.equals(name)) return true;
        }
        return false;
    }

    private static boolean youtubeToggle(AccessibilityNodeInfo node) {
        return (Sessions.Y + ":id/audio_video_switch_toggle").equals(node.getViewIdResourceName());
    }

    // Require both native mode tabs on the same row. A search filter or recommendation is unrelated.
    private static boolean videoTab(AccessibilityNodeInfo video, List<AccessibilityNodeInfo> nodes) {
        if (!named(video, "video", "视频", "影片")) return false;
        Rect videoBox = new Rect();
        video.getBoundsInScreen(videoBox);
        for (AccessibilityNodeInfo song : nodes) {
            if (!named(song, "song", "歌曲")) continue;
            Rect songBox = new Rect();
            song.getBoundsInScreen(songBox);
            if (Math.abs(songBox.centerY() - videoBox.centerY()) <= Math.max(2, videoBox.height() / 2)
                && (songBox.right <= videoBox.centerX() || videoBox.right <= songBox.centerX())) return true;
        }
        return false;
    }

    private static boolean selected(AccessibilityNodeInfo node) {
        for (int i = 0; i < 2 && node != null; i++, node = node.getParent())
            if (node.isSelected() || node.isChecked()) return true;
        return false;
    }

    private static boolean click(AccessibilityNodeInfo node) {
        for (int i = 0; i < 3 && node != null; i++, node = node.getParent()) {
            if (!node.isEnabled() || !node.isVisibleToUser()) return false;
            if (node.isClickable()) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        return false;
    }
}
