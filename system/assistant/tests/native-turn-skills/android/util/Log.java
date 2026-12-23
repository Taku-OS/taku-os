package android.util;

import java.util.ArrayList;
import java.util.List;

public final class Log {
    public static final List<String> lines = new ArrayList<>();
    public static int w(String tag, String message) {
        lines.add(message);
        return 0;
    }
}
