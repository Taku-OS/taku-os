package org.agentos.agent.home.steward

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.agentos.agent.home.assistant.AgentGateway
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.GeneralSecurityException
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class StewardStorageEncryptionTest {
  private val context: Context get() = RuntimeEnvironment.getApplication()
  private val rawPrefs get() = context.getSharedPreferences("taku-steward", Context.MODE_PRIVATE)

  @Before fun setUp() {
    StewardSecretBox.keyProvider = TestStewardKeyProvider()
    rawPrefs.edit().clear().commit()
  }

  @After fun tearDown() {
    rawPrefs.edit().clear().commit()
    StewardSecretBox.keyProvider = AndroidKeyStoreProvider
  }

  private fun localComputer(id: String = "mac-mini", token: String = "secret-lan-token-123", origin: String = "http://127.0.0.1:47928") =
    StewardComputers.Computer(JSONObject().put("computerId", id).put("name", "Mac mini"), token, listOf(origin))

  private fun relayBinding(id: String = "studio", token: String = "secret-relay-token-456", scope: String = "scope-1", machineId: String = "machine-1") =
    StewardComputers.Binding(StewardComputers.Computer(JSONObject().put("computerId", id).put("name", "Mac Studio"), token, emptyList()), scope, machineId)

  @Test fun localAndRelayWritesEncryptCredentialsWithFreshIvAndRoundTrip() {
    val origin = "http://127.0.0.1:47928"
    val local = localComputer(origin = origin)
    val relay = relayBinding()

    StewardComputers.saveLocal(context, local, origin)
    StewardComputers.saveRelay(context, relay)

    val rawLocal = rawPrefs.getString("computers", null)!!
    val rawRelay = rawPrefs.getString("relay-bindings", null)!!
    assertTrue(StewardSecretBox.isEncrypted(rawLocal))
    assertTrue(StewardSecretBox.isEncrypted(rawRelay))
    for (needle in listOf("secret-lan-token-123", "mac-mini", origin)) {
      assertFalse("Raw local prefs leaked $needle", rawLocal.contains(needle))
    }
    for (needle in listOf("secret-relay-token-456", "studio", "machine-1")) {
      assertFalse("Raw relay prefs leaked $needle", rawRelay.contains(needle))
    }

    val loadedLocal = StewardComputers.local(context).single()
    assertEquals("mac-mini", loadedLocal.id)
    assertEquals("secret-lan-token-123", loadedLocal.token)
    assertEquals(listOf(origin), loadedLocal.urls)

    val loadedRelay = StewardComputers.relay(context).single()
    assertEquals("studio", loadedRelay.computer.id)
    assertEquals("secret-relay-token-456", loadedRelay.computer.token)
    assertEquals("scope-1", loadedRelay.scope)
    assertEquals("machine-1", loadedRelay.machineId)

    StewardComputers.saveLocal(context, local, origin)
    val rawLocalSecond = rawPrefs.getString("computers", null)!!
    assertTrue(StewardSecretBox.isEncrypted(rawLocalSecond))
    assertNotEquals("Same payload must get a fresh random IV", rawLocal, rawLocalSecond)
  }

  @Test fun legacyPlaintextRecordsMigrateTransparentlyAndAreReencryptedInPlace() {
    val legacyLocal = JSONArray().put(
      JSONObject()
        .put("computerId", "legacy-lan")
        .put("token", "legacy-lan-secret")
        .put("pairedUrl", "http://127.0.0.1:47928")
        .put("urls", JSONArray().put("http://127.0.0.1:47928")),
    ).toString()
    val legacyRelay = JSONArray().put(
      JSONObject()
        .put("computerId", "legacy-relay")
        .put("token", "legacy-relay-secret")
        .put("scope", "acct-1")
        .put("machineId", "mach-1"),
    ).toString()
    rawPrefs.edit()
      .putBoolean("native-pairing-migrated", true)
      .putString("computers", legacyLocal)
      .putString("relay-bindings", legacyRelay)
      .commit()

    StewardComputers.migrateLegacy(context)

    val migratedLocalRaw = rawPrefs.getString("computers", null)!!
    val migratedRelayRaw = rawPrefs.getString("relay-bindings", null)!!
    assertTrue(StewardSecretBox.isEncrypted(migratedLocalRaw))
    assertTrue(StewardSecretBox.isEncrypted(migratedRelayRaw))
    assertFalse(migratedLocalRaw.contains("legacy-lan-secret"))
    assertFalse(migratedRelayRaw.contains("legacy-relay-secret"))

    assertEquals("legacy-lan-secret", StewardComputers.local(context).single().token)
    assertEquals("legacy-relay-secret", StewardComputers.relay(context).single().computer.token)

    // Reading legacy plaintext directly without migrateLegacy also upgrades in place.
    rawPrefs.edit().putString("computers", legacyLocal).commit()
    assertEquals("legacy-lan-secret", StewardComputers.local(context).single().token)
    assertTrue(StewardSecretBox.isEncrypted(rawPrefs.getString("computers", null)!!))
  }

  @Test fun aadMismatchAndTamperedCiphertextFailClosedWithoutOverwriting() {
    StewardComputers.saveLocal(context, localComputer(), "http://127.0.0.1:47928")
    val encryptedLocal = rawPrefs.getString("computers", null)!!

    // Swapping ciphertext across preference keys must fail GCM AAD authentication.
    rawPrefs.edit().putString("relay-bindings", encryptedLocal).commit()
    val aadErr = org.junit.Assert.assertThrows(StewardBridge.BridgeException::class.java) {
      StewardComputers.relay(context)
    }
    assertEquals("STORAGE_ERROR", aadErr.code)

    // Tampering ciphertext fails closed on read and refuses mutating saves.
    val lastIdx = encryptedLocal.lastIndex
    val flipped = encryptedLocal.substring(0, lastIdx) + (if (encryptedLocal[lastIdx] == 'A') 'B' else 'A')
    rawPrefs.edit().putString("computers", flipped).commit()

    val readErr = org.junit.Assert.assertThrows(StewardBridge.BridgeException::class.java) {
      StewardComputers.local(context)
    }
    assertEquals("STORAGE_ERROR", readErr.code)

    val saveErr = org.junit.Assert.assertThrows(StewardBridge.BridgeException::class.java) {
      StewardComputers.saveLocal(context, localComputer(id = "newer"), "http://127.0.0.1:47928")
    }
    assertEquals("STORAGE_ERROR", saveErr.code)
    assertEquals("Corrupted record must not be wiped", flipped, rawPrefs.getString("computers", null))
  }

  @Test fun keystoreFailurePreventsPlaintextFallbackAndPairedFlowFailsSafe() = runBlocking {
    StewardSecretBox.keyProvider = object : KeyProvider {
      override fun getOrCreate(): SecretKey = throw GeneralSecurityException("keystore locked")
      override fun delete() = Unit
    }

    val writeErr = org.junit.Assert.assertThrows(StewardBridge.BridgeException::class.java) {
      StewardComputers.saveLocal(context, localComputer(), "http://127.0.0.1:47928")
    }
    assertEquals("STORAGE_ERROR", writeErr.code)
    assertFalse(rawPrefs.contains("computers"))

    // Pre-existing unreadable ciphertext must not crash paired(context) observers.
    StewardSecretBox.keyProvider = TestStewardKeyProvider()
    StewardComputers.saveLocal(context, localComputer(), "http://127.0.0.1:47928")
    assertNotNull(rawPrefs.getString("computers", null))
    StewardSecretBox.keyProvider = TestStewardKeyProvider() // different key -> AEADBadTagException
    assertFalse(StewardComputers.paired(context).first())
  }

  @Test fun resetClearsCorruptedStorageRotatesKeyAndAllowsFreshWrites() {
    val keyProvider = TestStewardKeyProvider()
    StewardSecretBox.keyProvider = keyProvider
    val initialKey = keyProvider.getOrCreate()
    StewardComputers.saveLocal(context, localComputer(), "http://127.0.0.1:47928")
    StewardComputers.saveRelay(context, relayBinding())

    val encryptedLocal = rawPrefs.getString("computers", null)!!
    val lastIdx = encryptedLocal.lastIndex
    val tampered = encryptedLocal.substring(0, lastIdx) + (if (encryptedLocal[lastIdx] == 'A') 'B' else 'A')
    rawPrefs.edit().putString("computers", tampered).putString("relay-active", "gen-1").commit()

    assertEquals("STORAGE_ERROR", org.junit.Assert.assertThrows(StewardBridge.BridgeException::class.java) {
      StewardComputers.local(context)
    }.code)
    assertEquals("STORAGE_ERROR", org.junit.Assert.assertThrows(StewardBridge.BridgeException::class.java) {
      StewardComputers.saveLocal(context, localComputer(id = "next"), "http://127.0.0.1:47928")
    }.code)

    StewardComputers.reset(context)

    assertFalse(rawPrefs.contains("computers"))
    assertFalse(rawPrefs.contains("relay-bindings"))
    assertFalse(rawPrefs.contains("relay-active"))
    assertTrue(StewardComputers.local(context).isEmpty())
    assertTrue(StewardComputers.relay(context).isEmpty())

    StewardComputers.saveLocal(context, localComputer(id = "recovered"), "http://127.0.0.1:47928")
    assertNotEquals("Keystore alias must rotate after reset", initialKey, keyProvider.getOrCreate())
    assertEquals("recovered", StewardComputers.local(context).single().id)
  }

  @Config(instrumentedPackages = ["org.agentos.agent.home.steward", "org.agentos.agent.home.assistant"])
  @Test fun relayPreviewProviderAndBridgeSyncAndInvalidateFailClosedOnCorruptStorage() {
    val gateway = Robolectric.setupContentProvider(TestRelayGateway::class.java, AgentGateway.AUTHORITY)
    val account = RelaySessionStore.Account("acct-1", "gen-1", "production")
    gateway.status = """{"signedIn":true,"scope":"acct-1","generation":"gen-1","environment":"production"}"""
    Settings.Global.putString(context.contentResolver, RelaySessionStore.ACCOUNT_SETTING, """{"relayGeneration":"gen-1"}""")

    StewardComputers.saveRelay(context, relayBinding(scope = "acct-1", machineId = "mach-1"))
    StewardComputers.publishRelay(context, account)
    val bridge = StewardBridge.get(context)
    assertEquals(account, bridge.relay.account())

    // Corrupt both stores with ciphertext sealed under an unknown key.
    rawPrefs.edit()
      .putString("computers", "enc:v1:AAAAAAAAAAAAAAAA:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
      .putString("relay-bindings", "enc:v1:BBBBBBBBBBBBBBBB:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB")
      .commit()

    val previewProvider = Robolectric.setupContentProvider(RelayPreviewProvider::class.java, "org.agentos.agent.relay-preview")
    val route = RelaySessionStore.Route(account, "mach-1", "preview", "https://steward--desk.sg.relay.taku.ai".toHttpUrl())
    val handle = RelayPreviewProvider.stagePending(route, "https://steward--desk.sg.relay.taku.ai/_taku/session/attach", SystemClock.elapsedRealtime() + 60_000)
    assertNull(previewProvider.call("redeem", handle, null))

    StewardComputers.publishRelay(context, account)
    assertNull(rawPrefs.getString("relay-active", null))

    bridge.syncIsland("""{"synced":{"mach-1":1},"sessions":[]}""")

    // Signing out triggers StewardBridge.invalidate(account); it must not crash the process.
    gateway.status = """{"signedIn":false}"""
    Settings.Global.putString(context.contentResolver, RelaySessionStore.ACCOUNT_SETTING, null)
    assertNull(bridge.relay.account())
  }

  internal class TestRelayGateway : ContentProvider() {
    var status = "{}"
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
      if (method != "relayControl" || JSONObject(arg!!).optString("operation") != "status") return null
      return Bundle().apply { putString("result", """{"ok":true,"result":$status}""") }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
  }
}
