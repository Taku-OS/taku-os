package org.agentos.lab

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import org.json.JSONObject

internal object PhoneAppLaunch {
    private const val BROWSER_PROBE_HOST = "taku-browser-check.invalid"

    @JvmStatic
    @Throws(Exception::class)
    fun open(screen: PhoneExecutionScreens.Screen, packageName: String, component: String?): JSONObject =
        open(screen, packageName, component, null)

    /**
     * [resolved]: the caller's own requireLaunchableComponent result for this package and component,
     * so one launch (and its relaunch after a main-screen takeover) probes the catalog once rather
     * than two or three times, each an app_process helper of up to 8 s (code review).
     */
    @JvmStatic
    @Throws(Exception::class)
    fun open(screen: PhoneExecutionScreens.Screen, packageName: String, component: String?, resolved: JSONObject?): JSONObject {
        PhoneGestures.prepare(screen)
        PhoneGestures.requireIdle(screen.displayId)
        val app = resolved ?: if (component == null) PhoneAppCatalog.requireLaunchable(packageName)
            else PhoneAppCatalog.requireLaunchableComponent(packageName, component)
        if (app.getInt("userId") != screen.userId) throw IOException("ANDROID_USER_CHANGED")
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        WorkspacePolicy.requireAppAllowed(packageName)
        if (PhoneAppCatalog.currentUser() != screen.userId) throw IOException("ANDROID_USER_CHANGED")
        val here = PhoneTasks.DEVICE.list().any { it.displayId() == screen.displayId && it.packageName() == packageName }
        val command = arrayListOf("/system/bin/am", "start", "--user", screen.userId.toString(),
            "--display", screen.displayId.toString())
        if (!here) command.add("--activity-multiple-task")
        command.add("-n")
        command.add(app.getString("launchComponent"))
        val launched = TaskBroker.command(*command.toTypedArray())
        if (launched.contains("Error:") || launched.contains("Error type ")) throw IOException("APP_LAUNCH_FAILED")
        return PhoneNativeTools.text(launched)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun openUrl(screen: PhoneExecutionScreens.Screen, packageName: String, url: String): JSONObject {
        PhoneAppCatalog.packageName(packageName)
        if (screen.displayId <= 0) throw IOException("URL_REQUIRES_BACKGROUND_SCREEN")
        val address = validatedWebAddress(url)
        val scheme = URI(address).scheme
        PhoneGestures.prepare(screen)
        PhoneGestures.requireIdle(screen.displayId)
        val app = PhoneAppCatalog.requireLaunchable(packageName)
        if (app.getInt("userId") != screen.userId) throw IOException("ANDROID_USER_CHANGED")
        // An unrelated address distinguishes browsers from apps that only handle their own links.
        if (!resolvesWebLink(packageName, screen.userId, "$scheme://$BROWSER_PROBE_HOST/")) {
            throw IOException("APP_IS_NOT_A_BROWSER")
        }
        if (!resolvesWebLink(packageName, screen.userId, address)) throw IOException("BROWSER_CANNOT_OPEN_URL")
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        WorkspacePolicy.requireAppAllowed(packageName)
        if (PhoneAppCatalog.currentUser() != screen.userId) throw IOException("ANDROID_USER_CHANGED")
        PhoneGestures.requireLive(screen)
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val launched = try {
            TaskBroker.command("/system/bin/am", "start", "--user", screen.userId.toString(),
                "--display", screen.displayId.toString(), "-f", "0x18000000", *webIntent(packageName, address))
        } catch (_: IOException) {
            throw IOException("URL_LAUNCH_FAILED")
        }
        if (launched.lineSequence().map(String::trimStart).any {
            it.startsWith("Error") || it.startsWith("Exception") || it.startsWith("Security exception")
        }) throw IOException("URL_LAUNCH_FAILED")
        return PhoneNativeTools.text(screen.json().put("dispatched", true).put("pageVerified", false).toString())
    }

    @JvmStatic
    @Throws(IOException::class)
    fun validatedWebAddress(url: String): String {
        if (url.length > 4096) throw IOException("INVALID_WEB_URL")
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            throw IOException("INVALID_WEB_URL")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrEmpty() ||
            uri.rawUserInfo != null || uri.port > 65_535) throw IOException("INVALID_WEB_URL")
        return scheme + url.substring(url.indexOf(':'))
    }

    private fun resolvesWebLink(packageName: String, userId: Int, address: String): Boolean {
        val result = TaskBroker.command("/system/bin/cmd", "package", "resolve-activity", "--brief", "--user",
            userId.toString(), *webIntent(packageName, address))
        return result.lineSequence().map(String::trim).any {
            it.substringBefore('/') == packageName && it.substringAfter('/', "").matches(Regex("[A-Za-z0-9_.$]+"))
        }
    }

    private fun webIntent(packageName: String, address: String): Array<String> = arrayOf(
        "-a", "android.intent.action.VIEW", "-c", "android.intent.category.BROWSABLE", "-d", address, "-p", packageName)
}
