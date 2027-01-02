// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** LiveScreenPolicy: protected or unknown apps mask, the policy is read off the caller's thread and cached. */
fun main() {
  var now = 1_000L
  var front: String? = "com.example.maps"
  var policy: Set<String>? = setOf("com.chase.sig.android", "com.example.blocked")
  var reads = 0
  var lookups = 0
  val pending = ArrayList<Runnable>()
  val screen = LiveScreenPolicy({ lookups++; front }, { reads++; policy }, { now }, { pending.add(it) })
  fun run() { val work = pending.toList(); pending.clear(); work.forEach(Runnable::run) }

  check(screen.reason() == LiveScreenPolicy.SENSITIVE_APP) { "no policy known yet: masked" }
  check(pending.size == 1 && reads == 0) { "the policy is read off the caller's thread" }
  run()
  check(screen.reason() == null && reads == 1) { "an ordinary app with the policy known" }
  front = "com.chase.sig.android"; now += LiveScreenPolicy.FOREGROUND_MS
  check(screen.reason() == LiveScreenPolicy.SENSITIVE_APP) { "a built-in sensitive app" }
  front = "com.example.blocked"; now += LiveScreenPolicy.FOREGROUND_MS
  check(screen.reason() == LiveScreenPolicy.SENSITIVE_APP) { "an app blocked for workspaces" }
  front = null; now += LiveScreenPolicy.FOREGROUND_MS
  check(screen.reason() == LiveScreenPolicy.SENSITIVE_APP) { "an unknown app in front" }
  val before = lookups
  screen.reason(); screen.reason()
  check(lookups == before) { "the app in front is looked up at most every ${LiveScreenPolicy.FOREGROUND_MS} ms" }
  front = "com.example.maps"; now += LiveScreenPolicy.FOREGROUND_MS
  check(screen.reason() == null && pending.isEmpty()) { "within the window the policy is not read again" }

  now += LiveScreenPolicy.POLICY_MS
  policy = null
  screen.reason(); run()
  check(reads == 2 && screen.reason() == null) { "a failed refresh keeps the last known policy" }
  screen.reason()
  check(pending.isEmpty()) { "a failed read is not retried on every frame" }
  now += LiveScreenPolicy.RETRY_MS
  policy = setOf("com.example.maps")
  screen.reason(); run(); now += LiveScreenPolicy.FOREGROUND_MS
  check(screen.reason() == LiveScreenPolicy.SENSITIVE_APP && reads == 3) { "a later read applies the user's new block" }

  var asked = 0
  val current = LiveScreenPolicy({ asked++; "com.example.maps" }, { emptySet() }, { now }, { it.run() }, foregroundMs = 0)
  repeat(3) { current.reason() }
  check(asked == 3) { "a caller about to send a picture never hears an earlier answer" }

  val never = LiveScreenPolicy({ "com.example.maps" }, { null }, { now }, { it.run() })
  check(never.reason() == LiveScreenPolicy.SENSITIVE_APP) { "a policy that cannot be read masks" }
  println("PASS LiveScreenPolicyTest: protected, blocked and unknown apps mask; reads are off-thread, cached and rate-limited")
}
