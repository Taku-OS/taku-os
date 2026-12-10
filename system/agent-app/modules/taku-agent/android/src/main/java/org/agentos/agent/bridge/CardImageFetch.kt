package org.agentos.agent.bridge

import android.content.Context
import android.provider.Settings

/**
 * Whether Taku may fetch a public entity's photo (a hotel, landmark, product) from that entity's
 * own page for a card (broker CardMedia, `fetch_card_image`). On by default. Stored per Android user
 * in `Settings.Secure` [KEY], the one value the GUI and Agents (`settings get|put secure
 * taku_card_image_fetch`) share: `0` is off, anything else (or nothing) is on.
 */
internal object CardImageFetch {
  const val KEY = "taku_card_image_fetch"

  fun read(context: Context): Boolean = Settings.Secure.getString(context.contentResolver, KEY) != "0"

  /** Saves [enabled]; `SETTINGS_WRITE_FAILED` when Android refuses the write. */
  fun write(context: Context, enabled: Boolean): Boolean {
    val saved = try {
      Settings.Secure.putString(context.contentResolver, KEY, if (enabled) "1" else "0")
    } catch (e: SecurityException) {
      false
    }
    if (!saved) throw IllegalStateException("SETTINGS_WRITE_FAILED")
    return read(context)
  }
}
