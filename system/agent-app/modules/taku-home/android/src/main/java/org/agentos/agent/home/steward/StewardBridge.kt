package org.agentos.agent.home.steward

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.distinctUntilChanged
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/** App-private pairings. A Relay binding belongs to an account, a LAN pairing to this phone. */
object StewardComputers {
  private const val PREFS = "taku-steward"
  private const val LOCAL = "computers"
  private const val RELAY = "relay-bindings"
  private const val MIGRATED = "native-pairing-migrated"
  private const val ACTIVE = "relay-active"
  internal data class Computer(val info: JSONObject, val token: String, val urls: List<String>) {
    val id: String get() = info.getString("computerId")
  }
  internal data class Binding(val computer: Computer, val scope: String, val machineId: String)

  private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  @Synchronized private fun read(context: Context, key: String): List<JSONObject> {
    val raw = prefs(context).getString(key, null) ?: return emptyList()
    if (StewardSecretBox.isEncrypted(raw)) {
      return runCatching {
        objects(JSONArray(StewardSecretBox.decrypt(raw, key)))
      }.getOrElse {
        throw StewardBridge.BridgeException("STORAGE_ERROR")
      }
    }
    val rows = runCatching { objects(JSONArray(raw)) }.getOrElse {
      throw StewardBridge.BridgeException("STORAGE_ERROR")
    }
    write(context, key, rows)
    return rows
  }

  private fun seal(key: String, values: Collection<JSONObject>): String = runCatching {
    StewardSecretBox.encrypt(JSONArray(values).toString(), key)
  }.getOrElse {
    throw StewardBridge.BridgeException("STORAGE_ERROR")
  }

  private fun ensureEncrypted(context: Context) {
    for (key in listOf(LOCAL, RELAY)) {
      val raw = prefs(context).getString(key, null) ?: continue
      if (!StewardSecretBox.isEncrypted(raw)) read(context, key)
    }
  }

  internal fun local(context: Context) = read(context, LOCAL).mapNotNull(::localRecord)
  internal fun relay(context: Context) = read(context, RELAY).mapNotNull { value ->
    val computer = parseComputer(value, emptyList()) ?: return@mapNotNull null
    Binding(computer, value.getString("scope"), value.getString("machineId"))
  }

  fun paired(context: Context) = kotlinx.coroutines.flow.callbackFlow {
    val prefs = prefs(context)
    fun publish() {
      val generation = android.provider.Settings.Global.getString(context.contentResolver, RelaySessionStore.ACCOUNT_SETTING)
        ?.let { runCatching { JSONObject(it).optString("relayGeneration") }.getOrNull() }
      val hasLocal = runCatching { local(context).isNotEmpty() }.getOrDefault(false)
      val active = prefs.getString(ACTIVE, null).let { it != null && it == generation }
      trySend(hasLocal || active)
    }
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == LOCAL || key == ACTIVE) publish() }
    prefs.registerOnSharedPreferenceChangeListener(listener)
    publish()
    awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
  }.distinctUntilChanged()

  internal fun publishRelay(context: Context, account: RelaySessionStore.Account?) {
    val visible = account?.takeIf {
      runCatching { relay(context) }.getOrDefault(emptyList()).any { binding -> binding.scope == it.scope }
    }
    prefs(context).edit().putString(ACTIVE, visible?.generation).apply()
  }

  /** Explicit recovery escape hatch: wipes unreadable Steward storage and rotates its Keystore key. */
  @Synchronized internal fun reset(context: Context) {
    if (!prefs(context).edit().remove(LOCAL).remove(RELAY).remove(ACTIVE).commit()) {
      throw StewardBridge.BridgeException("STORAGE_ERROR")
    }
    runCatching { StewardSecretBox.keyProvider.delete() }
  }

  // The Phase 1 mirror has most pairings. Merge any records committed to legacy AsyncStorage
  // before the mirror became available. Re-import after a crash does not overwrite native data.
  @Synchronized internal fun migrateLegacy(context: Context) {
    ensureEncrypted(context)
    val prefs = prefs(context)
    if (prefs.getBoolean(MIGRATED, false)) return
    // Phase 1 used AsyncStorage 2.x's Android legacy SQLite store. The one-time import
    // stays in this process and deletes only the old Steward record after the native commit.
    val path = context.getDatabasePath("RKStorage")
    if (path.isFile) {
      android.database.sqlite.SQLiteDatabase.openDatabase(path.path, null,
        android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { db ->
        val key = arrayOf("taku.steward/computers.v1")
        val legacy = db.query("catalystLocalStorage", arrayOf("value"), "key = ?", key, null, null, null).use {
          if (it.moveToFirst()) it.getString(0) else "[]"
        }
        importLegacy(context, legacy)
        db.delete("catalystLocalStorage", "key = ?", key)
      }
    }
    prefs.edit().putBoolean(MIGRATED, true).commit()
  }

  @Synchronized internal fun importLegacy(context: Context, legacy: String) {
    val rows = runCatching { objects(JSONArray(legacy)) }.getOrElse { emptyList() }
    val merged = (rows + read(context, LOCAL)).mapNotNull { value ->
      val urls = value.optJSONArray("urls") ?: JSONArray().apply {
        put(value.optString("lanUrl"))
        put(value.optString("pairedUrl"))
      }
      val record = localRecord(JSONObject(value.toString()).put("urls", urls)) ?: return@mapNotNull null
      saved(record).put("pairedUrl", value.optString("pairedUrl")).put("urls", JSONArray(record.urls))
    }.associateBy { it.getString("computerId") }
    write(context, LOCAL, merged.values)
  }

  @Synchronized internal fun saveLocal(context: Context, record: Computer, origin: String) {
    val value = saved(record).put("pairedUrl", origin).put("urls", JSONArray(record.urls))
    write(context, LOCAL, read(context, LOCAL).filter { it.optString("computerId") != record.id } + value)
  }

  @Synchronized internal fun saveRelay(context: Context, binding: Binding) {
    val value = saved(binding.computer).put("scope", binding.scope).put("machineId", binding.machineId)
    write(context, RELAY, read(context, RELAY).filter {
      it.optString("scope") != binding.scope || it.optString("machineId") != binding.machineId
    } + value)
  }

  @Synchronized internal fun removeRelay(context: Context, scope: String, machineId: String) {
    write(context, RELAY, read(context, RELAY).filter {
      it.optString("scope") != scope || it.optString("machineId") != machineId
    })
  }

  /** Commit both local stores together and return only the Preview routes this removal retired. */
  @Synchronized internal fun removeComputer(context: Context, id: String, scope: String?): List<String> {
    val local = read(context, LOCAL).filter { it.optString("computerId") != id }
    val (removed, kept) = read(context, RELAY).partition {
      scope != null && it.optString("scope") == scope && it.optString("computerId") == id
    }
    if (!prefs(context).edit().putString(LOCAL, seal(LOCAL, local))
        .putString(RELAY, seal(RELAY, kept)).commit()) throw StewardBridge.BridgeException("STORAGE_ERROR")
    return removed.map { it.getString("machineId") }
  }

  private fun write(context: Context, key: String, values: Collection<JSONObject>) {
    if (!prefs(context).edit().putString(key, seal(key, values)).commit()) {
      throw StewardBridge.BridgeException("STORAGE_ERROR")
    }
  }

  internal fun localOrigin(raw: String): HttpUrl? {
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("https", "http") || uri.host == null || uri.rawUserInfo != null ||
      uri.rawPath !in setOf("", "/") || uri.rawQuery != null || uri.rawFragment != null ||
      uri.host.endsWith(".relay.taku.ai", ignoreCase = true)) return null
    return raw.toHttpUrlOrNull()
  }

  internal fun localRecord(value: JSONObject): Computer? {
    val origin = value.optString("pairedUrl")
    val parsed = localOrigin(origin) ?: return null
    val candidates = value.optJSONArray("urls") ?: JSONArray()
    val urls = ((0 until candidates.length()).map { candidates.optString(it) }.filter {
      it == origin || (loopback(parsed) && localOrigin(it)?.host?.endsWith(".local") == true)
    } + origin).distinct()
    return parseComputer(value, urls)
  }

  internal fun loopback(url: HttpUrl) = url.host in setOf("localhost", "127.0.0.1", "::1")
  private fun parseComputer(value: JSONObject, urls: List<String>): Computer? {
    val id = value.optString("computerId")
    val token = value.optString("token")
    if (!StewardSessionActivity.Ids.valid(id, id) || token.isBlank()) return null
    return Computer(info(value), token, urls)
  }
  internal fun info(value: JSONObject) = JSONObject().apply {
    if (value.has("id") && !value.has("computerId")) put("computerId", value.get("id"))
    for (key in listOf("computerId", "name", "os", "location", "label", "agents", "version", "pairingActive", "lanUrls")) {
      if (value.has(key)) put(key, value.get(key))
    }
  }
  private fun saved(value: Computer) = JSONObject(value.info.toString()).put("token", value.token)
  internal fun objects(array: JSONArray): List<JSONObject> = (0 until array.length()).mapNotNull(array::optJSONObject)
}

internal class StewardBridge private constructor(private val context: Context) {
  class BridgeException(
    val code: String, val status: Int = 0, val source: String = "steward", val details: JSONObject? = null, val publicMessage: String = code,
  ) : IOException(code)
  private data class Selected(val transport: StewardTransport, val version: String, val until: Long)
  private data class Stream(val origin: String, val call: StewardCall)
  private data class Machines(val account: RelaySessionStore.Account, val rows: List<JSONObject>, val until: Long)
  private val selections = java.util.concurrent.ConcurrentHashMap<String, Selected>()
  private val activeStreams = java.util.concurrent.ConcurrentHashMap<String, Stream>()
  private val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
  private val media = LinkedHashMap<String, Media>()
  private val pendingPair = LinkedHashMap<String, PairInspection>()
  private data class Media(val id: String, val path: String, val version: String, val until: Long)
  private data class PairInspection(val code: String, val account: RelaySessionStore.Account, val until: Long)
  @Volatile private var machines: Machines? = null
  internal val relay = RelaySessionStore(context, ::invalidate)

  init {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    if (connectivity != null) runCatching {
      connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        private var network = connectivity.activeNetwork
        override fun onAvailable(next: Network) {
          if (network != next) {
            network = next
            networkChanged()
          }
        }
        override fun onLost(lost: Network) {
          if (network == lost) {
            network = null
            networkChanged()
          }
        }
      })
    }
  }

  private fun networkChanged() {
    selections.clear()
    activeStreams.values.forEach { it.call.cancel() }
  }

  fun listen(listener: (Boolean) -> Unit): AutoCloseable {
    listeners.add(listener)
    return AutoCloseable { listeners.remove(listener) }
  }

  private fun changed(accountChanged: Boolean = false) { listeners.forEach { it(accountChanged) } }
  fun pairHandoffChanged() = changed()

  private fun relayBindings(account: RelaySessionStore.Account?): List<StewardComputers.Binding> =
    if (account == null) emptyList() else StewardComputers.relay(context).filter { it.scope == account.scope }

  /** Check pairings when the worker consumes the snapshot, which can lag behind account changes. */
  fun syncIsland(json: String) {
    val pairedIds = runCatching { StewardComputers.local(context).mapTo(mutableSetOf()) { it.id } }.getOrElse { mutableSetOf() }
    runCatching { relayBindings(relay.publishedAccount()) }.getOrDefault(emptyList()).mapTo(pairedIds) { it.computer.id }
    StewardIsland.sync(context, json, pairedIds)
  }

  private fun invalidate(account: RelaySessionStore.Account?) {
    if (account != null) {
      val localIds = runCatching { StewardComputers.local(context).mapTo(mutableSetOf()) { it.id } }.getOrDefault(emptySet())
      val ids = runCatching { relayBindings(account).mapTo(mutableSetOf()) { it.computer.id } }.getOrNull()
      if (ids != null) {
        for (id in ids) disconnect(id)
        synchronized(media) { media.values.removeAll { it.id in ids } }
      } else {
        networkChanged()
        synchronized(media) { media.clear() }
      }
      machines = null
      synchronized(pendingPair) { pendingPair.clear() }
      StewardComputers.publishRelay(context, null)
      RelayPreviewProvider.clear(context)
      val clearedIds = ids ?: emptySet()
      StewardIsland.dispatch {
        StewardNotifications.cancelRemoved(context, clearedIds, clearedIds + localIds)
        StewardIsland.removeComputers(context, clearedIds - localIds)
      }
    }
    changed(accountChanged = true)
  }

  fun discover(base: String, timeout: Long): JSONObject {
    val address = StewardComputers.localOrigin(base) ?: fail("INVALID_ADDRESS")
    return StewardComputers.info(JSONObject(DirectBridgeTransport(address, null).request("GET", "/api/info", null, timeout, false)))
  }

  fun pairDirect(base: String, expected: String, code: String, device: String): JSONObject {
    runCatching { StewardComputers.migrateLegacy(context) }
    val origin = StewardComputers.localOrigin(base) ?: fail("INVALID_ADDRESS")
    val public = discover(base, 3000)
    if (public.optString("computerId") != expected) fail("WRONG_ENVIRONMENT")
    val paired = pair(DirectBridgeTransport(origin, null), expected, code, device)
    val verified = verify(DirectBridgeTransport(origin, paired.token), paired)
    val computer = paired.copy(info = StewardComputers.info(verified))
    val mDns = if (StewardComputers.loopback(origin)) {
      val urls = computer.info.optJSONArray("lanUrls") ?: JSONArray()
      (0 until urls.length()).asSequence().mapNotNull { StewardComputers.localOrigin(urls.optString(it)) }
        .filter { it.host.endsWith(".local") }.distinct().take(4).firstOrNull { url ->
          runCatching { verify(DirectBridgeTransport(url, computer.token), computer) }.isSuccess
        }?.toString()?.removeSuffix("/")
    } else null
    val pairOrigin = origin.toString().removeSuffix("/")
    val saved = computer.copy(urls = listOfNotNull(mDns, pairOrigin).distinct())
    StewardComputers.saveLocal(context, saved, pairOrigin)
    disconnect(computer.id)
    changed()
    return metadata(saved, null)
  }

  private fun pair(transport: StewardTransport, expected: String, code: String, device: String): StewardComputers.Computer {
    if (!Regex("[0-9]{6}").matches(code) || !StewardSessionActivity.Ids.valid(expected, expected)) fail("INVALID_CODE")
    val body = JSONObject().put("code", code).put("deviceName", device.take(160)).toString()
    val result = JSONObject(transport.request("POST", "/api/pair/confirm", body, 8000, false))
    val info = StewardComputers.info(result.getJSONObject("computer"))
    if (info.optString("computerId") != expected) fail("WRONG_ENVIRONMENT")
    val token = result.optString("token").takeIf { it.isNotBlank() && it.length <= 1024 } ?: fail("PAIRING_FAILED")
    return StewardComputers.Computer(info, token, emptyList())
  }

  private fun verify(transport: StewardTransport, computer: StewardComputers.Computer): JSONObject {
    val (device, nonce, proof) = BridgeAuth.challenge(computer.token, computer.id)
    val info = JSONObject(transport.request("GET", "/api/info?device=$device&nonce=$nonce", null, 3000, false))
    if (info.optString("computerId") != computer.id || !BridgeAuth.matches(info.optString("proof"), proof)) fail("WRONG_ENVIRONMENT")
    return info
  }

  fun list(): JSONArray {
    runCatching { StewardComputers.migrateLegacy(context) }
    val account = runCatching(relay::account).getOrNull()
    val bindings = relayBindings(account)
    StewardComputers.publishRelay(context, account)
    val localById = StewardComputers.local(context).associateBy { it.id }
    val ids = (localById.keys + bindings.map { it.computer.id }).distinct()
    return JSONArray(ids.mapNotNull { id ->
      val local = localById[id]
      val links = bindings.filter { it.computer.id == id }
      (local ?: links.firstOrNull()?.computer)?.let { metadata(it, account?.takeIf { links.isNotEmpty() }) }
    })
  }

  private fun metadata(computer: StewardComputers.Computer, account: RelaySessionStore.Account?) =
    StewardComputers.info(computer.info).apply {
      remove("lanUrls")
      put("version", version(computer.id, account))
      put("relay", account != null)
    }

  private fun version(id: String, account: RelaySessionStore.Account?): String {
    val local = StewardComputers.local(context).firstOrNull { it.id == id }
    val links = account?.let { active -> StewardComputers.relay(context).filter { it.scope == active.scope && it.computer.id == id } }.orEmpty()
    if (local == null && links.isEmpty()) fail("NOT_PAIRED")
    val fingerprint = (listOfNotNull(local?.token) + links.map { it.machineId + ":" + it.computer.token }).joinToString("|")
    return BridgeAuth.version(fingerprint, account?.generation?.takeIf { links.isNotEmpty() })
  }

  private fun linkedAccount(id: String): RelaySessionStore.Account? =
    if (StewardComputers.relay(context).none { it.computer.id == id }) null else relay.account()

  private fun selected(id: String, expected: String): StewardTransport {
    val account = linkedAccount(id)
    if (version(id, account) != expected) fail("ERR_SESSION_REPLACED")
    selections[id]?.takeIf { it.version == expected && it.until > SystemClock.elapsedRealtime() }?.let { return it.transport }
    val local = StewardComputers.local(context).firstOrNull { it.id == id }
    val links = account?.let { active ->
      StewardComputers.relay(context).filter { it.scope == active.scope && it.computer.id == id }
    }.orEmpty()
    var problem: Exception = BridgeException("UNREACHABLE")
    fun tryPeer(transport: StewardTransport, computer: StewardComputers.Computer): StewardTransport? {
      return try { verify(transport, computer); transport }
      catch (e: Exception) { problem = e; null }
    }
    for (candidate in orderedCandidates(local, links)) {
      val transport = when (candidate) {
        is TransportCandidate.Direct -> tryPeer(DirectBridgeTransport(candidate.origin, local!!.token), local)
        is TransportCandidate.Relay -> try {
          val route = relay.route(account!!, machine(account, candidate.binding.machineId), "steward")
          tryPeer(RelayBridgeTransport(relay, route, candidate.binding.computer.token), candidate.binding.computer)
        } catch (e: Exception) { problem = e; null }
      }
      if (transport != null) return remember(id, expected, transport)
    }
    throw problem
  }

  private fun remember(id: String, expected: String, transport: StewardTransport): StewardTransport {
    if (version(id, linkedAccount(id)) != expected) fail("ERR_SESSION_REPLACED")
    val previous = selections.put(id, Selected(transport, expected, SystemClock.elapsedRealtime() + 60_000))
    if (previous?.transport?.identity != transport.identity) {
      activeStreams[id]?.takeIf { it.origin != transport.identity }?.call?.cancel()
    }
    return transport
  }

  fun request(id: String, version: String, method: String, path: String, body: String?, timeout: Long): String {
    if (!methods.contains(method) || !businessPath.matches(path) || (body != null && body.length > 16_000_000)) fail("INVALID_REQUEST")
    val transport = selected(id, version)
    try {
      val json = transport.request(method, path, body, timeout)
      if (version(id, linkedAccount(id)) != version) fail("ERR_SESSION_REPLACED")
      return json
    } catch (failure: IOException) {
      // An operation can have reached the desktop. Only discard the path for the next call.
      selections.computeIfPresent(id) { _, current -> current.takeUnless { it.transport === transport } }
      throw failure
    }
  }

  fun events(id: String, expected: String, cursor: String?, run: StewardCall, open: () -> Unit, chunk: (String) -> Unit) {
    val transport = selected(id, expected)
    val stream = Stream(transport.identity, run)
    activeStreams.put(id, stream)?.call?.cancel()
    try { transport.events(cursor, run, open, chunk) }
    finally {
      activeStreams.remove(id, stream)
      selections.computeIfPresent(id) { _, entry -> entry.takeUnless { it.transport === transport } }
    }
  }

  private fun disconnect(id: String) {
    selections.remove(id)
    activeStreams.remove(id)?.call?.cancel()
  }

  /** Disconnect on this phone: the LAN pairing or Relay binding goes; unlinking from the account is [unlinkMachine]. */
  fun remove(id: String, expected: String) {
    val account = linkedAccount(id)
    val old = StewardComputers.local(context).map { it.id }.toSet() + relayBindings(account).map { it.computer.id }
    if (version(id, account) != expected) fail("ERR_SESSION_REPLACED")
    val removed = StewardComputers.removeComputer(context, id, account?.scope)
    StewardComputers.publishRelay(context, relay.publishedAccount())
    disconnect(id)
    synchronized(media) { media.values.removeAll { it.id == id } }
    for (machineId in removed) RelayPreviewProvider.clear(context, machineId)
    StewardIsland.dispatch {
      StewardNotifications.cancelRemoved(context, setOf(id), old)
      StewardIsland.removeComputers(context, setOf(id))
    }
    changed()
  }

  fun approvalVersion(id: String): String? {
    // This may be called while rendering a notification on its worker. Never trust an Intent's
    // ID by itself on cold start; compare it with native storage and the signed account gateway.
    return runCatching { version(id, linkedAccount(id)) }.getOrNull()
  }

  fun approveOnce(id: String, expected: String, sessionId: String, approvalId: String) {
    val body = JSONObject().put("approvalId", approvalId).put("decision", "allow_once").toString()
    request(id, expected, "POST", "/api/sessions/$sessionId/approve", body, 5000)
  }

  fun mediaUri(id: String, expected: String, path: String): String {
    if (!mediaPath.matches(path)) fail("INVALID_MEDIA")
    val handle = UUID.randomUUID().toString()
    synchronized(media) {
      val now = SystemClock.elapsedRealtime()
      media.values.removeAll { it.until < now }
      while (media.size >= 1024) media.remove(media.keys.first())
      media[handle] = Media(id, path, expected, now + 15 * 60_000)
    }
    return "content://${StewardMediaProvider.AUTHORITY}/$handle"
  }

  fun readMedia(handle: String, output: OutputStream) {
    val item = synchronized(media) { media[handle] }?.takeIf { it.until > SystemClock.elapsedRealtime() }
      ?: fail("INVALID_MEDIA")
    selected(item.id, item.version).media(item.path, output)
  }

  fun relayStatus(): JSONObject {
    val status = relay.status()
    return JSONObject().put("signedIn", status.optBoolean("signedIn"))
  }

  fun relayMachines(): JSONObject = listMachines(relay.requireAccount())

  private fun listMachines(account: RelaySessionStore.Account): JSONObject {
    val response = relay.control("machines", account = account)
    val rows = StewardComputers.objects(response.optJSONArray("machines") ?: JSONArray())
    val inactive = rows.filter { it.optString("status") != "active" }.map { it.getString("id") }.toSet()
    val removed = StewardComputers.relay(context).filter { link ->
      link.scope == account.scope && (link.machineId in inactive || rows.none { it.optString("id") == link.machineId })
    }
    for (link in removed) removeLink(account, link.machineId)
    machines = Machines(account, rows, SystemClock.elapsedRealtime() + 15_000)
    val bindings = StewardComputers.relay(context).filter { it.scope == account.scope }.associateBy { it.machineId }
    val projected = rows.map { source ->
      val row = JSONObject(source.toString())
      val id = row.optString("id")
      bindings[id]?.let { row.put("computerId", it.computer.id) }
      val targets = StewardComputers.objects(row.optJSONArray("targets") ?: JSONArray())
      row.put("preview", targets.any { it.optString("name") == "preview" })
      row.remove("targets")
      row.remove("tunnelOrigin")
      row
    }
    return response.put("machines", JSONArray(projected))
  }

  private fun machine(account: RelaySessionStore.Account, id: String): JSONObject {
    val cached = machines?.takeIf { it.account == account && it.until > SystemClock.elapsedRealtime() }?.rows
    val rows = cached ?: StewardComputers.objects(relay.control("machines", account = account).getJSONArray("machines"))
      .also { machines = Machines(account, it, SystemClock.elapsedRealtime() + 15_000) }
    return rows.firstOrNull { it.optString("id") == id } ?: fail("MACHINE_NOT_FOUND")
  }

  fun inspect(raw: String): JSONObject {
    val code = RelayPairCode.normalize(raw) ?: fail("ERR_INVALID_REQUEST")
    val account = relay.requireAccount()
    val result = relay.control("pairing/inspect", JSONObject().put("code", code), account)
    if (result.optString("userCode") != code || result.optString("keyThumbprint").isBlank()) fail("INVALID_RELAY_RESPONSE")
    val handle = UUID.randomUUID().toString()
    synchronized(pendingPair) {
      val now = SystemClock.elapsedRealtime()
      pendingPair.values.removeAll { it.until <= now }
      while (pendingPair.size >= 16) pendingPair.remove(pendingPair.keys.first())
      pendingPair[handle] = PairInspection(code, account, now + 120_000)
    }
    return result.put("inspection", handle)
  }

  fun decide(handle: String, approve: Boolean): JSONObject {
    val inspected = synchronized(pendingPair) { pendingPair.remove(handle) }
      ?.takeIf { it.until > SystemClock.elapsedRealtime() } ?: fail("PAIRING_NOT_FOUND")
    val op = if (approve) "pairing/approve" else "pairing/deny"
    val reply = relay.control(op, JSONObject().put("code", inspected.code), inspected.account)
    machines = null
    changed()
    return JSONObject().put("approved", approve).put("status", reply.optString("status"))
  }

  fun bindRelay(machineId: String, code: String?, device: String, attempt: RelayBindAttempt): JSONObject {
    attempt.check()
    val account = relay.requireAccount()
    val route = relay.route(account, machine(account, machineId), "steward")
    val unpaired = RelayBridgeTransport(relay, route, null)
    val info = JSONObject(unpaired.request("GET", "/api/info", null, 4000, false))
    val id = info.optString("computerId")
    if (!StewardSessionActivity.Ids.valid(id, id)) fail("WRONG_ENVIRONMENT")
    val local = StewardComputers.local(context).firstOrNull { it.id == id }
      ?: StewardComputers.relay(context).firstOrNull { it.scope == account.scope && it.computer.id == id }?.computer
    val verified = local?.takeIf {
      try { verify(RelayBridgeTransport(relay, route, it.token), it); true }
      catch (e: BridgeException) { if (e.code != "WRONG_ENVIRONMENT") throw e; false }
    }
    val computer = verified ?: confirmOpenPairing(info, code) { pin ->
      attempt.check()
      pair(unpaired, id, pin, device)
    }.also { verify(RelayBridgeTransport(relay, route, it.token), it) }
    if (relay.account() != account) fail("ERR_SESSION_REPLACED")
    attempt.commit {
      if (relay.publishedAccount() != account) fail("ERR_SESSION_REPLACED")
      StewardComputers.saveRelay(context, StewardComputers.Binding(computer, account.scope, machineId))
      selections.remove(computer.id)
      StewardComputers.publishRelay(context, account)
    }
    changed()
    return metadata(computer, account)
  }

  fun renameMachine(machineId: String, displayName: String): JSONObject {
    val result = relay.control("machines/update", JSONObject().put("machineId", machineId).put("displayName", displayName), relay.requireAccount())
    machines = null
    changed()
    return JSONObject().put("displayName", result.optJSONObject("machine")?.optString("displayName"))
  }

  fun unlinkMachine(machineId: String): JSONObject {
    val account = relay.requireAccount()
    val result = relay.control("machines/revoke", JSONObject().put("machineId", machineId), account)
    if (result.optBoolean("revoked")) removeLink(account, machineId)
    return result
  }

  private fun removeLink(account: RelaySessionStore.Account, machineId: String) {
    relay.revoke(machineId)
    val links = StewardComputers.relay(context).filter { it.scope == account.scope }
    StewardComputers.removeRelay(context, account.scope, machineId)
    StewardComputers.publishRelay(context, account)
    val ids = links.filter { it.machineId == machineId }.map { it.computer.id }.toSet()
    for (id in ids) disconnect(id)
    synchronized(media) { media.values.removeAll { it.id in ids } }
    machines = null
    RelayPreviewProvider.clear(context, machineId)
    StewardIsland.dispatch { StewardNotifications.cancelRemoved(context, ids, links.map { it.computer.id }.toSet()) }
    changed()
  }

  fun preview(machineId: String): RelaySessionStore.Route {
    val account = relay.requireAccount()
    if (StewardComputers.relay(context).none { it.scope == account.scope && it.machineId == machineId }) fail("NOT_PAIRED")
    return relay.route(account, machine(account, machineId), "preview")
  }

  internal sealed interface TransportCandidate {
    data class Direct(val origin: HttpUrl) : TransportCandidate
    data class Relay(val binding: StewardComputers.Binding) : TransportCandidate
  }

  companion object {
    internal fun orderedCandidates(
      local: StewardComputers.Computer?,
      links: List<StewardComputers.Binding>,
    ): List<TransportCandidate> {
      val origins = local?.urls.orEmpty().mapNotNull(StewardComputers::localOrigin)
      val (loopback, lan) = origins.partition(StewardComputers::loopback)
      return loopback.map(TransportCandidate::Direct) +
        links.map(TransportCandidate::Relay) +
        lan.map(TransportCandidate::Direct)
    }
    internal fun <T> confirmOpenPairing(info: JSONObject, code: String?, confirm: (String) -> T): T {
      val pin = code ?: fail("STEWARD_PAIR_REQUIRED")
      val active = info.opt("pairingActive") as? Boolean
      if (active == false) fail("PAIRING_INACTIVE")
      try { return confirm(pin) }
      catch (e: BridgeException) {
        // A bridge without the flag can accept a valid code. Its generic 401 cannot establish a mismatch.
        if (active == null && e.source == "steward" && e.status == 401 && e.code in setOf("UNAUTHORIZED", "HTTP_401")) {
          fail("PAIRING_INACTIVE")
        }
        throw e
      }
    }

    private val methods = setOf("GET", "POST", "PATCH", "DELETE")
    private const val idPattern = "(?:[a-zA-Z0-9._:@-]|%3[Aa]|%40){1,160}"
    private val businessPath = Regex("/api/(?:projects|sessions(?:/$idPattern(?:/(?:message|approve|answer|stop|approval-grants))?)?)")
    private val mediaPath = Regex("/api/sessions/$idPattern/images/[a-f0-9]{24}")
    @Volatile private var instance: StewardBridge? = null
    fun get(context: Context) = instance ?: synchronized(this) {
      instance ?: StewardBridge(context.applicationContext).also { instance = it }
    }
    private fun fail(code: String): Nothing = throw BridgeException(code)
  }
}

/** The screen owns this attempt. Cancellation and the local binding commit have a single order. */
internal class RelayBindAttempt {
  private var cancelled = false
  @Synchronized fun cancel() { cancelled = true }
  @Synchronized fun check() { if (cancelled) throw StewardBridge.BridgeException("BIND_CANCELLED") }
  @Synchronized fun commit(save: () -> Unit) { check(); save() }
}
