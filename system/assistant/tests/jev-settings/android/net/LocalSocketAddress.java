package android.net;

/** Host adapter: there is only the broker's socket. */
public final class LocalSocketAddress {
    public LocalSocketAddress(String name) {
        if (!name.equals("taku-agent-native")) throw new AssertionError("unexpected socket " + name);
    }
}
