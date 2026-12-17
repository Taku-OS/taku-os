// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.graphics.PixelFormat
import android.view.*
import android.widget.*
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuPopupMenu
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme

/** Bounded caption view. Manual scrolling pauses follow until Latest or the bottom is reached. */
class MediaTranslationOverlay(private val context: Context,title: String,stop: ()->Unit) : AutoCloseable {
    private val windows=context.getSystemService(WindowManager::class.java)
    private fun dp(value: Int)=(value*context.resources.displayMetrics.density).toInt()
    private fun dp(value: Float)=TakuTheme.dpInt(context,value)
    private val colors=TakuTheme.colors(context)
    // Glass cannot frost another app's window (video included), so the caption card is opaque.
    private val root=LinearLayout(context).apply {
        orientation=LinearLayout.VERTICAL;setPadding(dp(TakuSpace.REGULAR),dp(TakuSpace.INTERMEDIATE),dp(TakuSpace.REGULAR),dp(TakuSpace.SMALL))
        background=TakuShapes.fill(context,TakuPopupMenu.opaqueSurface(colors),TakuRadius.COMPACT_CARDS)
    }
    private var follow=true
    private val caption=StyledText(context,TakuText.BODY_18_TALL).apply{setTextColor(colors.labelsPrimary);setPadding(0,0,0,dp(TakuSpace.COMPACT))}
    private val latest=TakuButton(context).apply{text="Jump to latest";hierarchy=TakuButtonHierarchy.SECONDARY;size=TakuButtonSize.COMPACT;visibility=View.GONE}
    private val scroll=object: ScrollView(context) {
        override fun onLayout(changed: Boolean,l: Int,t: Int,r: Int,b: Int){super.onLayout(changed,l,t,r,b);if(follow)scrollTo(0,maxOf(0,caption.bottom-height))}
    }.apply {
        addView(caption);setOnTouchListener{_,event->
            if(event.actionMasked==MotionEvent.ACTION_MOVE){follow=false;latest.visibility=View.VISIBLE}
            if(event.actionMasked==MotionEvent.ACTION_UP && !canScrollVertically(1)){follow=true;latest.visibility=View.GONE}
            false
        }
    }
    private val status=StyledText(context,TakuText.CAPTION_12_COMPACT).apply{setTextColor(colors.labelsTertiary)}
    init {
        latest.setOnClickListener{follow=true;latest.visibility=View.GONE;scroll.post{scroll.fullScroll(View.FOCUS_DOWN)}}
        root.addView(StyledText(context,TakuText.LABEL_14).apply{text=title;setTextColor(colors.labelsSecondary)})
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f));root.addView(status)
        root.addView(LinearLayout(context).apply{
            gravity=Gravity.CENTER_VERTICAL;setPadding(0,dp(TakuSpace.TIGHT),0,0)
            addView(latest,LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(TakuSpace.SMALL)})
            addView(TakuButton(context).apply{text="Stop translation";hierarchy=TakuButtonHierarchy.PRIMARY;size=TakuButtonSize.COMPACT;setOnClickListener{stop()}},LinearLayout.LayoutParams(0,-2,1f))
        })
        windows.addView(root,WindowManager.LayoutParams(minOf(dp(320),context.resources.displayMetrics.widthPixels-dp(24)),dp(230),WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT).apply{gravity=Gravity.BOTTOM or Gravity.END;x=dp(12);y=dp(90)})
    }
    fun update(message: String,text: String){status.text=message;val next=text.takeLast(4000);if(caption.text.toString()!=next){caption.text=next;scroll.requestLayout()}}
    fun setVisible(visible: Boolean){root.visibility=if(visible)View.VISIBLE else View.GONE}
    override fun close(){runCatching{windows.removeView(root)}}
}
