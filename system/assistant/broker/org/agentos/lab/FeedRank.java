package org.agentos.lab;

/**
 * Where a card of Taku's stands on the Home Feed, which shows the highest rank first. One scale for
 * every card Taku publishes there, whether a conversation made it (GenUiCoordinator) or the automatic
 * reminders did (ConnectorFeed): its score, from 0 to 1, says how much the user needs it now.
 *
 * <p>A card nobody judged that way stands at {@link #PLAIN}. Automatic reminders score what they
 * publish: something about to start, a change to today's plans or someone waiting on the user is
 * above that, a suggestion below. Before, the reminders had a scale of their own that ended under
 * every plain card, so a meeting in ten minutes stood below nine cards from yesterday.
 *
 * <p>Among cards of one score the newest is first: a small share of the time is added, about 0.018
 * now and growing 0.0003 a year, far inside the 0.1 between two kinds of card.
 */
public final class FeedRank {
    /** A card made in a conversation, which nobody scored: worth a look, as news is. */
    public static final double PLAIN = 0.5;

    private FeedRank() {}

    /** The rank of a card scored {@code score} (0 to 1) and published at {@code now}. */
    public static double of(double score, long now) {
        return 1.0 + score + now * 1e-14;
    }
}
