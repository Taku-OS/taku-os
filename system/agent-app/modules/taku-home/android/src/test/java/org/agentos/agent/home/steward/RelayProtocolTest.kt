package org.agentos.agent.home.steward

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RelayProtocolTest {
  @Test fun strictDerConvertsToAValidEs256Signature() {
    val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val content = "dpop-payload".toByteArray()
    val der = Signature.getInstance("SHA256withECDSA").run {
      initSign(key.private); update(content); sign()
    }
    val raw = RelayDpop.p1363(der)
    assertEquals(64, raw.size)
    assertTrue(Signature.getInstance("SHA256withECDSAinP1363Format").run {
      initVerify(key.public); update(content); verify(raw)
    })
    val one = RelayDpop.p1363(bytes(0x30, 6, 2, 1, 1, 2, 1, 1))
    assertEquals(BigInteger.ONE, BigInteger(1, one.copyOfRange(0, 32)))
    assertEquals(BigInteger.ONE, BigInteger(1, one.copyOfRange(32, 64)))
  }

  @Test fun derRejectsZeroNegativeOversizedAndNonCanonicalEncodings() {
    val order = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16).toByteArray()
    val malformed = listOf(
      bytes(0x30, 0x81, 6, 2, 1, 1, 2, 1, 1), // Long-form length
      bytes(0x30, 7, 2, 2, 0, 1, 2, 1, 1), // Redundant sign octet
      bytes(0x30, 6, 2, 1, 0x80, 2, 1, 1), // Negative
      bytes(0x30, 6, 2, 1, 0, 2, 1, 1), // Zero
      bytes(0x30, 6, 2, 1, 1, 2, 1, 1, 0), // Trailing byte
      bytes(0x30, 38, 2, 33) + order + bytes(2, 1, 1), // At the curve order
    )
    malformed.forEach { encoding -> assertThrows(IllegalArgumentException::class.java) { RelayDpop.p1363(encoding) } }
  }

  @Test fun htuAndOriginKeepOnlyTheApprovedTarget() {
    assertEquals("https://desk.sg.relay.taku.ai/api/a%2Fb:@",
      RelayDpop.htu("HTTPS://DESK.SG.RELAY.TAKU.AI/api/a%2Fb:@?q=a#fragment"))
    assertEquals("https://desk.sg.relay.taku.ai/", RelayDpop.htu("https://desk.sg.relay.taku.ai"))
    val valid = "https://steward--desk.sg.relay.taku.ai"
    assertEquals("$valid/", RelaySessionStore.trustedOrigin("production", "sg", "desk", "steward", valid).toString())
    for (address in listOf("$valid.example", "$valid:444", "$valid/api", "$valid?x=y",
      "https://desk.sg.relay.taku.ai", valid.replace("https", "http"), "https://user@steward--desk.sg.relay.taku.ai")) {
      assertThrows(StewardBridge.BridgeException::class.java) {
        RelaySessionStore.trustedOrigin("production", "sg", "desk", "steward", address)
      }
    }
  }

  @Test fun pairingLinkRequiresExactlyOneLocalCode() {
    assertEquals("ABCD-1234", RelayPairCode.fromLink("taku-relay://pair?code=abcd-1234"))
    assertEquals("ABCD-1234", RelayPairCode.normalize(" abcd 1234 "))
    for (link in listOf("taku-relay://pair/?code=ABCD-1234", "taku-relay://pair:443?code=ABCD-1234",
      "taku-relay://user@pair?code=ABCD-1234", "taku-relay://pair?code=ABCD-1234#",
      "taku-relay://pair?code=ABCD-1234&code=EFGH-5678", "taku-relay://pair?code=ABCD-1234%26x%3Dy",
      "taku-relay://pair?code=%C3%9FBCD1234", "https://pair?code=ABCD-1234")) {
      assertNull(link, RelayPairCode.fromLink(link))
    }
  }

  @Test fun renewalUsesMonotonicWindowAndOldGenerationCannotPublish() {
    val cache = RelayFlights<String, RelaySessionStore.Session>()
    val calls = AtomicInteger()
    var now = 0L
    fun obtain() = cache.obtain("one", { !it.renewable(now) }) { previous ->
      calls.incrementAndGet()
      if (previous != null) assertTrue(previous.alive(now))
      RelaySessionStore.Session("value", now + 900_000)
    }
    obtain()
    now = 779_999
    assertEquals(900_000L, obtain().expiresAt)
    now = 780_000
    assertEquals(1_680_000L, obtain().expiresAt)
    assertEquals(2, calls.get())
    val producer = Executors.newSingleThreadExecutor()
    try {
      val started = CountDownLatch(1)
      val release = CountDownLatch(1)
      val old = producer.submit {
        assertThrows(StewardBridge.BridgeException::class.java) {
          cache.obtain("old", { true }) {
            started.countDown()
            assertTrue(release.await(3, TimeUnit.SECONDS))
            RelaySessionStore.Session("retired", 900_000)
          }
        }
      }
      assertTrue(started.await(3, TimeUnit.SECONDS))
      cache.removeWhere { it == "old" }
      val current = cache.obtain("new", { true }) { RelaySessionStore.Session("current", 900_000) }
      release.countDown()
      old.get(3, TimeUnit.SECONDS)
      assertEquals("current", current.token)
    } finally { producer.shutdownNow() }
  }

  @Test fun previewPolicyRejectsCsp3BypassesMultipleHeadersAndCommaPolicies() {
    val host = "preview--desk.sg.relay.taku.ai"
    val valid = "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; " +
      "connect-src 'self' wss://$host; frame-src 'none'; worker-src 'none'; child-src 'none'; " +
      "script-src-elem 'self' 'nonce-abc123'"
    assertTrue(RelaySessionStore.previewPolicy(valid, host))
    assertTrue(RelaySessionStore.previewPolicies(listOf(valid), host))
    for (bad in listOf(
      "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; script-src-elem https://evil.example",
      "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; script-src-attr 'unsafe-eval'",
      "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; style-src-elem https://evil.example",
      "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; fenced-frame-src 'self'",
      "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; navigate-to https://evil.example",
      "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; script-src-elem",
      "$valid, report-uri https://evil.example",
    )) {
      assertFalse(bad, RelaySessionStore.previewPolicy(bad, host))
      assertFalse(bad, RelaySessionStore.previewPolicies(listOf(bad), host))
    }
    assertFalse(RelaySessionStore.previewPolicies(emptyList(), host))
    assertFalse(RelaySessionStore.previewPolicies(
      listOf(valid, "default-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; report-to endpoint"),
      host,
    ))
  }

  @Test fun previewPathAndAllowedUrlBlockTraversalCaseAndPercentEncodedTakuRoutes() {
    val base = "https://preview--desk.sg.relay.taku.ai"
    val origin = base.toHttpUrl()
    val attach = "$base/_taku/session/attach?ticket=abc&next=%2F"
    assertTrue(RelayPreviewProvider.previewPath("/"))
    assertTrue(RelayPreviewProvider.previewPath("/index.html?x=1"))
    for (badPath in listOf(
      "/a/../_taku/session/attach",
      "/%2e%2e/_taku/session/attach",
      "/%5ftaku/session/attach",
      "/_%74aku/x",
      "/_TAKU/x",
      "/_taku",
      "//evil.com/x",
    )) {
      assertFalse(badPath, RelayPreviewProvider.previewPath(badPath))
    }

    assertTrue(RelayPreviewActivity.allowedUrl(origin, attach, attach, initial = true))
    assertFalse(RelayPreviewActivity.allowedUrl(origin, attach, attach, initial = false))
    assertTrue(RelayPreviewActivity.allowedUrl(origin, attach, "$base/app.js", initial = false))
    for (badUrl in listOf(
      "$base/a/../_taku/session/attach",
      "$base//_taku/session/attach",
      "$base/%5ftaku/session/attach",
      "$base/_%74aku/x",
      "$base/_TAKU/x",
      "$base/_taku",
      "https://evil.example/app.js",
    )) {
      assertFalse(badUrl, RelayPreviewActivity.allowedUrl(origin, attach, badUrl, initial = true))
    }
  }

  private fun bytes(vararg values: Int) = values.map(Int::toByte).toByteArray()
}
