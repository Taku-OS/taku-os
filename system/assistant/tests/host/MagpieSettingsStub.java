package org.agentos.lab;

/** The host gateway fixture uses a temporary root and never touches Android Settings. */
final class MagpieSettings {
 static org.json.JSONObject importLegacy(String key) { throw new AssertionError("Android Settings path used by host fixture"); }
 static String addDecisionProvider(String preset, String key) { throw new AssertionError("Android Settings path used by host fixture"); }
}
