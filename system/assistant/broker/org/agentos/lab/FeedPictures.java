package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What the automatic reminders conversation may ask {@code fetch_card_image} for. It gets a card's picture
 * the way every conversation does: the same tool, the same checks ({@link CardMediaPolicy}), the same cache,
 * and {@code project.assets} to name it in. But nobody watches a Feed turn, it has read the user's mail and
 * calendar, and what it read is other people's text, so an address is all a turn can send off the phone and
 * the one thing an event could talk it into sending. These rules keep an address to a place and little else:
 *
 * <ul>
 * <li>a public https page or file, as for every conversation, without a query or a fragment and at most
 * {@link #MAX_ADDRESS} characters;</li>
 * <li>never an address that an event the conversation read names, in this turn or an earlier one: a link in
 * a mail can count who opened it, or confirm something when it is opened;</li>
 * <li>at most {@link #PER_TURN} requests a turn, refused ones included.</li>
 * </ul>
 *
 * Free of Android and of the agent's state, so the host test runs it.
 */
final class FeedPictures {
    static final int MAX_ADDRESS = 200, PER_TURN = 4;
    /** An address in running text, up to what cannot be part of one. */
    private static final Pattern ADDRESS = Pattern.compile("https?://[^\\s\"'<>\\\\`\\[\\]{}|^]+", Pattern.CASE_INSENSITIVE);
    /**
     * How many named addresses are kept, the oldest going first. Events one turn reads name far fewer; a turn
     * that read more gets no picture at all, since what it read first may be forgotten.
     */
    private static final int MAX_NAMED = 20_000;

    private FeedPictures() {}

    /**
     * The automatic reminders' conversation: the addresses its events named, and how many pictures its running
     * turn has asked for. The conversation remembers what it read in earlier turns, so the addresses are kept
     * across them; they are in memory only, and those read before the Assistant restarted are not known.
     */
    static final class Conversation {
        private final LinkedHashSet<String> named = new LinkedHashSet<>();
        private int read, asked;

        /** A new turn asks from the start; what earlier turns read stays named. */
        synchronized void turnStarted() {
            read = 0;
            asked = 0;
        }

        /** Remembers every address in {@code events}, whatever field it is in. */
        synchronized void read(Object events) {
            if (events instanceof JSONObject object) {
                for (Iterator<String> keys = object.keys(); keys.hasNext(); ) read(object.opt(keys.next()));
            } else if (events instanceof JSONArray array) {
                for (int index = 0; index < array.length(); index++) read(array.opt(index));
            } else if (events instanceof String text) {
                // An event's payload is JSON in a string, where a slash may be written with a backslash before it.
                for (Matcher found = ADDRESS.matcher(text.replace("\\/", "/")); found.find(); ) {
                    String place = place(found.group());
                    if (place == null) continue;
                    read++;
                    named.remove(place);
                    named.add(place);
                    if (named.size() > MAX_NAMED) named.remove(named.iterator().next());
                }
            }
        }

        /** Null when the turn may ask for the picture {@code args} names; else why not, for the agent. Counts the request. */
        synchronized String refusal(JSONObject args) {
            if (++asked > PER_TURN)
                return "TOO_MANY_PICTURES: a turn of the automatic reminders gets at most " + PER_TURN + " pictures; draw the card without another";
            String pageUrl = args == null ? "" : args.optString("pageUrl", ""), imageUrl = args == null ? "" : args.optString("imageUrl", "");
            if (pageUrl.isEmpty() && imageUrl.isEmpty()) return "INVALID_ARGUMENT";
            for (String address : new String[] {pageUrl, imageUrl}) {
                if (address.isEmpty()) continue;
                String refused = refusal(address);
                if (refused != null) return refused;
            }
            return null;
        }

        private String refusal(String address) {
            URI uri;
            try {
                uri = CardMediaPolicy.publicHttps(address);
            } catch (IOException refused) {
                return refused.getMessage();
            }
            if (address.length() > MAX_ADDRESS)
                return "ADDRESS_TOO_LONG: in the automatic reminders an address is at most " + MAX_ADDRESS + " characters";
            if (uri.getRawQuery() != null || uri.getRawFragment() != null)
                return "ADDRESS_NOT_PLAIN: in the automatic reminders an address has no ? and no #, only the page or the file";
            String place = place(address);
            if (place == null || read > MAX_NAMED || named.contains(place))
                return "ADDRESS_FROM_EVENT: an address an event names is never opened; use a public page or file you know of, or draw the card without a picture";
            return null;
        }
    }

    /**
     * Where an address leads, whatever it is written like: its host in lower case and its path without a slash
     * at the end. Its scheme, port, query and fragment do not make it another place. Null when it is no address.
     */
    static String place(String address) {
        String text = address;
        // What ends a sentence or closes a bracket around the address is not part of it.
        while (!text.isEmpty() && ".,;:!?)".indexOf(text.charAt(text.length() - 1)) >= 0) text = text.substring(0, text.length() - 1);
        int scheme = text.indexOf("://");
        if (scheme < 0) return null;
        String rest = text.substring(scheme + 3);
        int end = rest.length();
        for (char stop : new char[] {'?', '#'}) {
            int at = rest.indexOf(stop);
            if (at >= 0 && at < end) end = at;
        }
        rest = rest.substring(0, end);
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash), path = slash < 0 ? "" : rest.substring(slash);
        authority = authority.substring(authority.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
        int port = authority.lastIndexOf(':');
        if (port >= 0 && authority.indexOf(']') < port) authority = authority.substring(0, port);
        if (authority.startsWith("www.")) authority = authority.substring(4);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return authority.isEmpty() ? null : authority + path;
    }
}
