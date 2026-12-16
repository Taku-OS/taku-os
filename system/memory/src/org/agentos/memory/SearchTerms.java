package org.agentos.memory;

import java.util.*;

/** Lexical analysis only. Speaker selection and request classification belong to MemoryIntents. */
final class SearchTerms {
    private SearchTerms() {}

    static final String STOP_CHARS = "的了个我你他她吗吧呢啊是有在要会这那和就也还很不没一么什说想";
    static final Set<String> EN_STOP =
            new HashSet<>(
                    Arrays.asList(
                            "the",
                            "and",
                            "for",
                            "you",
                            "your",
                            "are",
                            "was",
                            "were",
                            "with",
                            "that",
                            "this",
                            "have",
                            "has",
                            "had",
                            "not",
                            "but",
                            "can",
                            "could",
                            "would",
                            "should",
                            "will",
                            "what",
                            "when",
                            "where",
                            "which",
                            "who",
                            "how",
                            "about",
                            "from",
                            "they",
                            "them",
                            "their",
                            "there",
                            "then",
                            "than",
                            "just",
                            "like",
                            "want",
                            "need",
                            "help",
                            "please",
                            "me",
                            "my",
                            "mine",
                            "him",
                            "her",
                            "his",
                            "she",
                            "its",
                            "our",
                            "out",
                            "get",
                            "got",
                            "let",
                            "now",
                            "today",
                            "tomorrow",
                            "tonight"));

    static List<String> forQuery(String query) {
        List<String> words = sentenceWords(query);
        if (words != null) return words;
        List<String> terms = new ArrayList<>();
        for (String word : query.trim().split("\\s+")) {
            if (!word.isEmpty()) terms.add(word.toLowerCase(Locale.ROOT));
        }
        return terms;
    }

    /** Search stop words for the SQL subject only. These never enable the assistant lane. */
    static final Map<String, java.util.regex.Pattern> TAKU_ASK_WORDS =
            Map.of(
                    "zh",
                            java.util.regex.Pattern.compile(
                                    "你|您|说过|说的|讲过|讲的|提到|提过|推荐|建议|告诉|回答|答复|解释|聊过|聊的|讨论|对话|聊天|名字|叫什么|上次|之前|以前|刚才"),
                    "en",
                            java.util.regex.Pattern.compile(
                                    "(?i)you|your|taku|said|told|tell|recommend(?:ed)?|suggest(?:ed)?|mention(?:ed)?|gave|give|provided|listed|explained|wrote|answered|replied|proposed|shared|advised|named?|names|called|picked|chose|described|offered|earlier|previous(?:ly)?|last|before|chats?|conversations?|discussions?"));

    /**
     * A search term that is one of those words: a Chinese term short enough to be little more than
     * one, an English word exactly.
     */
    static boolean askWord(String t) {
        if (t.codePoints()
                .anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN))
            return t.codePointCount(0, t.length()) <= 4
                    && TAKU_ASK_WORDS.get("zh").matcher(t).find();
        return TAKU_ASK_WORDS.get("en").matcher(bare(t)).matches();
    }

    // English question words beyond EN_STOP and Lang.ENGLISH ("how much", "what time") that say
    // nothing about the record either.
    static final Set<String> EN_FILLER =
            Set.of(
                    "much",
                    "many",
                    "time",
                    "long",
                    "often",
                    "thing",
                    "things",
                    "something",
                    "anything",
                    "someone",
                    "anyone",
                    "know",
                    "tell",
                    "remind",
                    "remember",
                    "having",
                    "doing",
                    "going");
    // Chinese words a question carries that say nothing about which record it wants.
    static final Set<String> ZH_FILLER =
            new HashSet<>(
                    Arrays.asList(
                            "什么", "怎么", "怎样", "哪里", "哪儿", "哪个", "哪些", "多少", "几点", "几号", "是不是",
                            "有没有", "能不能", "要不要", "一下", "一个", "这个", "那个", "这些", "那些", "我们", "你们",
                            "他们", "她们", "自己", "可以", "需要", "应该", "时候", "今天", "明天", "后天", "昨天", "前天",
                            "今晚", "明晚", "明早", "晚上", "上午", "下午", "中午", "早上", "凌晨", "傍晚", "现在", "最近",
                            "刚才", "之前", "以后", "上次", "这次", "下次", "一起", "还是", "就是", "帮我", "告诉", "知道",
                            "记得", "多少钱", "多久", "多长时间", "为什么", "怎么办", "在哪", "在哪里", "哪天", "什么时候",
                            "几点钟"));

    /**
     * Content words of a question-like query, or null when the query reads as keywords. A query is
     * a question when it holds a run of four or more Chinese characters, or four or more words with
     * at least one function word ("when", "my"). Search requires all of them, as it does keywords,
     * and only when there are at least two: one word ("材料") matches too many records to narrow
     * anything. On the 0.17 phone-style set (top-1 with vectors alone 0.88): any one word matching
     * 0.60, all words 0.82, all of at least two words 0.89. A question with fewer than two keeps
     * the old behaviour. Chinese runs are cut into words by ICU's dictionary (see hanWords for the
     * single characters it leaves). At most eight words, in query order.
     */
    static final java.util.regex.Pattern HAN_RUN =
            java.util.regex.Pattern.compile("[\\u4e00-\\u9fff]{4,}");

    private static boolean contentWord(String w) {
        return !EN_STOP.contains(w)
                && !Lang.ENGLISH.contains(w)
                && !EN_FILLER.contains(w)
                && (w.length() >= 3 || w.chars().anyMatch(Character::isDigit));
    }

    static List<String> sentenceWords(String query) {
        String[] terms = query.trim().split("\\s+");
        boolean han = false, function = false;
        for (String t : terms) {
            if (HAN_RUN.matcher(t).find()) han = true;
            String w = bare(t).toLowerCase(Locale.ROOT);
            if (EN_STOP.contains(w) || Lang.ENGLISH.contains(w)) function = true;
        }
        if (!han && !(terms.length >= 4 && function)) return null;
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String t : terms) {
            String b = bare(t);
            if (b.isEmpty()) continue;
            if (b.codePoints()
                    .anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN))
                out.addAll(hanWords(b));
            else {
                String w = b.toLowerCase(Locale.ROOT);
                if (contentWord(w)) out.add(w);
            }
        }
        List<String> r = new ArrayList<>(out);
        if (r.size() < 2) return null;
        return r.size() > 8 ? r.subList(0, 8) : r;
    }

    /** A term without the punctuation around it. */
    static String bare(String t) {
        return t.replaceAll("^[\\p{P}\\p{S}]+|[\\p{P}\\p{S}]+$", "");
    }

    static void name(StringBuilder run, List<String> out) {
        int a = 0, b = run.length();
        while (a < b && STOP_CHARS.indexOf(run.charAt(a)) >= 0) a++;
        while (b > a && STOP_CHARS.indexOf(run.charAt(b - 1)) >= 0) b--;
        String w = run.substring(a, b);
        if (w.length() >= 3 || (w.length() == 2 && w.charAt(0) == w.charAt(1))) out.add(w);
    }

    static List<String> hanWords(String text) {
        List<String> raw = new ArrayList<>();
        android.icu.text.BreakIterator it =
                android.icu.text.BreakIterator.getWordInstance(android.icu.util.ULocale.ROOT);
        it.setText(text);
        for (int a = it.first(), b = it.next();
                b != android.icu.text.BreakIterator.DONE;
                a = b, b = it.next()) {
            String w = text.substring(a, b);
            if (w.codePoints().anyMatch(Character::isLetterOrDigit)) raw.add(w);
        }
        // Single characters ICU leaves are mostly function words and verbs ("前", "交"), sometimes an
        // unknown name. A run of them is
        // kept as one word only when it looks like a name: three or more characters, or a doubled
        // one (婷婷).
        List<String> joined = new ArrayList<>();
        StringBuilder run = new StringBuilder();
        for (String w : raw) {
            boolean single =
                    w.codePointCount(0, w.length()) == 1
                            && Character.UnicodeScript.of(w.codePointAt(0))
                                    == Character.UnicodeScript.HAN;
            if (single) {
                run.append(w);
                continue;
            }
            if (run.length() > 0) {
                name(run, joined);
                run.setLength(0);
            }
            joined.add(w);
        }
        if (run.length() > 0) name(run, joined);
        List<String> out = new ArrayList<>();
        for (String w : joined) {
            if (Character.UnicodeScript.of(w.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int a = 0, b = w.length();
                while (a < b && STOP_CHARS.indexOf(w.charAt(a)) >= 0) a++;
                while (b > a && STOP_CHARS.indexOf(w.charAt(b - 1)) >= 0) b--;
                w = w.substring(a, b);
                if (w.length() < 2 || ZH_FILLER.contains(w)) continue;
                out.add(w);
            } else {
                w = w.toLowerCase(Locale.ROOT);
                if (contentWord(w)) out.add(w);
            }
        }
        return out;
    }
}
