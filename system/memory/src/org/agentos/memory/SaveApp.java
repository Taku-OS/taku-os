package org.agentos.memory;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The apps whose own save button can be followed, each behind its own switch, and how that button, the notice that
 * confirms it, the item's title and its author are recognized. Labels match as a whole, so a like, a follow or a folder
 * called "Saved posts" is never taken for a save. Notices, titles and authors are asked for by exact view id, never
 * searched for. A notice called {@code snackbar_text} is the one of Android's Material library.
 */
enum SaveApp {
    // Ids and wording from Chromium's app menu, snackbar and bookmark panel, and from Jelly's menu.
    BROWSER("saveSyncBrowser", Set.of("com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
            "org.chromium.chrome", "org.lineageos.jelly"), false, Set.of("bookmark_this_page_id"),
            Set.of("bookmark", "bookmark this page", "bookmark this tab", "add to bookmarks", "add to favorites",
                    "添加书签", "为此页添加书签", "为当前网页添加书签", "添加到书签", "添加到收藏夹"),
            Set.of("edit bookmark", "bookmarked", "修改书签", "已加书签", "已添加书签"),
            "bookmark saved(?: to .+)?|bookmarked(?: to .+)?|bookmark added|added to favorites"
                    + "|书签已保存(?:到.+)?|已加书签|已添加书签|已将书签添加到.+|已添加到收藏夹",
            Set.of("snackbar_message", "snackbar_text", "bottom_sheet"), Set.of(), Set.of(), false),
    // The app's count follows its label: "收藏 128", then "已收藏 129".
    XIAOHONGSHU("saveSyncXiaohongshu", Set.of("com.xingin.xhs"), true, Set.of(),
            Set.of("收藏", "收藏笔记", "未收藏", "collect", "save"),
            Set.of("已收藏", "取消收藏", "collected", "saved"),
            "收藏成功.*|已收藏(?:到|至).+|已加入专辑.*|saved to .+", Set.of("snackbar_text"),
            Set.of("note_detail_title", "note_title", "video_title"), Set.of("nickNameTV"), false),
    INSTAGRAM("saveSyncInstagram", Set.of("com.instagram.android"), true,
            Set.of("row_feed_button_save", "clips_viewer_save_button"),
            Set.of("save", "save post", "add to saved", "收藏", "保存", "收藏帖子"),
            Set.of("saved", "unsave", "remove from saved", "已收藏", "已保存", "取消收藏", "取消保存", "从收藏中移除"),
            "(?:post |reel |video )?saved to .+|post saved|added to saved|已(?:收藏|保存)(?:到|至).+",
            Set.of("snackbar_text"),
            Set.of("row_feed_comment_textview_layout", "clips_caption_component"), Set.of("row_feed_photo_profile_name"), true),
    YOUTUBE("saveSyncYoutube", Set.of("com.google.android.youtube"), false, Set.of(),
            Set.of("save", "save to playlist", "save to watch later", "保存", "收藏", "保存到播放列表", "保存到“稍后观看”", "稍后观看"),
            Set.of("saved", "已保存", "已收藏"),
            "(?:saved|added) to (?!queue).+|已(?:保存|添加|加入)(?:到|至)(?!队列).+", Set.of("snackbar_text"),
            Set.of("player_video_title_view", "video_title", "reel_title"), Set.of("channel_name"), false);

    private static final Pattern COUNT = Pattern.compile("[\\s,，·:：]*[0-9][0-9.,]*\\s*[万千亿kmw]?\\+?$");
    private static final Set<String> BLANK_TABS = Set.of("new tab", "about:blank", "新标签页", "新分頁");
    private static final Pattern READING_LIST = Pattern.compile("saved in [\"“]?reading list[\"”]?|已保存至“?阅读清单”?");

    /** The switch in {@code configure}, off until the user turns it on. */
    final String key;
    final Set<String> packages;
    /** The button flips in place, so a click may already report the state after it. Elsewhere a saved button opens an editor. */
    final boolean toggles;
    /** Several items share the screen and each has its title below its own button. */
    final boolean feed;
    final Set<String> ids, notices, titles, authors;
    private final Set<String> offers, saved;
    private final Pattern confirmation;

    SaveApp(String key, Set<String> packages, boolean toggles, Set<String> ids, Set<String> offers, Set<String> saved,
            String confirmation, Set<String> notices, Set<String> titles, Set<String> authors, boolean feed) {
        this.key = key;
        this.packages = packages;
        this.toggles = toggles;
        this.ids = ids;
        this.offers = offers;
        this.saved = saved;
        this.confirmation = Pattern.compile(confirmation);
        this.notices = notices;
        this.titles = titles;
        this.authors = authors;
        this.feed = feed;
    }

    static List<String> keys() { return Arrays.stream(values()).map(app -> app.key).toList(); }

    static SaveApp of(String packageName) {
        for (SaveApp app : values()) if (app.packages.contains(packageName)) return app;
        return null;
    }

    boolean offers(String label) { return offers.contains(normal(label)); }
    boolean saved(String label) { return saved.contains(normal(label)); }
    boolean confirms(String text) { return confirmation.matcher(plain(text)).matches(); }
    /** Chromium's bookmark panel also opens for a link put on the reading list, which is not the page on screen. */
    static boolean readingList(String folder) { return READING_LIST.matcher(plain(folder)).matches(); }
    /** A browser has no title view: the page's own title is on its document or, without one there, in the name of its window. */
    boolean readsWebPage() { return titles.isEmpty(); }

    /**
     * The page's title out of its window's, which Chrome words "Chrome: Example Domains". Empty when the window is named after
     * the browser alone or shows a blank tab.
     * @param browser what the browser calls itself on this phone
     */
    static String pageTitle(String windowTitle, String browser) {
        String name = "(?:Google Chrome|Chrome|Chromium|" + Pattern.quote(browser) + ")";
        String title = windowTitle.strip().replaceFirst("^" + name + "(?:\\s*：\\s*|:\\s+|:?$)", "");
        return title.matches(name) || BLANK_TABS.contains(plain(title)) ? "" : title;
    }

    private static String normal(String label) { return COUNT.matcher(plain(label)).replaceFirst(""); }
    private static String plain(String text) { return text.strip().toLowerCase(Locale.ROOT).replaceFirst("[.。!！]+$", ""); }
}
