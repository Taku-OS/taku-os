package org.agentos.agent.home.ui

import android.view.View
import android.widget.*
import kotlinx.coroutines.*
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.widgets.HomeWidgetHost
import org.json.JSONObject
import kotlin.math.roundToInt

/** Real sibling views in the card's native scroll parent. Web content never receives the widget or preview. */
internal class WebCardRegions(
  private val container: FrameLayout,
  private val controller: HomeController,
  private val card: FeedCard,
  private val canvas: Int,
  private val ink: Int,
) {
  private val slots = mutableMapOf<String,LinearLayout>()
  private val updates = mutableMapOf<String,Job>()
  private val definitions = card.json.getJSONObject("document").optJSONObject("regions")
  private val context get() = container.context
  private val density get() = context.resources.displayMetrics.density

  fun clear() { slots.keys.toList().forEach { remove(it) } }

  fun release() {
    updates.values.forEach { it.cancel() }
    updates.clear()
    val children = slots.values.toList()
    slots.clear()
    if (children.isNotEmpty()) android.os.Handler(android.os.Looper.getMainLooper()).post {
      children.forEach { container.removeView(it) }
    }
  }

  private fun remove(id: String) {
    updates.remove(id)?.cancel()
    slots.remove(id)?.let { container.removeView(it) }
  }

  fun layout(event: JSONObject) {
    val id = event.getString("slot")
    val spec = definitions?.optJSONObject(id) ?: return
    if (!event.optBoolean("visible")) return remove(id)
    // WebView rounds innerWidth to a CSS pixel. Use its actual device scale for native bounds.
    val scale = event.optDouble("scale",container.width.toDouble()/event.getDouble("viewport"))
    if (!scale.isFinite() || scale <= 0) return remove(id)
    val x = kotlin.math.floor(event.getDouble("x")*scale).toInt()
    val y = kotlin.math.floor(event.getDouble("y")*scale).toInt()
    val w = kotlin.math.ceil((event.getDouble("x")+event.getDouble("width"))*scale).toInt().coerceAtMost(container.width)-x
    val h = kotlin.math.ceil((event.getDouble("y")+event.getDouble("height"))*scale).toInt().coerceAtMost(container.height)-y
    if (x < 0 || y < 0 || w < 90*density || h < 80*density ||
        w > container.width-x+1 || h > container.height-y+1) return remove(id)
    // Page coordinates are hints only. Keep native controls disjoint even if
    // the document reports fraudulent geometry or changes after layout.
    if (slots.any { (other,box) ->
        val bounds = box.layoutParams as? FrameLayout.LayoutParams
        other != id && bounds != null && android.graphics.Rect.intersects(
          android.graphics.Rect(x,y,x+w,y+h), android.graphics.Rect(bounds.leftMargin,bounds.topMargin,
            bounds.leftMargin+bounds.width,bounds.topMargin+bounds.height))
      }) return remove(id)
    val box = slots.getOrPut(id) {
      LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(canvas); container.addView(this) }
    }
    box.layoutParams = FrameLayout.LayoutParams(w,h).apply { leftMargin=x; topMargin=y }
    if (box.childCount != 0) return
    val label = TextView(context).apply {
      setTextColor(ink)
      textSize = 14f
      gravity = android.view.Gravity.CENTER
      isSoundEffectsEnabled = false
      filterTouchesWhenObscured = true
    }
    box.addView(label,LinearLayout.LayoutParams(-1,(44*density).roundToInt()))
    val store = controller.repo.web
    fun operate(operation: String) {
      CoroutineScope(Dispatchers.IO).launch {
        val result = runCatching { store.call("feed/region",JSONObject().put("id",card.id)
          .put("base",card.json.getString("revision")).put("slot",id).put("operation",operation)) }
        box.post {
          if (result.isFailure) label.text = "操作不可用"
          else if (operation != "open" && slots[id] === box) { remove(id); layout(event) }
        }
      }
    }
    when (spec.getString("kind")) {
      "widget" -> {
        val hosting = HomeWidgetHost.get(context)
        val provider = spec.getString("provider")
        val state = runCatching { hosting.cardWidget(card.id+"/"+id,provider,"inspect") }.getOrNull()
        val info = runCatching { hosting.provider(provider) }.getOrNull()
        if (info == null) { label.text = "没有此小组件"; return }
        val name = info.loadLabel(context.packageManager)
        if (state?.optBoolean("bound") != true) {
          label.text = "绑定 · $name"
          label.setOnClickListener { operate("bind") }
          return
        }
        val widgetId = state.getInt("appWidgetId")
        val native = hosting.host.createView(context,widgetId,info).apply {
          importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
          descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        label.text = "打开 · $name"
        label.setOnClickListener { operate("open") }
        label.setOnLongClickListener { operate("unbind"); true }
        val holder = object : FrameLayout(context) {
          override fun onInterceptTouchEvent(ev: android.view.MotionEvent) = true
        }
        holder.addView(native,FrameLayout.LayoutParams(-1,-1))
        holder.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ ->
          if (holder.width > 0 && holder.height > 0)
            hosting.updateMeasuredSize(widgetId,(holder.width/density).roundToInt(),(holder.height/density).roundToInt())
        }
        box.addView(holder,LinearLayout.LayoutParams(-1,0,1f))
      }
      "workspace" -> {
        val allocation = spec.getString("workspaceId")
        val image = ImageView(context).apply { isSoundEffectsEnabled = false; filterTouchesWhenObscured = true }
        box.addView(image,LinearLayout.LayoutParams(-1,0,1f))
        image.setOnClickListener { operate("open") }
        label.setOnClickListener { operate("open") }
        updates[id] = CoroutineScope(Dispatchers.Main).launch {
          while (isActive) {
            val screen = controller.workspaceScreens.singleOrNull { it.allocationId == allocation && !it.stopping }
            val bitmap = screen?.let { controller.readWorkspacePreview(it.previewUri) }
            ensureActive()
            image.setImageBitmap(bitmap)
            label.text = if (bitmap == null) "工作区预览不可用" else "打开工作区 · "+screen.appLabel.orEmpty()
            delay(1000)
          }
        }
      }
    }
  }
}
