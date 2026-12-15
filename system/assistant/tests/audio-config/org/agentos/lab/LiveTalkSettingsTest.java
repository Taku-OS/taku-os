// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/**
 * The real AudioConfigBridge settings path for Live Talk: `configureLiveTalk` (locked reads) and the
 * effective provider, against host doubles for the key store and the policy file root.
 */
public final class LiveTalkSettingsTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject settings(JSONObject request) throws Exception { return AudioConfigBridge.settings(request.put("op", "settings")); }
  static JSONObject live(JSONObject snapshot) { return snapshot.getJSONObject("live"); }
  static JSONObject saved() throws Exception { return new JSONObject(Files.readString(new File(SystemAi.ROOT, "audio-settings.json").toPath())); }
  static String refused(JSONObject request) throws Exception {
    try { settings(request); } catch (AudioConfigFailure failure) { return failure.code; }
    throw new AssertionError("accepted " + request);
  }
  static JSONObject lockedReads(Object value) { return new JSONObject().put("action", "configureLiveTalk").put("allowLockedReads", value); }

  public static void main(String[] args) throws Exception {
    ByokProviders keys = NativeBridge.byok;
    // Locked reads: allowed until the user turns them off.
    JSONObject read = settings(new JSONObject().put("action", "read"));
    check(live(read).getBoolean("allowLockedReads"), "locked reads default to allowed");
    long revision = read.getLong("audioRevision");
    check(settings(lockedReads(true)).getLong("audioRevision") == revision, "allowing while unset is no change");
    JSONObject off = settings(lockedReads(false));
    check(!live(off).getBoolean("allowLockedReads") && off.getLong("audioRevision") == revision + 1, "turning locked reads off saves once");
    check(saved().getJSONObject("liveTalk").get("allowLockedReads").equals(false), "stored as liveTalk.allowLockedReads");
    check(settings(lockedReads(false)).getLong("audioRevision") == revision + 1, "the same value again keeps the revision");
    JSONObject on = settings(lockedReads(true));
    check(live(on).getBoolean("allowLockedReads") && on.getLong("audioRevision") == revision + 2, "turning them back on saves");
    for (Object wrong : new Object[] {"false", 0, JSONObject.NULL})
      check(refused(lockedReads(wrong)).equals("INVALID_ARGUMENT"), "non-boolean " + wrong);
    check(refused(new JSONObject().put("action", "configureLiveTalk")).equals("INVALID_ARGUMENT"), "missing field");
    check(refused(lockedReads(false).put("profileId", "moss-live")).equals("INVALID_ARGUMENT"), "extra field");
    check(live(settings(new JSONObject().put("action", "read"))).getBoolean("allowLockedReads"), "refused writes change nothing");
    // A damaged value reads as not allowed; the GUI's switch repairs it.
    Files.writeString(new File(SystemAi.ROOT, "audio-settings.json").toPath(), saved().put("liveTalk", new JSONObject().put("allowLockedReads", "yes")).toString());
    check(!live(settings(new JSONObject().put("action", "read"))).getBoolean("allowLockedReads"), "a malformed value fails closed");
    check(live(settings(lockedReads(true))).getBoolean("allowLockedReads"), "a write repairs it");

    // Provider: computed from the keys present until the user chooses one.
    check(live(settings(new JSONObject().put("action", "read"))).getString("profileId").equals("fal-grok"), "no key: Grok");
    keys.keys.add("fal.json");
    check(live(settings(new JSONObject().put("action", "read"))).getString("profileId").equals("fal-grok"), "fal key: Grok");
    keys.keys.add(ByokProviders.MOSS_FILE);
    JSONObject moss = live(settings(new JSONObject().put("action", "read")));
    check(moss.getString("profileId").equals("moss-live") && moss.getBoolean("configured"), "a later MOSS key switches an unchosen default");
    check(!saved().has("liveProfileId"), "the default is never stored");
    // An explicit choice equal to the current default is still stored, and then wins over key changes.
    long before = saved().getLong("revision");
    settings(new JSONObject().put("action", "selectLiveProvider").put("profileId", "moss-live"));
    check(saved().getString("liveProfileId").equals("moss-live") && saved().getLong("revision") == before + 1, "a choice equal to the default is stored");
    keys.keys.remove(ByokProviders.MOSS_FILE);
    JSONObject chosen = live(settings(new JSONObject().put("action", "read")));
    check(chosen.getString("profileId").equals("moss-live") && !chosen.getBoolean("configured"), "an explicit choice wins after its key is removed");
    settings(new JSONObject().put("action", "selectLiveProvider").put("profileId", "gemini-live"));
    keys.keys.add(ByokProviders.MOSS_FILE);
    check(live(settings(new JSONObject().put("action", "read"))).getString("profileId").equals("gemini-live"), "an explicit choice wins over a new MOSS key");
    System.out.println("PASS LiveTalkSettingsTest: configureLiveTalk validation, revisions and default, explicit provider choice");
  }
}
