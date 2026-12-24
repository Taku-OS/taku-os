package org.agentos.agent.home.feed

import org.agentos.agent.home.feed.CardRendererMessages.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.*
import org.agentos.agent.home.R
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Disposable renderer instance with fixture data and no capability dispatcher. */
internal object WebPreview {
  const val PACKAGE = "org.taku.cardrenderer"
  fun trusted(context: Context): Boolean {
    val cert = context.getString(R.string.card_renderer_signer)
    return cert.length == 64 && context.packageManager.hasSigningCertificate(PACKAGE,
      cert.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),PackageManager.CERT_INPUT_SHA256)
  }

  /** Only the cold blank view may be reused. Fixture realms never receive a real port. */
  fun warm(context: Context): AutoCloseable? {
    if (!trusted(context)) return null
    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName,binder: IBinder) {
        val request = Message.obtain().apply {
          what = WARM
          replyTo = Messenger(Handler(Looper.getMainLooper()))
        }
        runCatching { Messenger(binder).send(request) }
      }
      override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    val intent = Intent().setClassName(PACKAGE,"$PACKAGE.CardService")
    return if (context.bindService(intent,connection,Context.BIND_AUTO_CREATE))
      AutoCloseable { context.unbindService(connection) } else null
  }

  fun review(context: Context, document: JSONObject, action: JSONObject? = null): JSONObject {
    if (Looper.myLooper() == Looper.getMainLooper()) throw FeedException("BUSY","请稍后重试")
    if (!trusted(context)) throw FeedException("UNAVAILABLE","无法验证渲染服务")
    val started = SystemClock.elapsedRealtime()
    val uid = context.packageManager.getApplicationInfo(PACKAGE,0).uid
    val result = CompletableFuture<JSONObject>()
    val sink = Messenger(Handler(Looper.getMainLooper()) { message ->
      if (message.sendingUid == uid && !result.isDone) {
        val body = runCatching { JSONObject(message.data.getString("json")!!) }.getOrNull()
        if (body?.optString("event") == (if (action == null) "review" else "actionResult")) result.complete(body)
        else result.completeExceptionally(IllegalStateException("Invalid document"))
      }
      true
    })
    val encoded = document.toString()
    val connection = object : ServiceConnection {
      @Volatile var connected = 0L
      @Volatile var channel: Messenger? = null
      override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        connected = SystemClock.elapsedRealtime()
        val messenger = Messenger(binder)
        channel = messenger
        val message = Message.obtain().apply {
          what = if (action == null) PREVIEW else LOCAL_ACTION
          if (action != null) data.putString("localAction",action.toString())
          replyTo = sink
          data.putString("json",encoded)
        }
        try { messenger.send(message) } catch (e: RemoteException) { result.completeExceptionally(e) }
      }
      override fun onServiceDisconnected(name: ComponentName) {
        result.completeExceptionally(IllegalStateException("Renderer stopped"))
      }
    }
    val intent = Intent().setClassName(PACKAGE,"$PACKAGE.CardService")
    if (!context.bindService(intent,connection,Context.BIND_AUTO_CREATE)) throw FeedException("UNAVAILABLE","无法启动预览")
    try {
      val report = result.get(4,TimeUnit.SECONDS)
      android.util.Log.i("TakuLiveCards","preview bindMs="+(connection.connected-started)+
        " renderMs="+(SystemClock.elapsedRealtime()-connection.connected)+" behaviorMs="+report.optDouble("behaviorMs",0.0))
      if (!report.getBoolean("ok")) throw FeedException(if (report.optBoolean("overflow")) "CARD_OVERFLOW" else "INVALID_CARD",report.getString("reason"),
        report.optString("expected"),report.optString("fragment"),report.optString("fault").ifEmpty { null })
      return report
    } catch (failure: FeedException) { throw failure }
    catch (_: Exception) { throw FeedException("INVALID_CARD","预览未通过，已保留之前的卡片",fault="preview") }
    finally {
      runCatching { connection.channel?.send(Message.obtain().apply { what = CLOSE; replyTo = sink }) }
      context.unbindService(connection)
    }
  }
}
