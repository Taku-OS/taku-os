package org.agentos.agent.home.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.TakuColors
import org.agentos.agent.home.design.TakuTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What color the icons of the home pages are drawn in, light and dark. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppIconsTest {
  private fun contrast(one: Color, other: Color): Float {
    val (dark, light) = listOf(one.luminance(), other.luminance()).sorted()
    return (light + 0.05f) / (dark + 0.05f)
  }

  /** The middle of an icon of one [paint], on [ground]. */
  private fun drawn(paint: Int, glyph: Boolean, dark: Boolean, ink: (TakuColors) -> Color, ground: (TakuColors) -> Color): Color {
    val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    val art = AppIconArt(Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(paint) }.asImageBitmap(), glyph)
    activity.get().setContent {
      TakuTheme(dark = dark) {
        Box(Modifier.fillMaxSize().background(ground(TakuTheme.colors))) { AppIconImage(art, ink(TakuTheme.colors), Modifier.fillMaxSize()) }
      }
    }
    shadowOf(Looper.getMainLooper()).idle()
    val view: View = activity.get().window.decorView
    val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(shot))
    activity.pause().stop().destroy()
    return Color(shot.getPixel(shot.width / 2, shot.height / 2))
  }

  @Test fun aGlyphIsReadOnItsPlateInLightAndDark() {
    for ((dark, page) in listOf(false to TakuColors.light.canvas, true to Backdrop.NIGHT_FLOOR)) {
      val plate = { colors: TakuColors -> colors.surfaceGlass.compositeOver(page) }
      val glyph = drawn(android.graphics.Color.BLACK, glyph = true, dark = dark, ink = { it.icon }, ground = plate)
      val colors = if (dark) TakuColors.dark else TakuColors.light
      assertEquals(colors.icon, glyph)
      assertTrue("dark $dark: ${contrast(glyph, plate(colors))}", contrast(glyph, plate(colors)) >= 7f)
    }
  }

  @Test fun aGlyphInAFolderIsReadOnItsWhitePlateInLightAndDark() {
    for (dark in listOf(false, true)) {
      val colors = if (dark) TakuColors.dark else TakuColors.light
      val glyph = drawn(android.graphics.Color.BLACK, glyph = true, dark = dark, ink = { it.iconOnMiniature }, ground = { it.surfaceIcon })
      assertTrue("dark $dark", contrast(glyph, colors.surfaceIcon) >= 7f)
    }
  }

  @Test fun anyOtherIconKeepsItsColors() {
    val blue = 0xFF1177EE.toInt()
    for (dark in listOf(false, true)) assertEquals(Color(blue), drawn(blue, glyph = false, dark = dark, ink = { it.icon }, ground = { it.canvas }))
  }
}
