package org.agentos.assistant

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.*
import android.content.res.Configuration
import android.database.ContentObserver
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.net.*
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.TimeZone

/** Read-only projections. All provider, operation and column names are fixed by Assistant. */
internal class DeviceSources(private val c: Context, private val name: String) : SourceAdapter {
    companion object {
        val providers = mapOf(
            "shortcut.result" to "Taku Shortcuts",
            "device.time" to "Android Clock", "device.display" to "Android Settings", "device.theme" to "Android Configuration",
            "device.audio" to "Android AudioManager", "device.battery" to "Android BatteryManager",
            "device.power" to "Android PowerManager", "device.network" to "Android ConnectivityManager",
            "device.storage" to "Android StatFs", "device.system" to "Android System",
            "location.current" to "Android LocationManager", "calendar.events" to "Taku Calendar",
            "weather.current" to "Open-Meteo", "media.nowPlaying" to "Android MediaSession",
            "music.library" to "Android MediaStore.Audio", "photos.recent" to "Android MediaStore.Images",
            "apps.installed" to "Android PackageManager", "notebook.entries" to "Taku Notebook",
            "memory.query" to "Taku Memory", "journal.segments" to "随记", "usage.apps" to "Android UsageStatsManager",
        )
    }

    override fun read(resource: JSONObject): JSONObject {
        val o = JSONObject()
        val now = System.currentTimeMillis()
        return when (name) {
            "device.time" -> {
                val local = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault())
                o.put("unixMs",now).put("zone",local.zone.id).put("date",local.toLocalDate().toString())
                    .put("time",local.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")))
                    .put("hourMinute",local.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")))
            }
            "device.display" -> o.put("brightness", Settings.System.getInt(c.contentResolver,Settings.System.SCREEN_BRIGHTNESS))
                .put("auto",Settings.System.getInt(c.contentResolver,Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                .put("fontScale",c.resources.configuration.fontScale.toDouble())
            "device.theme" -> o.put("dark",c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
            "device.audio" -> {
                val audio = c.getSystemService(AudioManager::class.java)
                for ((label,stream) in mapOf("media" to AudioManager.STREAM_MUSIC,"ring" to AudioManager.STREAM_RING,
                        "alarm" to AudioManager.STREAM_ALARM,"notification" to AudioManager.STREAM_NOTIFICATION)) {
                    o.put(label,JSONObject().put("current",audio.getStreamVolume(stream)).put("min",audio.getStreamMinVolume(stream))
                        .put("max",audio.getStreamMaxVolume(stream)))
                }
                o.put("ringerMode",audio.ringerMode)
                    .put("interruptionFilter",c.getSystemService(NotificationManager::class.java).currentInterruptionFilter)
            }
            "device.battery" -> {
                val i = c.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: error("NO_BATTERY")
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE,0)
                val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL,-1)
                require(scale > 0 && level >= 0)
                o.put("percent",100.0*level/scale).put("charging",c.getSystemService(BatteryManager::class.java).isCharging)
                if (i.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) o.put("celsius",i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,0)/10.0)
                o
            }
            "device.power" -> c.getSystemService(PowerManager::class.java).let {
                o.put("powerSave",it.isPowerSaveMode).put("thermalStatus",it.currentThermalStatus).put("interactive",it.isInteractive)
            }
            "device.network" -> {
                val cm = c.getSystemService(ConnectivityManager::class.java)
                val cap = cm.getNetworkCapabilities(cm.activeNetwork)
                o.put("connected",cap != null).put("validated",cap?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
                    .put("wifi",cap?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
                    .put("cellular",cap?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
                    .put("vpn",cap?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true).put("metered",cm.isActiveNetworkMetered)
            }
            "device.storage" -> StatFs(c.filesDir.path).let { o.put("availableBytes",it.availableBytes).put("totalBytes",it.totalBytes) }
            "device.system" -> {
                val info = ActivityManager.MemoryInfo()
                c.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
                val dm = c.resources.displayMetrics
                o.put("memoryBytes",info.totalMem).put("availableMemoryBytes",info.availMem).put("uptimeMs",SystemClock.elapsedRealtime())
                    .put("zone",TimeZone.getDefault().id).put("locale",c.resources.configuration.locales[0].toLanguageTag())
                    .put("widthPx",dm.widthPixels).put("heightPx",dm.heightPixels).put("densityDpi",dm.densityDpi)
                    .put("model",Build.MODEL).put("android",Build.VERSION.RELEASE)
            }
            "apps.installed" -> {
                val pm = c.packageManager
                o.put("apps",JSONArray(pm.getInstalledApplications(0).map { app ->
                    JSONObject().put("package",app.packageName).put("label",app.loadLabel(pm).toString().take(80))
                        .put("launchable",pm.getLaunchIntentForPackage(app.packageName) != null)
                }))
            }
            "media.nowPlaying" -> {
                val sessions = c.getSystemService(MediaSessionManager::class.java).getActiveSessions(null)
                o.put("sessions",JSONArray(sessions.map { controller ->
                    val meta = controller.metadata
                    JSONObject().put("package",controller.packageName).put("state",controller.playbackState?.state)
                        .put("title",meta?.getString(MediaMetadata.METADATA_KEY_TITLE))
                        .put("artist",meta?.getString(MediaMetadata.METADATA_KEY_ARTIST))
                }))
            }
            "music.library","photos.recent" -> {
                val photos = name == "photos.recent"
                val uri = if (photos) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                val args = Bundle().apply {
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS,arrayOf("date_added"))
                    putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION,ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                    putInt(ContentResolver.QUERY_ARG_LIMIT,20)
                }
                val items = JSONArray()
                c.contentResolver.query(uri,arrayOf("_id","_display_name","date_added"),args,null)?.use { cursor ->
                    while (items.length()<20 && cursor.moveToNext()) items.put(JSONObject()
                        .put("id",cursor.getLong(0)).put("name",cursor.getString(1)).put("addedAt",cursor.getLong(2)*1000L))
                } ?: error("NO_LIBRARY")
                o.put("items",items)
            }
            "location.current" -> {
                val manager = c.getSystemService(LocationManager::class.java)
                if (!manager.isLocationEnabled) error("LOCATION_DISABLED")
                val point = manager.getProviders(true).mapNotNull { provider ->
                    runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
                }.maxByOrNull { it.elapsedRealtimeNanos } ?: error("NO_LOCATION")
                o.put("latitude",point.latitude).put("longitude",point.longitude).put("observedAt",point.time)
                    .put("accuracyMeters",if (point.hasAccuracy()) point.accuracy.toDouble() else JSONObject.NULL)
                    .put("provider",point.provider)
            }
            "calendar.events" -> CalendarStore.call(c,"instances",JSONObject()
                .put("windowStart",now).put("windowEnd",now+86_400_000L).put("limit",12))
            "notebook.entries" -> providerRead("org.agentos.notebook","org.agentos.notebook","list",JSONObject().put("limit",10))
            "journal.segments" -> providerRead("org.agentos.audio","org.agentos.audio.open-access","recording/list",JSONObject().put("limit",10))
            "memory.query" -> {
                val record = SourceAdapters(c).resolve("memory").read(resource)
                o.put("title",record.optString("title")).put("text",record.optString("text")).put("updatedAt",record.opt("sourceUpdatedAt"))
            }
            "weather.current" -> {
                require(resource.getString("resourceId") != "device")
                PublicSourceAdapter(c,"weather").weatherData(resource)
            }
            "usage.apps" -> {
                val daily = org.agentos.lab.AppUsageProbe.today(c)
                if (!resource.has("package")) return daily
                val apps = daily.getJSONArray("apps")
                val selected = (0 until apps.length()).map { apps.getJSONObject(it) }
                    .singleOrNull { it.getString("package") == resource.getString("package") }
                    ?: error("NO_OBSERVED_SESSION")
                val ms = selected.getLong("foregroundMs")
                daily.put("apps",JSONArray().put(selected)).put("foregroundMs",ms)
                    .put("foregroundMinutes",ms / 60_000.0)
            }
            "shortcut.result" -> ShortcutObservation.read(resource) { method, input ->
                ShortcutCommands.call(c,method,input.toString(),android.os.Process.myUid())
            }
            else -> throw IOException("SOURCE_UNAVAILABLE")
        }
    }

    private fun providerRead(pkg: String, authority: String, method: String, args: JSONObject): JSONObject {
        val provider = c.packageManager.resolveContentProvider(authority,0)
        require(provider?.packageName == pkg && c.packageManager.checkSignatures(c.packageName,pkg) == android.content.pm.PackageManager.SIGNATURE_MATCH)
        val reply = c.contentResolver.call(Uri.parse("content://$authority"),method,args.toString(),null)
        val envelope = JSONObject(reply?.getString("result") ?: error("SOURCE_UNAVAILABLE"))
        require(envelope.optBoolean("ok"))
        return envelope.getJSONObject("result")
    }

    override fun watch(resource: JSONObject, invalidated: Runnable): AutoCloseable {
        if (name == "memory.query") return SourceAdapters(c).resolve("memory").watch(resource,invalidated)
        val handler = Handler(Looper.getMainLooper())
        val period = when (name) {
            "device.time" -> 1_000L
            "weather.current" -> 600_000L
            "device.audio","media.nowPlaying" -> 3_000L
            "device.system","device.network","device.power","device.theme" -> 10_000L
            else -> 60_000L
        }
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        val refresh = object : Runnable {
            override fun run() {
                invalidated.run()
                if (!closed.get()) handler.postDelayed(this,period)
            }
        }
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) { invalidated.run() }
        }
        if (name == "device.display") {
            for (key in listOf(Settings.System.SCREEN_BRIGHTNESS,Settings.System.SCREEN_BRIGHTNESS_MODE))
                c.contentResolver.registerContentObserver(Settings.System.getUriFor(key),false,observer)
        }
        handler.postDelayed(refresh,period)
        return AutoCloseable {
            closed.set(true)
            handler.removeCallbacks(refresh)
            if (name == "device.display") c.contentResolver.unregisterContentObserver(observer)
        }
    }
}
