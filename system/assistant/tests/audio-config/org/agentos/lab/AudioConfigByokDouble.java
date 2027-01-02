// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/** Voice keys present on the host double; key writes belong to the real ByokProviders, not this bridge. */
final class ByokProviders {
  static final String GEMINI_FILE = "gemini-live.json";
  static final String MOSS_FILE = "moss.json";
  static final String QWEN_FILE = "qwen.json";
  static final String LOCAL_FILE = "local-live.json";
  final java.util.Set<String> keys = new java.util.HashSet<>();
  boolean hasKeyFile(String name) { return keys.contains(name); }
  JSONObject falSettings() { return configured("fal.json"); }
  JSONObject geminiSettings() { return configured(GEMINI_FILE); }
  JSONObject mossSettings() { return configured(MOSS_FILE); }
  JSONObject qwenSettings() { return configured(QWEN_FILE); }
  /** The address the model server's key belongs to, and that key. */
  String localKeyFor, localKey;
  /** Runs in the middle of a change: the settings are saved, the key is not yet. */
  Runnable beforeLocalKey = () -> { };
  JSONObject localKeySettings(String endpoint) { return new JSONObject().put("configured", endpoint != null && endpoint.equals(localKeyFor)); }
  static String localKey(String value) { return value; }
  void saveLocalKey(String key, String endpoint) { beforeLocalKey.run(); localKeyFor = endpoint; localKey = key; keys.add(LOCAL_FILE); }
  void removeLocalKey() { beforeLocalKey.run(); localKeyFor = null; localKey = null; keys.remove(LOCAL_FILE); }
  private JSONObject configured(String name) { return new JSONObject().put("configured", keys.contains(name)); }
  JSONObject falControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void liveControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void mossControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void qwenControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  JSONObject falCredential() { throw new AssertionError("credential read"); }
  JSONObject liveCredential() { throw new AssertionError("credential read"); }
  JSONObject mossCredential() { throw new AssertionError("credential read"); }
  JSONObject qwenCredential() { throw new AssertionError("credential read"); }
  JSONObject localCredential(JSONObject request) { return new JSONObject().put("key", request.getString("endpoint").equals(localKeyFor) ? localKey : JSONObject.NULL); }
  String displayKey(JSONObject request) { throw new AssertionError("credential display"); }
}
