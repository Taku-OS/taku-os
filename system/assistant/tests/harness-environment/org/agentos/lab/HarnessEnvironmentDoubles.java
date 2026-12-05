package org.agentos.lab;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** getprop and getenforce as an enforcing device answers them: some keys are denied by policy. */
final class TaskBroker {
    static final Map<String, String> properties = new HashMap<>();
    static final Set<String> denied = new HashSet<>();
    static final Set<String> commands = new HashSet<>();
    static boolean interrupt;

    static String command(String... argv) throws Exception {
        commands.add(argv[0]);
        if (interrupt) throw new InterruptedException("cancelled");
        if (!argv[0].equals("/system/bin/getprop")) throw new IOException("command exit=1: Permission denied");
        if (denied.contains(argv[1])) throw new IOException("command exit=1: avc: denied");
        return properties.getOrDefault(argv[1], "") + "\n";
    }
}

final class PhoneAppCatalog {
    static JSONObject summary() throws Exception { return new JSONObject().put("count", 0); }
}
