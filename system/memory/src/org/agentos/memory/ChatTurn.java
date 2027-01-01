package org.agentos.memory;

import org.agentos.notebook.SensitiveText;
import org.json.JSONObject;

import java.util.Set;
import java.util.regex.Pattern;

/** A broker turn, normalized once. Only user messages can gain admission via SHORT. */
record ChatTurn(String key, String speaker, String text) {
    static final String SOURCE = "org.agentos.agent";
    static final String TITLE = "Taku";
    private static final Pattern SECRET =
            Pattern.compile("(?i)\\b(password|passcode|passphrase|pin code)\\b|密码|口令");

    static ChatTurn read(JSONObject input, android.content.Context context) throws Exception {
        String thread = input.getString("thread");
        String turn = input.getString("turn");
        String speaker = input.getString("speaker");
        if (thread.isEmpty() || turn.isEmpty() || thread.length() + turn.length() > 256
                || (thread + turn).chars().anyMatch(Character::isISOControl)
                || !Set.of("user", "assistant").contains(speaker)) {
            throw new IllegalArgumentException(context.getString(R.string.error_invalid_content));
        }
        String key = key(thread, turn);
        String text = MemoryStore.bounded(input.optString("text").replaceAll("[ \\t]+", " ").trim(), 8000);
        return new ChatTurn(key, speaker, text);
    }

    private static String key(String thread, String turn) throws Exception {
        return MemoryStore.sha256(thread + "\n" + turn).substring(0, 24);
    }
    static String page(String thread, String turn, String speaker) throws Exception {
        return new ChatTurn(key(thread, turn), speaker, "").page();
    }

    boolean user() { return speaker.equals("user"); }
    String page() { return "taku-chat:" + key + ":" + speaker; }

    private static boolean refused(String text) {
        return SensitiveText.secret(text) || Privacy.SECRET.matcher(text).find() || SECRET.matcher(text).find();
    }

    static boolean sensitive(String text) {
        return refused(text) || Privacy.CARD_NUMBER.matcher(text).find();
    }

    String digest() throws Exception {
        return MemoryStore.digest(SOURCE + "\n" + page() + "\n" + SensitiveText.mask(text));
    }

    // A rejection for policy reasons also rejects an answer that might quote the input.
    String exclusion(MemoryStore store) {
        if (!store.chatsOn()) return "off";
        if (refused(text)) return "secret";
        if (user() && store.handoff(text)) return "handoff";
        return null;
    }

    boolean worthKeeping(MemoryIntents intents) {
        if (weight(text) >= 8) return true;
        // Bare numbers, symbols and short assistant replies are never promoted.
        if (!user() || text.codePoints().noneMatch(Character::isLetter)) return false;
        return intents.classify(MemoryIntents.Task.SHORT, text);
    }

    // Used for short-message routing and the minimum identifying length of a reminder.
    static int weight(String text) {
        int n = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            switch (Character.UnicodeScript.of(cp)) {
                case HAN, HIRAGANA, KATAKANA, HANGUL -> n += 2;
                default -> { if (Character.isLetterOrDigit(cp)) n++; }
            }
        }
        return n;
    }
}
