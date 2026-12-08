package com.android.systemui.taku.lockscreen

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.LifecycleOwner
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.shared.model.StatusBarState
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.shade.data.repository.ShadeRepository
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.merge
import org.json.JSONObject

/**
 * The iPhone-style unlock: swiping up on a lock screen that needs no authentication (no credential, or
 * the user already authenticated) lifts the whole lock screen as one layer, 1:1 with the finger, and
 * Taku Home's background shows underneath. At the end of the swipe the layer is gone and Home takes
 * over; a release that does not complete springs the layer back down.
 *
 * - Progress is SystemUI's own swipe: the shade panel collapsing on the keyguard
 *   (`ShadeRepository.legacyShadeExpansion`, 1 at rest → 0 swiped away). The stock release rules
 *   (fling or past halfway completes, falsing springs back) and the keyguard exit are unchanged.
 * - The keyguard root moves with its lock-screen cards. The stock fade of
 *   the lock screen and the −180 dp shift of its children are off while the slide is on
 *   ([TakuLockscreenPolicy.slideToUnlock], hooks in KeyguardInteractor).
 * - The live Home window is requested only at the very end ([TakuLockscreenPolicy.SHOW_HOME_SURFACE_AT],
 *   hook in KeyguardUnlockAnimationController): asking for it earlier starts "keyguard going away",
 *   whose transition fades the lock screen out under the finger. Until then [BeneathView] draws the same
 *   picture Taku Home draws behind its feed.
 * - The layer's edge is Liquid Glass: rounded bottom corners, and the bottom band turns slightly
 *   translucent and refracts the background underneath ([TakuLockscreenBackgroundDrawable.setSlide]).
 *
 * A lock screen that needs the PIN, pattern or password keeps the stock swipe to the unlock screen.
 */
@SysUISingleton
class TakuUnlockSlideSection
@Inject
constructor(
    private val shadeRepository: ShadeRepository,
    private val keyguardInteractor: KeyguardInteractor,
    private val backgroundSection: TakuBackgroundSection,
    @Background private val backgroundExecutor: Executor,
) : KeyguardSection() {
    private var root: ConstraintLayout? = null
    private var beneath: BeneathView? = null
    private var binding: DisposableHandle? = null
    private var slideOwner: LifecycleOwner? = null
    private var armed = false
    private var homeBackground: Bitmap? = null
    private val main = Handler(Looper.getMainLooper())

    /** 0 at rest … 1 lifted away. Main thread. */
    var progress = 0f
        private set

    override fun addViews(constraintLayout: ConstraintLayout) {
        root = constraintLayout
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        root = constraintLayout
        loadHomeBackground(constraintLayout.context)
        binding?.dispose()
        binding = constraintLayout.repeatWhenAttached(Dispatchers.Main.immediate) {
            slideOwner = this
            armed = false
            // The shade window can become invisible before the keyguard finishes dismissing.
            try {
                updateFromSystemUi()
                merge(
                    keyguardInteractor.isKeyguardShowing,
                    keyguardInteractor.isKeyguardOccluded,
                    keyguardInteractor.isKeyguardDismissible,
                    keyguardInteractor.primaryBouncerShowing,
                    keyguardInteractor.statusBarState,
                    shadeRepository.qsExpansion,
                    shadeRepository.legacyShadeExpansion,
                ).collect { updateFromSystemUi() }
            } finally {
                // A disposed binding may finish after this layout has already been rebound.
                if (slideOwner === this) {
                    slideOwner = null
                    clearSlide()
                }
            }
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {}

    override fun removeViews(constraintLayout: ConstraintLayout) {
        binding?.dispose()
        binding = null
        clearSlide()
        constraintLayout.translationY = 0f
        beneath?.let { (it.parent as? ViewGroup)?.removeView(it) }
        beneath = null
        root = null
    }

    private fun clearSlide() =
        update(expansion = 1f, showing = keyguardInteractor.isKeyguardShowing.value, canSlide = false)

    private fun updateFromSystemUi() {
        // Expansion also drives shade and QS gestures. Sample the current guard on every change.
        val showing = keyguardInteractor.isKeyguardShowing.value
        val canSlide = showing &&
            !keyguardInteractor.isKeyguardOccluded.value &&
            keyguardInteractor.isKeyguardDismissible.value &&
            !keyguardInteractor.primaryBouncerShowing.value &&
            keyguardInteractor.statusBarState.value == StatusBarState.KEYGUARD &&
            shadeRepository.qsExpansion.value == 0f
        update(shadeRepository.legacyShadeExpansion.value, showing, canSlide)
    }

    private fun update(expansion: Float, showing: Boolean, canSlide: Boolean) {
        // On wake or return from another surface, the panel can still hold its old expansion.
        when {
            !canSlide -> armed = false
            expansion >= 1f -> armed = true
        }
        val enabled = canSlide && armed
        TakuLockscreenPolicy.slideToUnlock = enabled
        progress = if (enabled) (1f - expansion).coerceIn(0f, 1f) else 0f
        val layer = root ?: return
        val offset = progress * layer.height
        // Preserve the root's last position through the stock exit fade. Only it owns lock-screen
        // content; the sibling notification stack belongs to the shade, including on the next pull.
        if (showing) layer.translationY = -offset
        val lifted = offset > 0f
        if (lifted) ensureBeneath(layer)
        beneath?.visibility = if (lifted) View.VISIBLE else View.INVISIBLE
        if (lifted != (layer.outlineProvider === GLASS_OUTLINE)) {
            layer.outlineProvider = if (lifted) GLASS_OUTLINE else ViewOutlineProvider.BACKGROUND
            layer.clipToOutline = lifted
        }
        backgroundSection.setSlide(offset, if (lifted) homeBackground else null)
    }

    /** The view under the keyguard root, in the notification shade window, drawn only while lifted. */
    private fun ensureBeneath(layer: ConstraintLayout) {
        if (beneath?.parent != null) return
        val parent = layer.parent as? ViewGroup ?: return
        val view = beneath ?: BeneathView(layer.context).also { beneath = it }
        view.bitmap = homeBackground
        parent.addView(view, parent.indexOfChild(backgroundSection.backgroundView() ?: layer),
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /**
     * Taku Home's background: the picture it draws behind its feed (`feed/home/wallpaper.jpg` in
     * Taku Home), else the Taku default lock wallpaper, which is the same picture.
     */
    private fun loadHomeBackground(context: Context) {
        if (homeBackground != null) return
        backgroundExecutor.execute {
            val bitmap = try {
                context.createPackageContext(HOME_PACKAGE, 0).assets.open(HOME_BACKGROUND).use(BitmapFactory::decodeStream)
            } catch (error: Exception) {
                Log.w(TAG, "Taku Home background unavailable; using the default lock wallpaper", error)
                (context.getSystemService(WallpaperManager::class.java)
                    ?.getBuiltInDrawable(0, 0, false, 0.5f, 0.5f, WallpaperManager.FLAG_LOCK) as? BitmapDrawable)?.bitmap
            }
            main.post {
                homeBackground = bitmap
                beneath?.bitmap = bitmap
                val layer = root
                if (layer != null && progress > 0f) backgroundSection.setSlide(-layer.translationY, bitmap)
            }
        }
    }

    /** `cmd statusbar lockscreen state` → `unlockSlide`. Main thread. */
    fun stateJson(): JSONObject = JSONObject()
        .put("enabled", TakuLockscreenPolicy.slideToUnlock)
        .put("progress", progress.toDouble())

    /** Taku Home's background, centre-cropped to the screen as Home draws it. */
    private class BeneathView(context: Context) : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var bitmap: Bitmap? = null
            set(value) {
                field = value
                invalidate()
            }

        init {
            visibility = INVISIBLE
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            val image = bitmap ?: return canvas.drawColor(android.graphics.Color.BLACK)
            canvas.drawBitmap(image, centerCrop(image, width, height), paint)
        }
    }

    companion object {
        private const val TAG = "TakuUnlockSlide"
        const val HOME_PACKAGE = "org.agentos.agent"
        const val HOME_BACKGROUND = "feed/home/wallpaper.jpg"
        /** Figma 979:429: the lock screen frame's 48 dp corners. */
        const val CORNER_DP = 48f

        /** A rounded rectangle the size of the layer: its bottom corners show while it is lifted. */
        private val GLASS_OUTLINE = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, CORNER_DP, view.resources.displayMetrics)
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }

        fun centerCrop(bitmap: Bitmap, width: Int, height: Int): Matrix {
            val scale = maxOf(width / bitmap.width.toFloat(), height / bitmap.height.toFloat())
            return Matrix().apply {
                setScale(scale, scale)
                postTranslate((width - bitmap.width * scale) / 2f, (height - bitmap.height * scale) / 2f)
            }
        }
    }
}
