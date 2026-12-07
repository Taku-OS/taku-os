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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * JavaScript bridge for My projects (src/steward/native.ts): lock-screen cards for bridge events,
 * the Activity island while sessions run or wait,
 * the paired-environment mirror the Approve once action reads, the Home hop to the My projects page,
 * the session window ([StewardSessionActivity]), the Feed card height and a single-photo picker.
 */
class TakuStewardModule : Module() {
  private val context: Context
    get() = appContext.reactContext ?: throw Exceptions.ReactContextLost()
  private val decoder = Executors.newSingleThreadExecutor { Thread(it, "steward-image") }
  private val requests = AtomicInteger()

  override fun definition() = ModuleDefinition {
    Name("TakuSteward")

    Function("peerChallenge") { token: String, computerId: String -> BridgeAuth.challenge(token, computerId) }

    Function("requestAuthorization") { token: String, method: String, path: String, body: String ->
      BridgeAuth.authorization(token, method, path, body)
    }

    Function("setComputers") { json: String ->
      StewardComputers.save(context, json)
    }

    Function("notify") { json: String ->
      val event = StewardNotifications.Event.parse(JSONObject(json)) ?: return@Function false
      val app = context.applicationContext
      StewardIsland.dispatch { StewardNotifications.post(app, event) }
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
      val app = context.applicationContext
      StewardIsland.dispatch { StewardIsland.sync(app, json) }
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

    OnDestroy { decoder.shutdown() }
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
