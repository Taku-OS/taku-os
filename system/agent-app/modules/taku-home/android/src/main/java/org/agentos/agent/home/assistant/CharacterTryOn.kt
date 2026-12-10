package org.agentos.agent.home.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.island.SystemIslandBridge
import org.taku.cosplay.api.CosplayContract

/** Main-thread owner of the reference and confirmation for one system voice invocation. */
internal class CharacterTryOn(
  private val context: Context,
  private val scope: CoroutineScope,
  private val eligible: (String) -> Boolean,
  private val unlocked: () -> Boolean,
  private val publish: (CharacterTryOnState?) -> Unit,
  private val handedOff: () -> Unit,
) {
  private val client = CharacterTryOnClient(context)
  private var frame: Frame? = null
  private var attempt: Frame? = null
  private var state: CharacterTryOnState? = null
  private var expiry: Job? = null

  internal data class Reference(val id: String, val source: String, val expiresAtElapsedMs: Long)
  fun reference(): Reference? = frame?.takeIf(::current)?.let {
    Reference(it.gesture, it.source, CharacterTryOnPolicy.expiresAt(it.invoked, it.captured))
  }

  private class Frame(val gesture: String, val source: String, val invoked: Long, val captured: Long, val jpeg: ByteArray) {
    val requestId: String = UUID.randomUUID().toString().replace("-", "")
    fun erase() = jpeg.fill(0)
  }

  fun offer(gesture: String, source: String, invoked: Long, captured: Long, jpeg: ByteArray) {
    val now = SystemClock.elapsedRealtime()
    if (!eligible(gesture) || !unlocked() || CharacterTryOnPolicy.source(source) == null ||
        !CharacterTryOnPolicy.fresh(invoked, captured, now) || !CharacterTryOnPolicy.boundedJpeg(jpeg)) {
      android.util.Log.w("TakuCharacter", "offer rejected src=$source bytes=${jpeg.size} unlocked=${unlocked()} fresh=${CharacterTryOnPolicy.fresh(invoked, captured, now)}")
      jpeg.fill(0)
      return
    }
    android.util.Log.i("TakuCharacter", "offer accepted src=$source bytes=${jpeg.size}")
    clear()
    val reference = Frame(gesture, source, invoked, captured, jpeg)
    frame = reference
    expiry = scope.launch {
      delay(CharacterTryOnPolicy.expiresAt(invoked, captured) - SystemClock.elapsedRealtime())
      if (frame === reference) { frame = null; reference.erase() }
      if (attempt === reference) fail("The reference expired. Invoke Taku again from the video.")
    }
  }

  internal sealed class RequestResult {
    data class Confirming(val requestId: String, val sourcePackage: String, val label: String?) : RequestResult()
    data class Unavailable(val code: String, val message: String) : RequestResult()
  }

  /** Agent-triggered preview request: validates a fresh system-captured frame and opens user confirmation. */
  suspend fun request(label: String? = null): RequestResult {
    if (attempt != null) {
      return RequestResult.Unavailable("BUSY", "A character preview confirmation is already open on screen.")
    }
    val reference = frame ?: return RequestResult.Unavailable(
      "NO_FRESH_REFERENCE",
      "No fresh screen reference is available. Invoke Taku directly from the video or image you want to try.",
    )
    frame = null
    if (!current(reference)) {
      reference.erase(); expiry?.cancel(); expiry = null
      return RequestResult.Unavailable(
        "NO_FRESH_REFERENCE",
        "The screen reference expired. Invoke Taku again from the screen you want to try.",
      )
    }
    val cleanLabel = CharacterTryOnPolicy.sanitizeLabel(label)
    attempt = reference
    val useSystemIsland = withContext(Dispatchers.IO) {
      runCatching { SystemIslandBridge.isCharacterCardAvailable(context) }.getOrDefault(false)
    }
    if (attempt !== reference) return RequestResult.Unavailable("STALE_REQUEST", "The preview request was cancelled.")
    val checking = CharacterTryOnState(reference.requestId, CharacterTryOnPhase.Checking,
      label = cleanLabel, useSystemIsland = useSystemIsland)
    update(checking)
    val status = withContext(Dispatchers.IO) { client.status() }
    if (attempt !== reference) {
      return RequestResult.Unavailable("STALE_REQUEST", "The preview request was cancelled.")
    }
    if (!current(reference)) {
      clear()
      return RequestResult.Unavailable(
        "NO_FRESH_REFERENCE",
        "The screen reference expired. Invoke Taku again from the screen you want to try.",
      )
    }
    if (!status.ready) {
      fail(status.message)
      return RequestResult.Unavailable("CHARACTER_UNAVAILABLE", status.message)
    }
    update(checking.copy(phase = CharacterTryOnPhase.Confirming))
    return RequestResult.Confirming(reference.requestId, reference.source, cleanLabel)
  }

  fun confirm(requestId: String) {
    if (state?.requestId == requestId && state?.phase == CharacterTryOnPhase.Starting) return
    val reference = attempt
    if (reference == null || state?.requestId != requestId || state?.phase != CharacterTryOnPhase.Confirming)
      throw AssistantException("STALE_REQUEST", "There is no current character confirmation")
    if (!current(reference)) { fail("The reference expired. Invoke Taku again from the video."); return }
    update(state?.copy(phase = CharacterTryOnPhase.Starting))
    scope.launch {
      if (attempt !== reference) return@launch
      // Take a separate copy on the owner thread before cancellation can erase the reference.
      val bytes = reference.jpeg.copyOf()
      val prepared = try {
        withContext(Dispatchers.IO) { client.prepare(reference, bytes) }
      } catch (failure: Exception) {
        if (attempt === reference) fail((failure as? CharacterTryOnFailure)?.message ?: "Character preview could not open. Try again from the video.")
        return@launch
      } finally {
        bytes.fill(0)
      }
      if (attempt !== reference || !current(reference)) {
        if (attempt === reference) fail("The reference expired. Invoke Taku again from the video.")
        withContext(Dispatchers.IO) { client.cancel(prepared.ticket) }
        return@launch
      }
      try {
        if (!CharacterTryOnPolicy.ticketValid(prepared.ticket, prepared.expires, SystemClock.elapsedRealtime()))
          throw CharacterTryOnFailure("The preview request expired. Invoke Taku again from the video.")
        // Each ticket needs a fresh Activity instance, even if a previous preview task remains.
        context.startActivity(Intent().setComponent(ComponentName(CosplayContract.TRYON_PACKAGE, CosplayContract.ACTIVITY))
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
          .putExtra(CosplayContract.EXTRA_TICKET, prepared.ticket))
      } catch (_: RuntimeException) {
        fail("Character preview could not open. Try again from the video.")
        withContext(Dispatchers.IO) { client.cancel(prepared.ticket) }
        return@launch
      } catch (failure: CharacterTryOnFailure) {
        fail(failure.message.orEmpty())
        withContext(Dispatchers.IO) { client.cancel(prepared.ticket) }
        return@launch
      }
      // The transparent Activity now owns the capability; closing the input must not revoke it.
      clear()
      handedOff()
    }
  }

  fun cancel(requestId: String) {
    if (state?.requestId != requestId) throw AssistantException("STALE_REQUEST", "There is no current character confirmation")
    clear()
  }

  fun clear() {
    expiry?.cancel(); expiry = null
    frame?.erase(); frame = null
    attempt?.erase(); attempt = null
    update(null)
  }

  private fun current(reference: Frame): Boolean = eligible(reference.gesture) && unlocked() &&
    CharacterTryOnPolicy.fresh(reference.invoked, reference.captured, SystemClock.elapsedRealtime())

  private fun fail(message: String) {
    val failed = state?.copy(phase = CharacterTryOnPhase.Failed, message = message.take(256))
    clear()
    if (failed != null) update(failed)
  }

  private fun update(value: CharacterTryOnState?) { state = value; publish(value) }

  /** Fixed capability protocol. No free-form speech or credentials cross this boundary. */
  @Suppress("DEPRECATION") // Bundle.get is intentional: the wire contract requires exact field types.
  private class CharacterTryOnClient(private val context: Context) {
    data class Status(
      val ready: Boolean = false,
      val message: String = "Character preview is unavailable. Check TryOn settings and invoke Taku again.",
    )
    data class Prepared(val ticket: String, val expires: Long)
    private val uri = Uri.parse("content://${CosplayContract.AUTHORITY}")

    private fun requireIdentity() {
      val pm = context.packageManager
      val info = pm.getPackageInfo(CosplayContract.TRYON_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
      val signers = info.signingInfo?.apkContentsSigners
      if (signers == null || signers.size != 1) throw SecurityException("Unexpected TryOn signer")
      val hash = MessageDigest.getInstance("SHA-256").digest(signers.single().toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
      if (pm.checkSignatures("android", CosplayContract.TRYON_PACKAGE) != PackageManager.SIGNATURE_MATCH && hash != CosplayContract.TRYON_CERT_SHA256)
        throw SecurityException("Unexpected TryOn signer")
      val provider = pm.resolveContentProvider(CosplayContract.AUTHORITY, 0)
      if (provider?.packageName != CosplayContract.TRYON_PACKAGE || provider.applicationInfo.packageName != CosplayContract.TRYON_PACKAGE ||
          provider.applicationInfo.uid != info.applicationInfo?.uid) throw SecurityException("Unexpected TryOn provider")
    }

    fun status(): Status = try {
      requireIdentity()
      val reply = context.contentResolver.call(uri, CosplayContract.STATUS, null, null)
      val fields = setOf("schema", "ok", "enabled", "ready", "keyConfigured", "permissionsReady", "userMessage", "voiceOnly")
      if (reply?.keySet() != fields || reply.get("schema") != CosplayContract.SCHEMA || reply.get("ok") != true ||
          listOf("enabled", "ready", "keyConfigured", "permissionsReady", "voiceOnly").any { reply.get(it) !is Boolean } ||
          reply.get("userMessage") !is String) Status()
      else if (!reply.getBoolean("enabled"))
        Status(message = "Character preview is turned off. Enable it in TryOn settings and invoke Taku again.")
      else if (reply.getBoolean("voiceOnly"))
        Status(message = "Enable camera preview for TikTok requests in TryOn settings and invoke Taku again.")
      else Status(reply.getBoolean("ready"), reply.getString("userMessage").orEmpty().take(256))
    } catch (_: Exception) { Status() }

    fun prepare(reference: Frame, bytes: ByteArray): Prepared {
      requireIdentity()
      val payload = Bundle().apply {
        putString("schema", CosplayContract.SCHEMA); putByteArray("jpeg", bytes)
        putLong("capturedAtElapsedMs", reference.captured); putLong("invokedAtElapsedMs", reference.invoked)
        putString("command", CosplayContract.COMMAND); putString("sourcePackage", reference.source); putString("requestId", reference.requestId)
      }
      val reply = try { context.contentResolver.call(uri, CosplayContract.PREPARE, null, payload) }
      finally { payload.clear() }
      if (reply?.get("schema") != CosplayContract.SCHEMA || reply.get("ok") != true) {
        val message = (reply?.get("userMessage") as? String)?.takeIf { it.isNotBlank() && it.length <= 256 }
        throw CharacterTryOnFailure(message ?: "Character preview is unavailable. Check TryOn settings.")
      }
      if (reply.keySet() != setOf("schema", "ok", "ticket", "expiresAtElapsedMs", "userMessage") ||
          reply.get("ticket") !is String || reply.get("expiresAtElapsedMs") !is Long || reply.get("userMessage") !is String) {
        (reply.get("ticket") as? String)?.let(::cancel)
        throw CharacterTryOnFailure("Character preview returned an invalid request.")
      }
      val prepared = Prepared(reply.getString("ticket")!!, reply.getLong("expiresAtElapsedMs"))
      if (!CharacterTryOnPolicy.ticketValid(prepared.ticket, prepared.expires, SystemClock.elapsedRealtime())) {
        cancel(prepared.ticket)
        throw CharacterTryOnFailure("The preview request expired. Invoke Taku again from the video.")
      }
      return prepared
    }

    fun cancel(value: String) {
      if (!value.matches(Regex("[a-f0-9]{32}"))) return
      runCatching {
        requireIdentity()
        context.contentResolver.call(uri, CosplayContract.CANCEL, null, Bundle().apply {
          putString("schema", CosplayContract.SCHEMA); putString("ticket", value)
        })
      }
    }
  }
}

private class CharacterTryOnFailure(message: String) : Exception(message)

/** Worker-only bounded encoding; the system's borrowed screenshot is never recycled. */
internal object CharacterReferenceEncoder {
  fun encode(source: Bitmap): ByteArray {
    require(!source.isRecycled && source.width > 0 && source.height > 0 && source.width.toLong() * source.height <= 64_000_000)
    val scale = minOf(1.0, CosplayContract.MAX_IMAGE_EDGE.toDouble() / maxOf(source.width, source.height))
    var owned = Bitmap.createScaledBitmap(source, maxOf(1, (source.width * scale).toInt()), maxOf(1, (source.height * scale).toInt()), true)
      .let { scaled -> try { requireNotNull(scaled.copy(Bitmap.Config.ARGB_8888, false)) } finally { if (scaled !== source) scaled.recycle() } }
    try {
      repeat(8) {
        for (quality in intArrayOf(90, 80, 70, 60, 50)) {
          val output = WipingBytes()
          try {
            check(owned.compress(Bitmap.CompressFormat.JPEG, quality, output))
            val jpeg = output.toByteArray()
            if (CharacterTryOnPolicy.boundedJpeg(jpeg)) return jpeg
            jpeg.fill(0)
          } finally { output.close() }
        }
        val smaller = Bitmap.createScaledBitmap(owned, maxOf(1, (owned.width * .8).toInt()), maxOf(1, (owned.height * .8).toInt()), true)
        if (smaller === owned) error("Reference is too large")
        owned.recycle(); owned = smaller
      }
      error("Reference is too large")
    } finally { owned.recycle() }
  }

  private class WipingBytes : ByteArrayOutputStream() {
    override fun close() { buf.fill(0); reset() }
  }
}
