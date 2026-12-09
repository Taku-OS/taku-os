// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;

/**
 * The caller check asks for the package manager on every connection. A handle that died with
 * system_server refuses that one connection and is not kept: the next check gets a live handle.
 */
public final class AudioConfigCallerCheckTest {
  static final int AUDIO_UID = 10123, OTHER_UID = 10456;
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }

  /** The package manager as one framework generation serves it; `dead` once that framework is gone. */
  static final class Handle implements AudioConfigBridge.Packages {
    boolean dead; int calls; int signatures = 0; String[] audioPackages = {"org.agentos.audio"};
    private void alive() throws Exception {
      calls++;
      // What a reflective call on a dead BinderProxy raises: DeadObjectException inside InvocationTargetException.
      if (dead) throw new InvocationTargetException(new IOException("DeadObjectException"));
    }
    @Override public String[] forUid(int uid) throws Exception { alive(); return uid == AUDIO_UID ? audioPackages : new String[]{"com.example.other"}; }
    @Override public int signatures(int uid, int other) throws Exception { alive(); check(other == 1000, "compared with the platform UID"); return signatures; }
  }
  static final class ServiceManager implements AudioConfigBridge.PackagesLookup {
    Handle registered; int lookups;
    @Override public AudioConfigBridge.Packages get() throws Exception {
      lookups++;
      if (registered == null) throw new IOException("The package manager is not registered");
      return registered;
    }
  }
  static boolean refusedWithFailure(ServiceManager services, int uid) {
    try { AudioConfigBridge.trusted(uid, services); return false; } catch (Exception expected) { return true; }
  }

  public static void main(String[] args) throws Exception {
    ServiceManager services = new ServiceManager();
    Handle first = new Handle();
    services.registered = first;
    check(AudioConfigBridge.trusted(AUDIO_UID, services), "the audio host is trusted");
    check(!AudioConfigBridge.trusted(OTHER_UID, services), "another package is not");
    check(services.lookups == 2, "one lookup per check, none kept");

    // system_server dies: the handle the broker last used is dead, and the service is briefly unregistered.
    first.dead = true;
    check(refusedWithFailure(services, AUDIO_UID), "a dead handle refuses the connection");
    services.registered = null;
    check(refusedWithFailure(services, AUDIO_UID), "an unregistered package manager refuses the connection");

    // The restarted framework registers a new package manager: the very next check works, with no broker restart.
    Handle second = new Handle();
    services.registered = second;
    int before = first.calls;
    check(AudioConfigBridge.trusted(AUDIO_UID, services), "trusted again after the framework restart");
    check(!AudioConfigBridge.trusted(OTHER_UID, services), "and still refusing other packages");
    check(first.calls == before && second.calls == 3, "the dead handle is never used again");
    check(services.lookups == 6, "every check looked the service up");

    // The check itself is unchanged: one package, exactly org.agentos.audio, platform signature.
    second.signatures = -3;
    check(!AudioConfigBridge.trusted(AUDIO_UID, services), "a signature mismatch is refused");
    second.signatures = 0;
    second.audioPackages = new String[]{"org.agentos.audio", "com.example.shared"};
    check(!AudioConfigBridge.trusted(AUDIO_UID, services), "a shared UID is refused");
    second.audioPackages = null;
    check(!AudioConfigBridge.trusted(AUDIO_UID, services), "an unknown UID is refused");
    System.out.println("AudioConfigCallerCheckTest passed");
  }
}
