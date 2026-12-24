package android.system;

import android.net.LocalSocket;

/** Host adapter: polling the in-memory broker connection. */
public final class Os {
    public static int poll(StructPollfd[] descriptors, int timeoutMs) {
        return LocalSocket.awaitAnswer(descriptors[0].fd, timeoutMs) ? 1 : 0;
    }
}
