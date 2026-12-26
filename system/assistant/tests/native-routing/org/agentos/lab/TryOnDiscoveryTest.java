// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Set;
import java.util.HashSet;

public final class TryOnDiscoveryTest {
    private static void check(boolean ok) { if (!ok) throw new AssertionError("invalid try-on tool"); }

    public static void main(String[] args) throws Exception {
        JSONObject namespace = PhoneNativeTools.definitions().getJSONObject(0);
        check("taku_phone".equals(namespace.getString("name")));
        JSONArray tools = namespace.getJSONArray("tools");
        int count = 0;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.getJSONObject(i);
            String name = tool.getString("name");
            check(!Set.of("character_request", "outfit_request", "meeting_look").contains(name));
            if (!"try_on".equals(name)) continue;
            ++count;
            JSONObject schema = tool.getJSONObject("inputSchema");
            JSONObject fields = schema.getJSONObject("properties");
            check(fields.keySet().equals(Set.of("mode", "target", "screen", "brief")));
            check(!schema.getBoolean("additionalProperties"));
            check(schema.getJSONArray("required").length() == 1 && schema.getJSONArray("required").getString(0).equals("mode"));
            JSONArray modes = fields.getJSONObject("mode").getJSONArray("enum");
            Set<String> supported = new HashSet<>();
            for (int j = 0; j < modes.length(); j++) supported.add(modes.getString(j));
            check(supported.equals(Set.of("choose", "character", "outfit", "meeting")));
        }
        check(count == 1);
        System.out.println("Built-in try_on discovered exactly once. No apply, capture or confirmation arguments.");
    }
}
