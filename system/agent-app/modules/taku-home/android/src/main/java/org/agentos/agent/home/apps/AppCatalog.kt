package org.agentos.agent.home.apps

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.caverock.androidsvg.SVG
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.Collator
import java.util.Locale

/** One launchable activity. [key] is the flattened component (`package/.Activity`). */
data class LaunchableApp(
  val key: String,
  val packageName: String,
  val label: String,
  /** Its icon is a glyph from [iconAsset], which is a shape without a color: whoever draws it gives it the ink of its ground. */
  val monochrome: Boolean,
  val system: Boolean,
  val category: Int,
  /** Local vector asset, or null when the package supplies its own icon. */
  val iconAsset: String? = null,
  /** Default core role used for grid ordering independently of the app icon. */
  val coreRole: String? = null,
  /**
   * [PackageIconVersions] counter for [packageName] when this entry was built. An
   * in-place update that only changes the icon leaves every other field equal, so
   * this is what makes the entry change, the apps flow emit and the icon reload.
   */
  val iconVersion: Int = 0,
)

/** Cache key for a rendered icon; the icon version keeps a pre-update bitmap from being reused. */
internal fun iconCacheKey(key: String, sizePx: Int, app: LaunchableApp?): String =
  "$key@$sizePx@${app?.iconAsset}@${app?.iconVersion ?: 0}"

/**
 * Per-package counter bumped from [LauncherApps.Callback] when a package changes or
 * (re)appears, so an icon-only update invalidates just that package's entry and
 * cached icons. Untouched packages keep their version, their entry stays equal and
 * their icons stay cached. Callbacks arrive on the main thread while [AppCatalog.refresh]
 * reads on IO, hence the synchronization.
 */
internal class PackageIconVersions {
  private val versions = HashMap<String, Int>()

  @Synchronized fun version(packageName: String): Int = versions[packageName] ?: 0

  /**
   * Copy of the counters as of now. [AppCatalog.refresh] takes this before listing
   * activities, so an update landing mid-refresh cannot pair the pre-update
   * [LauncherActivityInfo] with the new version and cache the old icon under it;
   * that update's own refresh then rebuilds the entry with the new version.
   */
  @Synchronized fun snapshot(): Map<String, Int> = HashMap(versions)

  @Synchronized fun bump(packageName: String) {
    versions[packageName] = (versions[packageName] ?: 0) + 1
  }

  @Synchronized fun bump(packageNames: Array<out String>) {
    for (packageName in packageNames) bump(packageName)
  }
}

/**
 * Installed launchable apps for the current user, from [LauncherApps] (the launcher API that
 * also reports package changes). Shared by the home pages and Agent access.
 */
class AppCatalog private constructor(private val context: Context) {
  private val launcher = context.getSystemService(LauncherApps::class.java)
  private val user: UserHandle = Process.myUserHandle()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _apps = MutableStateFlow<List<LaunchableApp>>(emptyList())
  val apps: StateFlow<List<LaunchableApp>> = _apps.asStateFlow()
  private val infos = HashMap<String, LauncherActivityInfo>()
  private val icons = LruCache<String, ImageBitmap>(160)
  private val iconVersions = PackageIconVersions()

  private val callback = object : LauncherApps.Callback() {
    override fun onPackageRemoved(packageName: String, user: UserHandle) = refresh()
    // Bump before refresh so the rebuilt entry carries the new version: an update or
    // reinstall that only changes the icon still emits and reloads that icon, while
    // every other package keeps its cached bitmap (no evictAll needed).
    override fun onPackageAdded(packageName: String, user: UserHandle) { iconVersions.bump(packageName); refresh() }
    override fun onPackageChanged(packageName: String, user: UserHandle) { iconVersions.bump(packageName); refresh() }
    override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) {
      iconVersions.bump(packageNames); refresh()
    }
    override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = refresh()
  }

  init {
    launcher.registerCallback(callback, Handler(Looper.getMainLooper()))
    refresh()
  }

  fun refresh() {
    scope.launch {
      try {
        val core = corePackages()
        // Snapshot before listing: see PackageIconVersions.snapshot.
        val versions = iconVersions.snapshot()
        val list = launcher.getActivityList(null, user)
          .filterNot { it.componentName.packageName == context.packageName && !it.componentName.className.endsWith(".MainActivity") }
        val collator = Collator.getInstance(Locale.getDefault())
        val apps = synchronized(infos) {
          infos.clear()
          list.map { info ->
            val key = info.componentName.flattenToShortString()
            infos[key] = info
            val appInfo = info.applicationInfo
            val system = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
            val pkg = info.componentName.packageName
            // Only the glyph apps are monochrome; every other app, system or not, keeps its icon.
            val role = core[pkg]?.takeIf { it in LauncherPresentation.coreRoles }
            val asset = LauncherPresentation.iconAsset(pkg, role)
            LaunchableApp(key, pkg, info.label.toString(), asset != null, system, appInfo.category, asset, role, versions[pkg] ?: 0)
          }
        }.sortedWith(compareBy(collator) { it.label })
        _apps.value = apps
      } catch (e: RuntimeException) {
        Log.e(TAG, "cannot list apps", e)
      }
    }
  }

  fun app(key: String): LaunchableApp? = _apps.value.firstOrNull { it.key == key }

  /** Icon at [sizePx]: the glyph for core apps, see [LaunchableApp.monochrome], else the full icon. Off the main thread. */
  fun icon(key: String, sizePx: Int): ImageBitmap? {
    val app = app(key)
    val cacheKey = iconCacheKey(key, sizePx, app)
    icons.get(cacheKey)?.let { return it }
    val info = synchronized(infos) { infos[key] } ?: return null
    return try {
      if (app?.iconAsset != null) {
        return renderAsset(app.iconAsset, sizePx).asImageBitmap().also { icons.put(cacheKey, it) }
      }
      val drawable = info.getIcon(context.resources.displayMetrics.densityDpi)
      render(drawable, sizePx).asImageBitmap().also { icons.put(cacheKey, it) }
    } catch (e: Exception) {
      Log.w(TAG, "icon failed for $key", e); null
    }
  }

  /** Preserve Figma's 48 dp viewport, including the centered 40 dp Message asset. */
  private fun renderAsset(name: String, size: Int): Bitmap {
    val svg = context.assets.open("launcher/$name.svg").use { SVG.getFromInputStream(it) }
    val sourceSize = svg.documentWidth
    val viewport = if (name in setOf("phone", "browser", "message", "camera")) 48f else 32f
    val scale = size / viewport
    val inset = (viewport - sourceSize) / 2f
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.save()
    canvas.scale(scale, scale)
    canvas.translate(inset, inset)
    svg.renderToCanvas(canvas)
    canvas.restore()
    return bitmap
  }

  /** Keep the platform's adaptive-layer scale, replacing only its mask with Home's rounded square. */
  private fun render(drawable: Drawable, size: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val d = drawable.mutate()
    if (d is AdaptiveIconDrawable) {
      // setBounds already applies Android's adaptive inset to each layer. Enlarging the
      // whole drawable again zooms the artwork twice and cuts off brand details. Draw the
      // layers at their platform bounds without the platform's circular mask; Compose
      // supplies our rounded rectangle, while the background continues to fill it.
      d.setBounds(0, 0, size, size)
      d.background?.draw(canvas)
      d.foreground?.draw(canvas)
    } else {
      // Legacy icons may not be square. Fit them uniformly instead of stretching them.
      val width = d.intrinsicWidth.takeIf { it > 0 } ?: size
      val height = d.intrinsicHeight.takeIf { it > 0 } ?: size
      val scale = size.toFloat() / maxOf(width, height)
      val fittedWidth = (width * scale).toInt().coerceAtLeast(1)
      val fittedHeight = (height * scale).toInt().coerceAtLeast(1)
      val left = (size - fittedWidth) / 2
      val top = (size - fittedHeight) / 2
      d.setBounds(left, top, left + fittedWidth, top + fittedHeight)
      d.draw(canvas)
    }
    return bitmap
  }


  /** Default handlers used for core grid placement and role-based glyphs. */
  private fun corePackages(): Map<String, String> {
    val pm = context.packageManager
    fun resolve(intent: Intent) = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    return listOf(
      "phone" to Intent(Intent.ACTION_DIAL),
      "message" to Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
      "camera" to Intent(MediaStore.ACTION_IMAGE_CAPTURE),
      "browser" to Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")),
      "settings" to Intent(Settings.ACTION_SETTINGS),
      "contacts" to Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS),
      "calendar" to Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR),
      "calculator" to Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALCULATOR),
      "gallery" to Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY),
      "files" to Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_FILES),
      "clock" to Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS),
    ).mapNotNull { (role, intent) -> resolve(intent)?.takeUnless { it == "android" }?.let { it to role } }.toMap()
  }

  fun launch(key: String, sourceBounds: android.graphics.Rect? = null): Boolean {
    val info = synchronized(infos) { infos[key] } ?: return false
    return try {
      launcher.startMainActivity(info.componentName, user, sourceBounds, null); true
    } catch (e: RuntimeException) {
      Log.w(TAG, "launch failed for $key", e); false
    }
  }

  fun openAppInfo(key: String) {
    val component = ComponentName.unflattenFromString(key) ?: return
    runCatching { launcher.startAppDetailsActivity(component, user, null, null) }
  }

  fun uninstall(packageName: String) {
    runCatching {
      context.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
  }

  /** Share through Android's chooser; never send to a recipient or share the APK ourselves. */
  fun share(key: String): org.json.JSONObject {
    val app = app(key) ?: throw org.agentos.agent.home.feed.FeedException("APP_NOT_FOUND", key)
    val fromPlay = runCatching { context.packageManager.getInstallSourceInfo(app.packageName).installingPackageName == "com.android.vending" }.getOrDefault(false)
    val details = if (fromPlay) "https://play.google.com/store/apps/details?id=${app.packageName}" else app.packageName
    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
      .putExtra(Intent.EXTRA_SUBJECT, app.label).putExtra(Intent.EXTRA_TEXT, "${app.label}\n$details")
    try {
      context.startActivity(Intent.createChooser(send, context.getString(org.agentos.agent.home.R.string.home_share_app)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: RuntimeException) { throw org.agentos.agent.home.feed.FeedException("NO_ACTIVITY", "no sharing activity is available") }
    return org.json.JSONObject().put("effect", "share-chooser-shown").put("key", key)
  }

  companion object {
    private const val TAG = "TakuHomeApps"
    @Volatile private var instance: AppCatalog? = null
    fun get(context: Context): AppCatalog = instance ?: synchronized(this) {
      instance ?: AppCatalog(context.applicationContext).also { instance = it }
    }
  }
}
