package org.taku.test.clockmotion

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RenderNode
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.widget.FrameLayout
import com.android.systemui.taku.lockscreen.TakuLockscreenBackgroundDrawable
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.abs

/** Hardware regression: a software Canvas cannot catch filtered RenderNode reuse/culling. */
class BackgroundShaderTestActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val source = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(144, 168, 192))
        }
        val drawable = TakuLockscreenBackgroundDrawable(this, { 0 }, Executor { it.run() })
        // Test-only injection avoids changing the user's actual wallpaper or its permission model.
        drawable.javaClass.getDeclaredField("wallpaper").apply { isAccessible = true }.set(drawable, source)
        val root = FrameLayout(this).apply { background = drawable }
        setContentView(root)
        root.postDelayed({
            // Hardware resources can be discarded while the screen sleeps without changing bounds.
            // Keep dirty=false to exercise recovery from an otherwise unchanged drawable.
            for (name in listOf("bar", "page", "blurred")) {
                val node = drawable.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(drawable) as RenderNode
                node.discardDisplayList()
            }
            drawable.invalidateSelf()
        }, 700)
        root.postDelayed({
            val pixels = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(window, pixels, { result ->
                val report = runCatching {
                    check(result == PixelCopy.SUCCESS) { "PixelCopy $result" }
                    val x = root.width / 2
                    for (fraction in listOf(.2f, .5f, .7f)) {
                        val y = (root.height*fraction).toInt()
                        val actual = pixels.getPixel(x, y)
                        val multiplier = .52f + .40f*fraction
                        for ((channel, original) in listOf(Color.red(actual) to 144,
                            Color.green(actual) to 168, Color.blue(actual) to 192)) {
                            check(abs(channel-original*multiplier) <= 4f) { "Missing/doubled overlay at $fraction: $actual" }
                        }
                    }
                    val seam = root.height-(176*resources.displayMetrics.density).toInt()
                    val a = pixels.getPixel(x, seam-3); val b = pixels.getPixel(x, seam+3)
                    check(abs(Color.red(a)-Color.red(b)) <= 3 && abs(Color.blue(a)-Color.blue(b)) <= 3) {
                        "Hard bottom-band seam: $a / $b"
                    }
                    "PASS hardware wallpaper overlay at 3 heights and continuous bottom-band boundary after hardware cache discard"
                }.getOrElse { "FAIL ${it.message}" }
                File(filesDir, "background-result.txt").writeText(report)
            }, Handler(Looper.getMainLooper()))
        }, 1000)
    }
}
