package org.agentos.agent.home.steward

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * JavaScript bridge for My projects (src/steward/native.ts): lock-screen cards for bridge events,
 * the Activity island while sessions run or wait,
 * the native pairing and transport used by Approve once, the Home hop to the My projects page,
 * the session window ([StewardSessionActivity]), the Feed card height and a single-photo picker.
 */
class TakuStewardModule : Module() {
  private val context: Context
    get() = appContext.reactContext ?: throw Exceptions.ReactContextLost()
  private val decoder = Executors.newSingleThreadExecutor { Thread(it, "steward-image") }
  private val requests = AtomicInteger()
  private val binds = ConcurrentHashMap<String, RelayBindAttempt>()
  @Volatile private var background = false
  private fun cancelBinds() { binds.values.forEach(RelayBindAttempt::cancel) }
  private val streamWorkers = Executors.newFixedThreadPool(12) { Thread(it, "steward-events") }
  private val streams = ConcurrentHashMap<String, StewardCall>()
  private var changeListener: AutoCloseable? = null
  private val bridge get() = StewardBridge.get(context)
  private val handoff get() = RelayPairHandoff(context)


  override fun definition() = ModuleDefinition {
    Name("TakuSteward")

    Events("stewardChanged", "stewardStream")
    OnStartObserving("stewardChanged") {
      changeListener = bridge.listen { accountChanged ->
        sendEvent("stewardChanged", mapOf("accountChanged" to accountChanged))
      }
    }
    OnStopObserving("stewardChanged") {
      changeListener?.close()
      changeListener = null
    }

    AsyncFunction("pairedComputers") { reply { bridge.list() } }

    AsyncFunction("discoverComputer") { base: String, timeout: Int ->
      reply { bridge.discover(base, timeout.toLong()) }
    }

    AsyncFunction("pairComputer") { base: String, expected: String, code: String, device: String ->
      reply { bridge.pairDirect(base, expected, code, device) }
    }

    AsyncFunction("removeComputer") { id: String, version: String -> reply { bridge.remove(id, version); JSONObject() } }

    AsyncFunction("bridgeRequest") { id: String, version: String, method: String, path: String, body: String?, timeout: Int ->
      reply { JSONObject(bridge.request(id, version, method, path, body, timeout.toLong())) }
    }

    Function("mediaUri") { id: String, version: String, path: String ->
      runCatching { bridge.mediaUri(id, version, path) }.getOrNull()
    }

    Function("openBridgeStream") { key: String, id: String, version: String, cursor: String? ->
      val run = StewardCall()
      val current = bridge
      if (streams.size >= 12 || streams.putIfAbsent(key, run) != null) return@Function false
      fun event(type: String, extra: Map<String, Any> = emptyMap()) {
        if (streams[key] == run) sendEvent("stewardStream", mapOf("key" to key, "kind" to type) + extra)
      }
      streamWorkers.execute {
        var status = 0
        try {
          current.events(id, version, cursor, run, { event("open") }, { event("chunk", mapOf("chunk" to it)) })
        } catch (failure: StewardBridge.BridgeException) {
          status = failure.status
        } catch (_: IOException) { /* the runtime reconnects from its last cursor */ }
        finally {
          event("close", mapOf("status" to status))
          streams.remove(key, run)
        }
      }
      true
    }
    Function("closeBridgeStream") { key: String -> streams.remove(key)?.cancel(); Unit }

    Function("submitRelayLink") { link: String ->
      val code = RelayPairCode.fromLink(link) ?: return@Function false
      MyProjectsHome.stageRelayCode(context, code)
      true
    }
    Function("pendingRelayPair") { handoff.pending() }
    Function("clearRelayPair") { id: String -> handoff.clear(id) }
    AsyncFunction("relayStatus") { reply { bridge.relayStatus() } }
    AsyncFunction("relayMachines") { reply { bridge.relayMachines() } }
    AsyncFunction("inspectRelayCode") { code: String -> reply { bridge.inspect(code) } }
    AsyncFunction("decideRelayCode") { inspection: String, approve: Boolean -> reply { bridge.decide(inspection, approve) } }
    Function("beginRelayBind") {
      val handle = java.util.UUID.randomUUID().toString()
      val attempt = RelayBindAttempt()
      binds[handle] = attempt
      if (background) attempt.cancel()
      handle
    }
    Function("cancelRelayBind") { handle: String -> binds.remove(handle)?.cancel(); Unit }
    AsyncFunction("bindRelayMachine") { id: String, code: String?, device: String, handle: String ->
      reply {
        val attempt = binds[handle] ?: throw StewardBridge.BridgeException("BIND_CANCELLED")
        try { bridge.bindRelay(id, code, device, attempt) } finally { binds.remove(handle, attempt) }
      }
    }
    OnActivityEntersBackground { background = true; cancelBinds() }
    OnActivityEntersForeground { background = false }
    AsyncFunction("renameRelayMachine") { id: String, name: String -> reply { bridge.renameMachine(id, name) } }
    AsyncFunction("unlinkRelayMachine") { id: String -> reply { bridge.unlinkMachine(id) } }
    AsyncFunction("openRelayPreview") { id: String ->
      reply { RelayPreviewProvider.launch(context, id, "/"); JSONObject() }
    }
    Function("openRelayAccount") {
      val activity = appContext.currentActivity
      val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("taku-agent:///system-ai?section=account"))
        .setClassName(context.packageName, "${context.packageName}.MainActivity")
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
      (activity ?: context).startActivity(intent)
    }

    Function("notify") { json: String ->
      val value = JSONObject(json)
      val event = StewardNotifications.Event.parse(value) ?: return@Function false
      val version = value.optString("pairingVersion")
      val app = context.applicationContext
      StewardIsland.dispatch {
        if (StewardBridge.get(app).approvalVersion(event.computerId) == version) {
          StewardNotifications.post(app, event)
        }
      }
    }

    Function("cancelSession") { computerId: String, sessionId: String ->
      val app = context.applicationContext
      StewardIsland.dispatch { StewardNotifications.cancel(app, computerId, sessionId) }
    }

    Function("resolveSessionRequest") { computerId: String, sessionId: String, requestId: String ->
      val app = context.applicationContext
      StewardIsland.dispatch {
        StewardNotifications.cancel(app, computerId, sessionId)
        StewardIsland.resolve(app, computerId, sessionId, requestId)
      }
    }

    /** Sessions that need attention on the Activity island ([StewardIsland]). */
    Function("syncIsland") { json: String ->
      val current = bridge
      StewardIsland.dispatch { current.syncIsland(json) }
    }

    Function("openMyProjects") {
      val activity = appContext.currentActivity
      val intent = MyProjectsHome.openIntent(activity ?: context)
      (activity ?: context).startActivity(intent)
    }

    Function("openSession") { computerId: String, sessionId: String, openDiff: Boolean ->
      if (!StewardSessionActivity.Ids.valid(computerId, sessionId)) return@Function false
      val activity = appContext.currentActivity
      (activity ?: context).startActivity(StewardSessionActivity.intent(activity ?: context, computerId, sessionId, openDiff, fromActivity = activity != null))
      true
    }

    /** Leaves the session window (its back button); elsewhere it does nothing. */
    Function("closeSession") {
      val activity = appContext.currentActivity as? StewardSessionActivity ?: return@Function false
      activity.runOnUiThread { activity.finish() }
      true
    }

    Function("reportFeedCardHeight") { heightDp: Double ->
      MyProjectsHome.reportCardHeight(heightDp.toFloat())
    }

    Function("notificationsAllowed") {
      val manager = context.getSystemService(NotificationManager::class.java)
      manager?.areNotificationsEnabled() == true &&
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }

    AsyncFunction("requestNotifications") { promise: Promise ->
      val granted = { context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED }
      val permissions = appContext.permissions
      if (Build.VERSION.SDK_INT < 33 || granted() || permissions == null) {
        promise.resolve(Build.VERSION.SDK_INT < 33 || granted())
        return@AsyncFunction
      }
      permissions.askForPermissions({ promise.resolve(granted()) }, Manifest.permission.POST_NOTIFICATIONS)
    }

    Function("deviceName") {
      Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    /** One photo through the system photo picker (no storage permission), as a downscaled JPEG. */
    AsyncFunction("pickImage") { promise: Promise ->
      val activity = appContext.currentActivity as? ComponentActivity
      if (activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
        promise.reject("PICKER_UNAVAILABLE", "Photos can be added while Taku Agent is open", null)
        return@AsyncFunction
      }
      activity.runOnUiThread {
        val key = "taku-steward-photo-${requests.incrementAndGet()}"
        var launcher: androidx.activity.result.ActivityResultLauncher<PickVisualMediaRequest>? = null
        launcher = activity.activityResultRegistry.register(key, ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
          launcher?.unregister()
          if (uri == null) {
            promise.resolve(null)
            return@register
          }
          decoder.execute {
            try {
              promise.resolve(encode(activity.applicationContext, uri))
            } catch (e: Exception) {
              promise.reject("IMAGE_UNREADABLE", "The photo couldn’t be read", e)
            }
          }
        }
        try {
          launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (e: Exception) {
          launcher.unregister()
          promise.reject("PICKER_UNAVAILABLE", "The photo picker isn’t available", e)
        }
      }
    }

    OnDestroy {
      cancelBinds()
      binds.clear()
      changeListener?.close()
      streams.values.forEach(StewardCall::cancel)
      streams.clear()
      streamWorkers.shutdownNow()
      decoder.shutdown()
    }
  }

  private fun reply(work: () -> Any): String = try {
    JSONObject().put("result", work()).toString()
  } catch (error: Exception) {
    val failure = when (error) {
      is StewardBridge.BridgeException -> error
      is InterruptedIOException -> StewardBridge.BridgeException("TIMEOUT")
      is IOException -> StewardBridge.BridgeException("UNREACHABLE")
      else -> StewardBridge.BridgeException("INVALID_RESPONSE")
    }
    JSONObject().put("error", failure.code).put("status", failure.status)
      .put("source", failure.source).put("message", failure.publicMessage).put("details", failure.details).toString()
  }

  @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
  private fun encode(context: Context, uri: Uri): String {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
      val longest = maxOf(info.size.width, info.size.height)
      if (longest > MAX_EDGE) {
        val scale = MAX_EDGE.toFloat() / longest
        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
      }
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    val bytes = ByteArrayOutputStream().use { out ->
      bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
      out.toByteArray()
    }
    val result = JSONObject().put("mime", "image/jpeg").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
      .put("width", bitmap.width).put("height", bitmap.height)
    bitmap.recycle()
    return result.toString()
  }

  private companion object {
    const val MAX_EDGE = 1600
  }
}
