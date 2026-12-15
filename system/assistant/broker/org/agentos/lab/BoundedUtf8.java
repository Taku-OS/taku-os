package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class BoundedUtf8 {
    static String read(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = in.read(buffer, 0, Math.min(buffer.length, limit - out.size() + 1))) != -1) {
            if (count > limit - out.size()) throw new LimitExceeded();
            out.write(buffer, 0, count);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    static final class LimitExceeded extends IOException {
        LimitExceeded() { super("Message exceeds the limit"); }
    }

    private BoundedUtf8() {}
}
