package org.agentos.agent.home.steward

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import java.net.URI
import java.util.Locale
import java.util.UUID

internal object RelayPairCode {
  fun normalize(raw: String): String? {
    if (raw.length > 32) return null
    val compact = raw.filterNot { it == '-' || it in " \t\r\n" }
    if (!Regex("[a-zA-Z0-9]{8}").matches(compact)) return null
    return compact.uppercase(Locale.ROOT).chunked(4).joinToString("-")
  }
  fun fromLink(raw: String?): String? {
    val uri = runCatching { URI(raw ?: return null) }.getOrNull() ?: return null
    if (uri.scheme != "taku-relay" || uri.rawAuthority != "pair" || uri.rawPath != "" ||
      uri.rawFragment != null || uri.rawQuery?.matches(Regex("code=[A-Za-z0-9%+-]{1,32}")) != true) return null
    return normalize(uri.query.removePrefix("code="))
  }
}

/** Minimal exported entry. Only the existing My projects screen may inspect or decide. */
class RelayPairActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (intent.action == Intent.ACTION_VIEW) RelayPairCode.fromLink(intent.dataString)?.let { code ->
      MyProjectsHome.stageRelayCode(this, code)
      startActivity(MyProjectsHome.openIntent(this))
    }
    finish()
  }
}

internal class RelayPairHandoff(private val context: Context) {
  private val prefs = context.getSharedPreferences("steward-pair-handoff", Context.MODE_PRIVATE)

  fun stage(code: String) {
    prefs.edit().putString("code", code).putString("id", UUID.randomUUID().toString())
      .putString("generation", RelaySessionStore.publishedGeneration(context))
      .putLong("created", SystemClock.elapsedRealtime()).commit()
  }

  fun pending(): Bundle? {
    val time = SystemClock.elapsedRealtime() - prefs.getLong("created", -1)
    val code = prefs.getString("code", null)
    val id = prefs.getString("id", null)
    val generation = prefs.getString("generation", null)
    val current = RelaySessionStore.publishedGeneration(context)
    val retired = generation != null && generation != current
    if (retired || time !in 0..180_000L || code == null || id == null) {
      if (id != null) clear(id)
      return null
    }
    // A link opened while signed out belongs to the account that first reviews it.
    if (generation == null && current != null) prefs.edit().putString("generation", current).apply()
    return Bundle().apply { putString("id", id); putString("code", code) }
  }

  fun clear(id: String) { if (prefs.getString("id", null) == id) prefs.edit().clear().commit() }
}
