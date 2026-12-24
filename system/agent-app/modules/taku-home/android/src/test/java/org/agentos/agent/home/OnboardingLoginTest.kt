package org.agentos.agent.home

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.agentos.agent.home.onboarding.DeviceCodeSignIn
import org.agentos.agent.home.onboarding.OnboardingLogin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingLoginTest {
  private val issued = DeviceCodeSignIn("https://auth.openai.com/codex/device", "ABCD-EFGH")
  private val ready = OnboardingLogin.Status("disconnected", false, null)
  private val pending = OnboardingLogin.Status("pending", false, issued)

  @Test fun skipBeforeTheIoDispatchStartsNoLogin() {
    val login = OnboardingLogin({ error("read") }, { error("issue") }, { error("cancel") })
    val ticket = login.generation
    assertNull(login.leave())
    assertFalse(login.start(ticket))
  }

  @Test fun skipWhileWaitingForADeviceCodeRetiresTheReplyWithoutBlocking() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    var status = ready
    var cancelled = 0
    val login = OnboardingLogin(
      read = { status },
      issue = {
        entered.countDown()
        check(release.await(5, TimeUnit.SECONDS))
        status = pending
        issued
      },
      cancel = { cancelled++ },
    )
    val io = Executors.newSingleThreadExecutor()
    try {
      val ticket = login.generation
      val started = io.submit<Boolean> { login.start(ticket) }
      assertTrue(entered.await(5, TimeUnit.SECONDS))
      assertNull(login.leave())
      release.countDown()
      assertFalse(started.get(5, TimeUnit.SECONDS))
      assertEquals(1, cancelled)
      assertNull(login.leave())
    } finally {
      release.countDown()
      io.shutdownNow()
    }
  }

  @Test fun skipNeverClaimsSomeoneElsesPendingLogin() {
    for (existing in listOf(pending, pending.copy(challenge = null), ready.copy(phase = "starting"),
        ready.copy(phase = "verifying"), ready.copy(phase = "connected", connected = true))) {
      val login = OnboardingLogin({ existing }, { error("unexpected start") }, { error("unexpected cancel") })
      assertFalse(login.start(login.generation))
      assertNull(login.leave())
    }
  }

  @Test fun aQueuedCancellationRechecksTheExactPendingCodeAndAccount() {
    for (later in listOf(pending, pending.copy(connected = true), pending.copy(phase = "verifying"),
        pending.copy(phase = "failed"), pending.copy(challenge = null),
        pending.copy(challenge = issued.copy(code = "REPLACED")),
        pending.copy(challenge = issued.copy(url = "https://chatgpt.com/device")))) {
      var status = ready
      var cancelled = 0
      val login = OnboardingLogin({ status }, { issued }, { cancelled++ })
      assertTrue(login.start(login.generation))
      val cleanup = requireNotNull(login.leave())
      assertNull(login.leave())
      status = later
      login.cancelIfPending(cleanup)
      assertEquals(if (later == pending) 1 else 0, cancelled)
    }
  }
}
