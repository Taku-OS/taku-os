// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;
import android.os.Bundle;
import android.content.Context;
public class TryOnController {
 public static int starts;
 public static boolean visible, accept = true, matting;
 public static Bundle lastArgs;
 static void visible(boolean value) { visible = value; }
 static Bundle startLive(Context context, String reference, String prompt, long expires) {
  if (!visible) throw new AssertionError("start before parent foreground");
  starts++;
  lastArgs = new Bundle();
  lastArgs.putString("mode", "outfit");
  lastArgs.putString("referenceUri", reference);
  lastArgs.putString("prompt", prompt);
  lastArgs.putLong("referenceExpires", expires);
  Bundle result = new Bundle();
  result.putBoolean("ok", accept);
  result.putString("code", accept ? "starting" : "busy");
  if (accept) {
   result.putLong("attemptGeneration", CallTryOnService.generation);
   result.putBoolean("referenceMatting", matting);
  }
  return result;
 }
}
