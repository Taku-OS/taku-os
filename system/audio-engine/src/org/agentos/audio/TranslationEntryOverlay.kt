// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.agentos.design.TakuPopupMenu
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuStatusIndicator
import org.agentos.design.TakuStatusTone
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme

/** Small idle translation window. Tapping it opens settings; closing is done from settings. */
class TranslationEntryOverlay(context: Context,open: ()->Unit) : AutoCloseable {
    private val app=context.applicationContext
    private val windows=app.getSystemService(WindowManager::class.java)
    private fun dp(value: Int)=(value*app.resources.displayMetrics.density).toInt()
    private fun dp(value: Float)=TakuTheme.dpInt(app,value)
    private val colors=TakuTheme.colors(app)
    // A pill like the library toast. Glass cannot frost another app's window, so its surface is opaque.
    private val root=LinearLayout(app).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
        setPadding(dp(TakuSpace.STANDARD),dp(TakuSpace.REGULAR),dp(TakuSpace.STANDARD),dp(TakuSpace.REGULAR))
        minimumHeight=dp(TakuSize.TOAST_MIN_HEIGHT)
        background=TakuShapes.fill(app,TakuPopupMenu.opaqueSurface(colors),TakuRadius.FULL)
        isClickable=true;isFocusable=true
        contentDescription="Realtime translation overlay; tap to open settings"
        setOnClickListener{open()}
    }
    init {
        root.addView(TextView(app).apply{text="Realtime translation";TakuTheme.text(this,TakuText.LABEL_14,colors.labelsPrimary)})
        root.addView(TakuStatusIndicator(app).apply{tone=TakuStatusTone.ACTIVE;setText("Ready");setPadding(dp(TakuSpace.SMALL),0,0,0)})
        if(Settings.canDrawOverlays(app)) {
            windows.addView(root,WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT).apply{gravity=Gravity.BOTTOM or Gravity.END;x=dp(12);y=dp(90)})
        }
    }
    override fun close(){runCatching{windows.removeView(root)}}
}
