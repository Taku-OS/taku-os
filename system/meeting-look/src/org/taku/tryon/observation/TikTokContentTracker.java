// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Bounded native structure tracking: feed author/caption or conservative LIVE room shell/host. */
public final class TikTokContentTracker {
    private static final int MAX_NODES = 260, MAX_DEPTH = 40;
    private long pagingSequence, lastPageScroll;
    private int lastWidth, lastHeight;
    private final Rect lastScreen = new Rect();
    private final Set<String> pagerIds = new HashSet<>();
    private String lastScrollClass = "", lastScrollId = "";
    private int lastFrom = -1, lastTo = -1, lastCount = -1, lastX, lastY, lastDeltaX, lastDeltaY;
    private long lastScrollEventAt = Long.MIN_VALUE, mainAccepted, mainRejected;

    public static final class Update {
        public final boolean eligible, rotated;
        public final String contentKey, dedupKey, phase;
        public final int nodes;
        private Update(String key, String phase, int nodes, boolean rotated) {
            this(key, key, phase, nodes, rotated);
        }
        private Update(String key, String stableKey, String phase, int nodes, boolean rotated) {
            contentKey = key; dedupKey = stableKey; eligible = key != null; this.phase = phase; this.nodes = nodes; this.rotated = rotated;
        }
    }

    public Update inspect(AccessibilityService service, AccessibilityEvent event) {
        AccessibilityWindowInfo foreground = null;
        List<AccessibilityWindowInfo> windows = service.getWindows();
        if (windows == null || windows.size() > 32) return new Update(null, "unknown_window", 0, false);
        for (AccessibilityWindowInfo window : windows) {
            if (window.isFocused() && window.getType() == AccessibilityWindowInfo.TYPE_SYSTEM)
                return new Update(null, "system_window", 0, false);
            if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && window.isFocused()) { foreground = window; break; }
        }
        if (foreground == null) for (AccessibilityWindowInfo window : windows) {
            if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive()) { foreground = window; break; }
        }
        if (foreground == null) return new Update(null, "unknown_window", 0, false);
        AccessibilityNodeInfo root = foreground.getRoot();
        if (root == null) return new Update(null, "unknown_tree", 0, false);
        String pkg = string(root.getPackageName());
        if (!"com.zhiliaoapp.musically".equals(pkg) && !"com.ss.android.ugc.trill".equals(pkg)) {
            root.recycle(); return new Update(null, "outside_tiktok", 0, false);
        }
        Rect screen = new Rect(); root.getBoundsInScreen(screen);
        if (screen.width() <= 0 || screen.height() <= 0) { root.recycle(); return new Update(null, "unknown_bounds", 0, false); }
        android.util.DisplayMetrics display = service.getResources().getDisplayMetrics();
        if (screen.width() < display.widthPixels * .9 || screen.height() < display.heightPixels * .8) {
            root.recycle(); return new Update(null, "partial_window", 0, false);
        }
        boolean rotated = lastWidth != 0 && (screen.width() != lastWidth || screen.height() != lastHeight);
        lastWidth = screen.width(); lastHeight = screen.height();
        lastScreen.set(screen);
        boolean mainScroll = mainVideoScroll(event, screen);
        if (mainScroll) {
            long now = SystemClock.elapsedRealtime();
            if (lastPageScroll == 0 || now - lastPageScroll > 650) pagingSequence++;
            lastPageScroll = now;
        }
        String author = "", caption = "";
        Rect captionBounds = null;
        List<LabelBox> titles = new ArrayList<>();
        List<LiveRoomIdentity.Node> liveNodes = new ArrayList<>();
        boolean player = false, comments = false, truncated = false;
        int visited = 0;
        ArrayDeque<Node> queue = new ArrayDeque<>(); queue.add(new Node(root, 0, false, "", false));
        try {
            while (!queue.isEmpty()) {
                Node entry = queue.removeFirst(); AccessibilityNodeInfo node = entry.node;
                try {
                    if (++visited > MAX_NODES) { truncated = true; break; }
                    if (!node.isVisibleToUser()) continue;
                    Rect bounds = new Rect(); node.getBoundsInScreen(bounds);
                    String id = string(node.getViewIdResourceName()).toLowerCase(Locale.ROOT);
                    String klass = string(node.getClassName()).toLowerCase(Locale.ROOT);
                    boolean web = entry.web || klass.contains("webview");
                    if (!web) liveNodes.add(new LiveRoomIdentity.Node(string(node.getText()), string(node.getContentDescription()), id,
                            bounds.left - screen.left, bounds.top - screen.top, bounds.right - screen.left, bounds.bottom - screen.top,
                            node.isClickable(), node.isEditable(), node.isFocused()));
                    String label = string(node.getText());
                    if (label.isEmpty()) label = string(node.getContentDescription());
                    boolean commentNode = entry.comment || id.contains("comment_list") || id.contains("comment_recycler")
                            || id.contains("comment_panel") || id.contains("comment_dialog");
                    if (commentNode && bounds.width() > screen.width() * .6 && bounds.height() > screen.height() * .25) comments = true;
                    if ((label.matches("(?i)^(?:[\\d.,]+\\s*[kmb万千]?\\s*)?(comments|条评论|评论)(?:\\s*[\\d.,]+\\s*[kmb万千]?)?$")
                            && bounds.centerY() > screen.top + screen.height() * .2
                            && bounds.centerY() < screen.top + screen.height() * .72
                            && bounds.width() > screen.width() * .3)
                            || node.isEditable() && node.isFocused()) comments = true;
                    boolean anchor = !web && !commentNode && bounds.width() >= screen.width() * .8
                            && bounds.height() >= screen.height() * .65
                            && (klass.contains("surfaceview") || klass.contains("textureview") || klass.contains("viewpager")
                                || id.contains("video_player") || id.contains("player_view") || id.contains("feed_pager"));
                    if (anchor) {
                        player = true;
                        if (!entry.pager.isEmpty() && pagerIds.size() < 8) pagerIds.add(entry.pager);
                    }
                    String pager = entry.pager;
                    if (!id.isEmpty() && node.isScrollable() && bounds.width() >= screen.width() * .8
                            && bounds.height() >= screen.height() * .72) pager = id;
                    boolean leftOverlay = bounds.left < screen.left + screen.width() * .65
                            && bounds.centerY() > screen.top + screen.height() * .45
                            && bounds.centerY() < screen.top + screen.height() * .96;
                    if (!web && !commentNode && !node.isEditable() && label.length() <= 350) {
                        if (leftOverlay && id.endsWith("/title") && stableLabel(label, 2, 120)) titles.add(new LabelBox(label, bounds));
                        if (label.matches("^@[A-Za-z0-9_.]{2,64}(?:\\s.*)?$")) author = label.split("\\s", 2)[0];
                        else if (label.endsWith(" profile") && label.length() > 10 && label.length() < 90)
                            author = label.substring(0, label.length() - " profile".length());
                        else if (leftOverlay && id.endsWith("/title") && klass.contains("button") && stableLabel(label, 2, 80))
                            author = label;
                        else if (leftOverlay && (id.contains("author") || id.contains("user_name") || id.contains("unique_id"))
                                && stableLabel(label, 2, 80)) author = label;
                        if (leftOverlay && stableLabel(label, 8, 350) && !label.startsWith("@")
                                && (id.contains("caption") || id.contains("video_desc") || id.endsWith("/desc")
                                    || !node.isClickable() && !klass.contains("button"))) {
                            if (id.endsWith("/desc") || captionBounds == null && caption.length() < label.length()) {
                                caption = label;
                                if (id.endsWith("/desc")) captionBounds = new Rect(bounds);
                            }
                        }
                    }
                    int children = Math.min(node.getChildCount(), 40);
                    if (node.getChildCount() > 40) truncated = true;
                    if (entry.depth >= MAX_DEPTH && children > 0) truncated = true;
                    else for (int i = 0; i < children; i++) {
                        AccessibilityNodeInfo child = node.getChild(i);
                        if (child != null) queue.addLast(new Node(child, entry.depth + 1, commentNode, pager, web));
                    }
                } finally { node.recycle(); }
            }
        } finally { while (!queue.isEmpty()) queue.removeFirst().node.recycle(); }
        if (rotated) return new Update(null, "rotated", visited, true);
        if (truncated) return new Update(null, "tree_limit", visited, false);
        if (lastPageScroll > 0 && SystemClock.elapsedRealtime() - lastPageScroll < 600)
            return new Update(null, "paging", visited, false);
        LiveRoomIdentity.Result live = LiveRoomIdentity.inspect(screen.width(), screen.height(), liveNodes);
        if (live.blocked) return new Update(null, "comments_open", visited, false);
        if (live.matched) {
            String stable = digest(pkg + "|" + live.key);
            String key = digest(stable + "|" + foreground.getId() + "|" + pagingSequence);
            return new Update(key, stable, "tracking_live", visited, false);
        }
        // A native LIVE shell without a certain host must never fall back to scrolling chat as a caption.
        if (live.phase.startsWith("live_unknown")) return new Update(null, "unknown_live_identity", visited, false);
        if (comments) return new Update(null, "comments_open", visited, false);
        if (!player) return new Update(null, "unknown_player", visited, false);
        if (captionBounds != null) {
            int nearest = Integer.MAX_VALUE;
            for (LabelBox title : titles) {
                int gap = captionBounds.top - title.bounds.bottom;
                if (gap >= -4 && gap < screen.height() * .12 && gap < nearest) { nearest = gap; author = title.text; }
            }
        }
        // Node IDs identify reusable Views, never the video. Unknown author/caption pauses observation.
        if (author.isEmpty() || caption.isEmpty()) return new Update(null, "unknown_identity", visited, false);
        String stable = digest(pkg + "|FEED|" + author + "|" + caption);
        String key = digest(stable + "|" + foreground.getId() + "|" + pagingSequence);
        return new Update(key, stable, "tracking", visited, false);
    }

    /** Consume paging boundaries immediately so a later like/count event cannot replace them. */
    public boolean noteMainVideoScroll(AccessibilityEvent event) {
        if (lastScreen.isEmpty() || !mainVideoScroll(event, lastScreen)) return false;
        long now = SystemClock.elapsedRealtime();
        if (lastPageScroll == 0 || now - lastPageScroll > 650) pagingSequence++;
        lastPageScroll = now; return true;
    }
    private boolean mainVideoScroll(AccessibilityEvent event, Rect screen) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_VIEW_SCROLLED) return false;
        AccessibilityNodeInfo source = event.getSource();
        if (source == null) { recordScroll(event, "", "", false); return false; }
        try {
            String id = string(source.getViewIdResourceName()).toLowerCase(Locale.ROOT);
            String klass = string(source.getClassName()).toLowerCase(Locale.ROOT);
            Rect bounds = new Rect(); source.getBoundsInScreen(bounds);
            boolean qualifies = !id.contains("comment") && bounds.width() >= screen.width() * .8 && bounds.height() >= screen.height() * .72
                    && (klass.contains("viewpager") || id.contains("feed_pager") || id.contains("video_pager")
                        || pagerIds.contains(id)
                        || klass.contains("recyclerview") && bounds.top <= screen.top + screen.height() * .1);
            recordScroll(event, klass, id, qualifies);
            return qualifies;
        } finally { source.recycle(); }
    }
    private void recordScroll(AccessibilityEvent event, String klass, String id, boolean accepted) {
        boolean fresh = event.getEventTime() != lastScrollEventAt || !klass.equals(lastScrollClass) || !id.equals(lastScrollId);
        lastScrollEventAt = event.getEventTime(); lastScrollClass = klass; lastScrollId = id;
        lastFrom = event.getFromIndex(); lastTo = event.getToIndex(); lastCount = event.getItemCount();
        lastX = event.getScrollX(); lastY = event.getScrollY(); lastDeltaX = event.getScrollDeltaX(); lastDeltaY = event.getScrollDeltaY();
        if (fresh) { if (accepted) mainAccepted++; else mainRejected++; }
    }
    /** Structural metadata only: no host, caption, content hash or screenshot bytes. */
    public String scrollDiagnostic() {
        return "scroll class=" + lastScrollClass + " id=" + lastScrollId + " from=" + lastFrom + " to=" + lastTo
                + " count=" + lastCount + " x=" + lastX + " y=" + lastY + " dx=" + lastDeltaX + " dy=" + lastDeltaY
                + " mainAccepted=" + mainAccepted + " mainRejected=" + mainRejected;
    }
    private static boolean stableLabel(String value, int min, int max) {
        if (value.length() < min || value.length() > max || value.matches("^[\\d\\s.,万千kKmM+:%]+$")) return false;
        return !value.matches("(?i)^(for you|following|friends|inbox|profile|live|comments|likes|推荐|关注|朋友|消息|我|直播|评论|点赞)$");
    }
    private static String string(CharSequence value) { return value == null ? "" : value.toString().trim(); }
    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(); for (byte item : hash) out.append(String.format(Locale.ROOT, "%02x", item & 255)); return out.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static final class Node {
        final AccessibilityNodeInfo node; final int depth; final boolean comment, web; final String pager;
        Node(AccessibilityNodeInfo node, int depth, boolean comment, String pager, boolean web) {
            this.node = node; this.depth = depth; this.comment = comment; this.pager = pager; this.web = web;
        }
    }
    private static final class LabelBox {
        final String text; final Rect bounds;
        LabelBox(String text, Rect bounds) { this.text = text; this.bounds = new Rect(bounds); }
    }
}
