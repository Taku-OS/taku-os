// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Conservative native-LIVE shell matching. Inputs must exclude WebView and virtual web descendants. */
public final class LiveRoomIdentity {
    private LiveRoomIdentity() {}

    public static final class Node {
        public final String text, description, viewId;
        public final int left, top, right, bottom;
        public final boolean clickable, editable, focused;
        public Node(String text, String description, String viewId, int left, int top, int right, int bottom,
                    boolean clickable, boolean editable, boolean focused) {
            this.text = clean(text); this.description = clean(description); this.viewId = clean(viewId);
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
            this.clickable = clickable; this.editable = editable; this.focused = focused;
        }
        String label() { return text.isEmpty() ? description : text; }
        int width() { return right - left; }
        int height() { return bottom - top; }
        double x() { return ((double) left + right) / 2; }
        double y() { return ((double) top + bottom) / 2; }
    }
    public static final class Result {
        public final boolean matched, blocked;
        public final String host, room, key, phase;
        private Result(boolean matched, boolean blocked, String host, String room, String phase) {
            this.matched = matched; this.blocked = blocked; this.host = host; this.room = room; this.phase = phase;
            key = matched ? "LIVE|" + normalize(host) + "|" + normalize(room) : "";
        }
    }

    public static Result inspect(int width, int height, List<Node> nodes) {
        if (width < 1 || height < 1 || nodes == null || nodes.size() > 260) return none("live_unknown");
        boolean close = false, gift = false;
        List<Node> follows = new ArrayList<>();
        for (Node node : nodes) {
            if (!usable(node, width, height)) continue;
            String id = node.viewId.toLowerCase(Locale.ROOT), label = node.label();
            if (node.editable && node.focused || commentModal(node, width, height))
                return new Result(false, true, "", "", "live_modal");
            boolean rightTop = node.x() >= width * .68 && node.y() <= height * .24;
            if (rightTop && !dynamicId(id) && (closeLabel(label) || closeId(id))) close = true;
            if (node.y() >= height * .64 && !dynamicId(id) && (giftLabel(label) || giftId(id))) gift = true;
            if (topLeft(node, width, height) && (label.matches("(?i)^(follow|关注|关注主播)$")
                    || id.contains("follow_button") || id.contains("follow_btn"))) follows.add(node);
        }
        if (!close || !gift) return none("not_live");
        String host = "", room = "";
        int best = -1; boolean ambiguous = false;
        for (Node node : nodes) {
            if (!usable(node, width, height) || !topLeft(node, width, height) || node.editable) continue;
            String id = node.viewId.toLowerCase(Locale.ROOT);
            if (dynamicId(id)) continue;
            String label = node.label(), candidate = ""; int score = -1;
            String profile = profileName(node.description);
            if (!profile.isEmpty() && stableName(profile)) { candidate = profile; score = 100; }
            if (hostId(id) && stableName(label)) { candidate = label; score = 105; }
            if (candidate.isEmpty()) {
                String following = followName(node.description);
                if (!following.isEmpty() && stableName(following)) { candidate = following; score = 95; }
            }
            if (candidate.isEmpty() && stableName(label) && !roomId(id)) {
                for (Node follow : follows) {
                    double gap = follow.left - node.right;
                    if (gap >= -width * .04 && gap <= width * .22
                            && Math.abs(follow.y() - node.y()) <= height * .07
                            && node.x() < follow.x()) {
                        int proximity = 70 - (int) Math.round(Math.max(0, gap) * 20 / width);
                        if (proximity > score) { candidate = label; score = proximity; }
                    }
                }
            }
            if (score > best) { host = candidate; best = score; ambiguous = false; }
            else if (score >= 0 && score == best && !normalize(candidate).equals(normalize(host))) ambiguous = true;
        }
        if (host.isEmpty() || ambiguous) return none("live_unknown_host");
        for (Node node : nodes) {
            if (!usable(node, width, height) || node.y() > height * .38 || node.editable) continue;
            String id = node.viewId.toLowerCase(Locale.ROOT), label = node.label();
            if (roomId(id) && !dynamicId(id) && stableName(label) && !normalize(label).equals(normalize(host))) {
                if (room.isEmpty()) room = label;
                else if (!normalize(room).equals(normalize(label))) return none("live_unknown_room");
            }
        }
        return new Result(true, false, host, room, "tracking_live");
    }

    private static boolean usable(Node node, int width, int height) {
        return node != null && node.width() > 0 && node.height() > 0 && node.right > 0 && node.bottom > 0
                && node.left < width && node.top < height;
    }
    private static boolean topLeft(Node node, int width, int height) {
        return node.x() <= width * .62 && node.y() <= height * .28 && node.top >= -height * .03;
    }
    private static boolean commentModal(Node node, int width, int height) {
        String id = node.viewId.toLowerCase(Locale.ROOT);
        boolean panel = id.contains("comment_dialog") || id.contains("comments_dialog") || id.contains("comment_sheet")
                || id.contains("comment_modal") || id.contains("comment_panel");
        if (panel && node.width() >= width * .65 && node.height() >= height * .28) return true;
        return node.label().matches("(?i)^(?:[\\d.,]+\\s*[kmb万千]?\\s*)?(comments|条评论|评论)(?:\\s*[\\d.,]+\\s*[kmb万千]?)?$")
                && node.width() > width * .28 && node.y() > height * .2 && node.y() < height * .8;
    }
    private static boolean closeLabel(String value) {
        return value.matches("(?i)^(close live|exit live|leave live|end live|exit live room|leave live room|close livestream|退出直播|离开直播|关闭直播|结束直播)$");
    }
    private static boolean closeId(String id) {
        return id.contains("close_live") || id.contains("live_close")
                || id.contains("exit_live") || id.contains("live_exit") || id.contains("room_close") || id.contains("leave_live");
    }
    private static boolean giftLabel(String value) {
        return value.matches("(?i)^(gift|gifts|send gift|send a gift|send gifts|礼物|送礼|送礼物|赠送礼物)$");
    }
    private static boolean giftId(String id) {
        return id.endsWith("/gift") || id.contains("gift_button") || id.contains("send_gift")
                || id.contains("gift_icon") || id.contains("gift_entry") || id.contains("live_gift");
    }
    private static boolean hostId(String id) {
        return id.contains("anchor_name") || id.contains("host_name") || id.contains("nickname")
                || id.contains("nick_name") || id.contains("user_name") || id.contains("username") || id.contains("profile_name");
    }
    private static boolean roomId(String id) {
        return id.contains("room_title") || id.contains("live_title") || id.contains("room_name");
    }
    private static boolean dynamicId(String id) {
        return id.contains("chat") || id.contains("barrage") || id.contains("danmu") || id.contains("comment")
                || id.contains("viewer") || id.contains("watch_count") || id.contains("like_count")
                || id.contains("gift_count") || id.contains("gift_message") || id.contains("gift_animation")
                || id.contains("gift_combo") || id.contains("gift_banner") || id.contains("member_count");
    }
    private static String profileName(String value) {
        String clean = clean(value);
        if (clean.matches("(?i)^(view|open|visit|show)( user)? profile$")
                || clean.matches("^(查看|打开|访问)(个人)?(资料|主页|头像)$")) return "";
        if (clean.matches("(?i)^.{2,80}['’]s profile$")) return clean.substring(0, clean.length() - 10).trim();
        if (clean.matches("(?i)^.{2,80} profile$")) return clean.substring(0, clean.length() - 8).trim();
        if (clean.endsWith("的头像") || clean.endsWith("的主页")) return clean.substring(0, clean.length() - 3).trim();
        return "";
    }
    private static String followName(String value) {
        if (value.matches("(?i)^follow .{2,80}$")) return value.substring(7).trim();
        if (value.matches("^关注 .{2,80}$")) return value.substring(3).trim();
        return "";
    }
    private static boolean stableName(String value) {
        String clean = clean(value);
        if (clean.length() < 2 || clean.length() > 100 || clean.matches("^[\\d\\s.,万千kKmMbB+:%]+$")) return false;
        if (clean.matches("(?i).*(watching|viewers?|likes?|gift|comments?|关注数|观看|点赞|在线人数|送出|礼物).*")) return false;
        return !clean.matches("(?i)^(live|follow|following|for you|friends|inbox|profile|view|open|user|host|anchor|chat|search|share|关注|直播|主播|用户|查看|打开|个人资料|评论|聊天|搜索|分享)$")
                && !closeLabel(clean) && !giftLabel(clean);
    }
    private static String clean(String value) {
        return value == null ? "" : value.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim().replaceAll("\\s+", " ");
    }
    private static String normalize(String value) { return Normalizer.normalize(clean(value), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT); }
    private static Result none(String phase) { return new Result(false, false, "", "", phase); }
}
