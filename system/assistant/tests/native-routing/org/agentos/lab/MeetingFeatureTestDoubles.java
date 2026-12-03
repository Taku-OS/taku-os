package org.agentos.lab;

import org.json.JSONObject;

/** Unrelated private feature at the existing normal-thread routing test boundary. */
final class MeetingLookRecommendations {
    static boolean owns(String id) { return false; }
    static JSONObject control(JSONObject input) { throw new AssertionError("Unexpected meeting operation in normal-thread test"); }
    static void created(NativeBridge.Call call, JSONObject result) { }
    static void event(JSONObject event) { }
    static void reject(String thread) { throw new AssertionError("Unexpected meeting rejection"); }
    static void closed() { }
}
final class MeetingLookBridge {
    static boolean retiredResponse(int id) { return false; }
    static void forget(String thread) { throw new AssertionError("Unexpected meeting cleanup"); }
    static void closed() { }
}
final class CameraTryOnRelay {
    static void initialize() { }
    static JSONObject control(JSONObject input) { throw new AssertionError("Unexpected camera operation in normal-thread test"); }
}
