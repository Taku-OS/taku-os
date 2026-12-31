// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;

/** Host checks for the MOSS-Live key view and the default Live Talk provider of an unsaved selection. */
public final class LiveProviderDefaultsTest {
  static void check(boolean condition, String label) { if (!condition) throw new AssertionError(label); }
  static void write(File dir, String name, String text) throws Exception {
    Files.write(new File(dir, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
  }
  static void clear(File dir) { for (File f : dir.listFiles()) f.delete(); }

  public static void main(String[] args) throws Exception {
    File dir = Files.createTempDirectory("taku-live-provider").toFile();
    ByokProviders byok = new ByokProviders(dir, new File(dir, "magpie"), "http://127.0.0.1:1");

    String[][] combinations = {
      // fal, gemini, moss -> default
      {"", "", "", "fal-grok"}, {"fal", "", "", "fal-grok"}, {"", "gemini", "", "gemini-live"}, {"", "", "moss", "moss-live"},
      {"fal", "gemini", "", "fal-grok"}, {"fal", "", "moss", "moss-live"}, {"", "gemini", "moss", "moss-live"}, {"fal", "gemini", "moss", "moss-live"},
    };
    for (String[] keys : combinations) {
      clear(dir);
      if (!keys[0].isEmpty()) write(dir, "fal.json", "{\"key\":\"fal-fixture-key-1234\"}");
      if (!keys[1].isEmpty()) write(dir, "gemini-live.json", "{\"key\":\"gemini-fixture-key-5678\"}");
      if (!keys[2].isEmpty()) write(dir, "moss.json", "{\"key\":\"moss-fixture-key-abcd\"}");
      String label = String.join("+", keys[0], keys[1], keys[2]);
      check(AudioConfigBridge.defaultLiveProfile(byok).equals(keys[3]), "default for keys " + label);
      check(AudioConfigBridge.liveProfileId(new JSONObject(), byok).equals(keys[3]), "no explicit choice follows the default for " + label);
      for (String chosen : new String[] {"fal-grok", "gemini-live", "moss-live", "skydive", "qwen-omni", "local"})
        check(AudioConfigBridge.liveProfileId(new JSONObject().put("liveProfileId", chosen), byok).equals(chosen), "explicit " + chosen + " wins for " + label);
    }

    // Saving a fal key and then a MOSS key, with no explicit choice, moves the default to MOSS-Live.
    clear(dir);
    JSONObject unchosen = new JSONObject().put("revision", 0).put("profiles", new JSONObject());
    check(AudioConfigBridge.liveProfileId(unchosen, byok).equals("fal-grok"), "no key: Grok");
    write(dir, "fal.json", "{\"key\":\"fal-fixture-key-1234\"}");
    check(AudioConfigBridge.liveProfileId(unchosen, byok).equals("fal-grok"), "fal key: Grok");
    write(dir, "moss.json", "{\"key\":\"moss-fixture-key-abcd\"}");
    check(AudioConfigBridge.liveProfileId(unchosen, byok).equals("moss-live"), "a later MOSS key switches to MOSS-Live");
    check(!unchosen.has("liveProfileId"), "the default is never pinned");

    clear(dir);
    JSONObject none = byok.mossSettings();
    check(!none.getBoolean("configured") && none.isNull("masked") && none.isNull("error"), "no MOSS key");
    write(dir, "moss.json", "{\"key\":\"moss-fixture-key-abcd\"}");
    write(dir, "gemini-live.json", "{\"key\":\"gemini-fixture-key-5678\"}");
    JSONObject saved = byok.mossSettings();
    check(saved.getBoolean("configured") && saved.getString("masked").equals("•••• abcd") && saved.isNull("error"), "masked MOSS key");
    check(!saved.toString().contains("moss-fixture-key"), "settings never expose the key");
    JSONObject display = new JSONObject().put("provider", "moss").put("masked", saved.getString("masked"));
    check("moss-fixture-key-abcd".equals(byok.displayKey(display)), "native display receives the whole value");
    for (String provider : new String[]{"gemini", "other", "../moss"}) {
      try {
        byok.displayKey(display.put("provider", provider));
        throw new AssertionError("unexpected display for stale or invalid provider");
      } catch (java.io.IOException expected) { }
    }
    String ui = "org.agentos.agent";
    check(ui.equals(AudioConfigBridge.verifiedClient(10187, new String[]{ui}, true)), "signed owner UI");
    check(AudioConfigBridge.verifiedClient(10187, new String[]{ui}, false) == null, "unsigned UI");
    check(AudioConfigBridge.verifiedClient(110187, new String[]{ui}, true) == null, "secondary user");
    check(AudioConfigBridge.verifiedClient(10187, new String[]{ui, "other"}, true) == null, "shared UID");
    check(AudioConfigBridge.verifiedClient(10187, new String[]{"other"}, true) == null, "other signed app");
    String engine = "org.agentos.audio";
    check(engine.equals(AudioConfigBridge.verifiedClient(10123, new String[]{engine}, true)), "the owner's engine");
    for (int uid : new int[]{110123, 1000, 0, -1, 9999}) check(AudioConfigBridge.verifiedClient(uid, new String[]{engine}, true) == null, "engine of uid " + uid);
    check(byok.geminiSettings().getBoolean("configured"), "Gemini key independent of MOSS");

    // Qwen: the key is masked, its workspace is shown, and neither the default nor other providers follow it.
    write(dir, "qwen.json", "{\"key\":\"qwen-fixture-key-wxyz\",\"workspace\":\"ws-fixture\"}");
    JSONObject qwen = byok.qwenSettings();
    check(qwen.getBoolean("configured") && qwen.getString("masked").equals("•••• wxyz") && qwen.getString("workspace").equals("ws-fixture")
      && !qwen.toString().contains("qwen-fixture-key"), "masked Qwen key: " + qwen);
    check("qwen-fixture-key-wxyz".equals(byok.displayKey(new JSONObject().put("provider", "qwen").put("masked", qwen.getString("masked")))), "native display of the Qwen key");
    write(dir, "qwen.json", "{\"key\":\"qwen-fixture-key-wxyz\",\"workspace\":\"sk-pasted-in-the-wrong-field\"}");
    check(byok.qwenSettings().isNull("workspace"), "a key in the workspace field never becomes a host name");
    for (String workspace : new String[] {"sk-pasted-in-the-wrong-field", "a.b", "UPPER", "x"}) {
      try { byok.qwenControl(new JSONObject().put("action", "saveQwenKey").put("key", "qwen-fixture-key-wxyz").put("workspace", workspace)); throw new AssertionError("workspace " + workspace); }
      catch (AudioConfigFailure refused) { check(refused.code.equals("INVALID_ARGUMENT"), "workspace " + workspace); }
    }
    // A key is only ever read together with the workspace it was saved with, also while the user replaces both.
    java.nio.file.Path account = new File(dir, "qwen.json").toPath(), next = new File(dir, "qwen.next").toPath();
    java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
    Thread user = new Thread(() -> {
      try {
        for (int i = 0; !done.get(); i++) {
          java.nio.file.Files.writeString(next, "{\"key\":\"qwen-key-" + i % 2 + "\",\"workspace\":\"ws-number-" + i % 2 + "\"}");
          java.nio.file.Files.move(next, account, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
      } catch (java.io.IOException broken) { throw new AssertionError(broken); }
    });
    write(dir, "qwen.json", "{\"key\":\"qwen-key-0\",\"workspace\":\"ws-number-0\"}");
    user.start();
    try {
      for (int i = 0; i < 2000; i++) {
        JSONObject pair = byok.qwenCredential();
        String key = pair.getString("key"), workspace = pair.getString("workspace");
        check(key.substring(key.length() - 1).equals(workspace.substring(workspace.length() - 1)), "one user's key at another's host: " + workspace);
      }
    } finally { done.set(true); user.join(); }
    byok.qwenControl(new JSONObject().put("action", "removeQwenKey"));
    check(!byok.qwenSettings().getBoolean("configured"), "removed Qwen key");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("moss-live"), "Qwen never changes the default");

    // The key of the user's own server is only ever used with the address it was saved for.
    String home = "https://192.168.1.20/v1", other = "https://192.168.1.21/v1";
    JSONObject saveLocal = new JSONObject().put("action", "saveLocalKey");
    for (String[] wrong : new String[][] {{"server-key", null}, {"", home}, {"two words", home}, {"schl\u00fcssel", home}, {"\u5bc6\u94a5", home}}) {
      try { byok.localControl(saveLocal.put("key", wrong[0]), wrong[1]); throw new AssertionError("accepted a key that cannot be used"); }
      catch (AudioConfigFailure refused) { check(refused.code.equals("INVALID_ARGUMENT"), "local key: " + refused.code); }
    }
    write(dir, "local-live.json", new JSONObject().put("key", "local-fixture-key-9876").put("endpoint", home).toString());
    JSONObject localKey = byok.localKeySettings(home);
    check(localKey.getBoolean("configured") && localKey.getString("masked").equals("•••• 9876") && !localKey.toString().contains("local-fixture"), "masked server key: " + localKey);
    check("local-fixture-key-9876".equals(byok.displayKey(new JSONObject().put("provider", "local").put("masked", "•••• 9876"))), "native display of the server key");
    check(byok.localCredential(new JSONObject().put("endpoint", home)).getString("key").equals("local-fixture-key-9876"), "the key for its own address");
    check(byok.localCredential(new JSONObject().put("endpoint", other)).isNull("key") && !byok.localKeySettings(other).getBoolean("configured")
      && !byok.localKeySettings(null).getBoolean("configured"), "no key for another address");
    byok.localMoved(home);
    check(byok.localKeySettings(home).getBoolean("configured"), "the same address keeps it");
    byok.localMoved(other);
    check(!new File(dir, "local-live.json").exists(), "a moved server leaves no key behind");
    write(dir, "local-live.json", "{\"key\":\"nobody-knows-whose\"}");
    check(byok.localKeySettings(home).getString("error").equals("KEY_UNREADABLE"), "a key without an address is not used");
    try { byok.localCredential(new JSONObject().put("endpoint", home)); throw new AssertionError("used a key without an address"); }
    catch (AudioConfigFailure refused) { check(refused.code.equals("PROVIDER_NOT_CONFIGURED"), "unreadable server key"); }
    byok.localControl(new JSONObject().put("action", "removeLocalKey"), home);
    check(!byok.localKeySettings(home).getBoolean("configured") && byok.localKeySettings(home).isNull("error"), "removed server key");

    write(dir, "moss.json", "{\"key\":42}");
    JSONObject unreadable = byok.mossSettings();
    check(!unreadable.getBoolean("configured") && unreadable.getString("error").equals("KEY_UNREADABLE"), "unreadable MOSS key degrades");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("moss-live"), "an unreadable MOSS key still marks a MOSS device");

    clear(dir);
    write(dir, "gemini-live.json", "{\"key\":\"gemini-fixture-key-5678\"}");
    write(dir, "fal.json", "not json");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("fal-grok"), "an unreadable fal key still counts as a fal key");
    clear(dir); dir.delete();
    System.out.println("PASS LiveProviderDefaultsTest: default provider for every key combination, explicit choice wins, MOSS key masking and unreadable keys, owner profile only, Qwen key and workspace read together, a server key bound to its address");
  }
}
