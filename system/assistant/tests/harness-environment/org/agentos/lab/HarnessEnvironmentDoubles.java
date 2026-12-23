package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** getprop and getenforce as an enforcing device answers them: some keys are denied by policy. */
final class TaskBroker {
    static final Map<String, String> properties = new HashMap<>();
    static final Set<String> denied = new HashSet<>();
    static final List<String> commands = java.util.Collections.synchronizedList(new ArrayList<>());
    static boolean interrupt;
    static int compilerMs;
    static String compilerStatus = "APP_KIT_STATUS=ready";

    static String command(String... argv) throws Exception {
        commands.add(argv[0]);
        if (interrupt) throw new InterruptedException("cancelled");
        if (java.util.Arrays.equals(argv, new String[]{"/system/bin/sh", "/system_ext/etc/taku/app-kit/build-native.sh", "--check-env"})) {
            Thread.sleep(compilerMs);
            if (compilerStatus == null) throw new IOException("preflight failed");
            return compilerStatus;
        }
        if (!argv[0].equals("/system/bin/getprop")) throw new IOException("command exit=1: Permission denied");
        if (denied.contains(argv[1])) throw new IOException("command exit=1: avc: denied");
        return properties.getOrDefault(argv[1], "") + "\n";
    }
}

final class PhoneAppCatalog {
    static JSONObject summary() throws Exception { return new JSONObject().put("count", 0); }
}
