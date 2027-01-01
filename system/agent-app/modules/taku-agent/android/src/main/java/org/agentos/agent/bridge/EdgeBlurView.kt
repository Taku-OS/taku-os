package org.agentos.agent.bridge

import android.content.Context
import android.graphics.BlendMode
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.animation.PathInterpolator
import androidx.annotation.RequiresApi
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Progressive edge blur over its own children (the chat list, Figma 2-1): content scrolling up
 * under the title row blurs and fades into the status bar, and content passing under the
 * composer does the same toward the bottom. A separable Gaussian with a per-row σ, plus the fade.
 *
 * One pass of 25 taps over ±3σ samples every σ/4: at σ 12 dp (≈ 31 px) the taps sit ≈ 8 px apart,
 * so black text turns into a lattice of offset copies. The blur therefore runs in [ROUNDS] of
 * growing σ whose squares sum to the target: the first round samples densely (≈ 1.5 px) and
 * each later round samples content already smooth at its own step, so the result stays smooth.
 *
 * Zones are in dp from the view's top: the top zone is sharp at [topSharp] and fully blurred
 * at [topFull] (above it); the bottom zone is sharp at [bottomSharp] and full at [bottomFull]
 * (below it). A negative sharp edge turns that zone off. Android 13+ (RuntimeShader); older
 * versions draw the children unchanged.
 *
 * [glass] is the backdrop of floating glass cards (the composer and its "+" menu, the Live call card;
 * Figma GLASS frost): inside each rounded rect the children are replaced by their Gaussian blur,
 * sampled from beyond the card's edge as a real backdrop would be; outside them nothing changes.
 *
 * [refraction] bends the children at the left and right edges, the Home feed's pinned-row lens
 * (taku-home `Shaders.edgeRefraction`, Figma "Taku · Edge Refraction": flare 0.25, dispersion 0.4,
 * a 12 dp lens and a 28 dp progressive blur): a row scrolling sideways magnifies vertically, splits
 * colour slightly and softens as it runs off the screen. [EDGE_REFRACTION] is that shader verbatim.
 */
class EdgeBlurView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  var topSharp = -1f; var topFull = 0f
  var bottomSharp = -1f; var bottomFull = 0f
  /** Largest σ (dp), reached at the full edges. */
  var sigma = 12f
  /** Also fade the content out toward the full edges. */
  var fade = true
  /**
   * A uniform blur (σ dp) everywhere beneath the edge zones, e.g. under a long-press menu. It is the
   * platform's blur, not [SHADER]: when only part of the view is redrawn (a glass button above it
   * refreshes), a runtime shader's input is cut to that part, so taps past it read nothing and leave
   * a dark line across the content. The platform's blur declares its reach and gets the rest too.
   */
  var uniformSigma = 0f
  /** The glass cards' backdrops, six values each: x, y, width, height, corner radius, σ, all dp; null for none. */
  var glass: List<Float>? = null
  /** The Home pinned row's edge lens on both sides. */
  var refraction = false
  /** How long [uniformSigma] and the [glass] cards take to come in or go out (ms); 0 for at once. */
  var rampMs = 0
  var glassRampMs = 0

  /**
   * The uniform blur on screen, as the variance σ² (dp²): blurs over each other add up in it, so one
   * that hands over to another in the same time leaves what lies under both as it is.
   */
  private val variance = Shown()
  /**
   * How much of the cards' blur is on screen, from 0 to 1: mixed in like the card it belongs to fades,
   * not weakened, or it would outlast the card as a patch blurrier than its surroundings.
   */
  private val glazing = Shown()
  /** The cards on screen: those going out keep their place until they are gone. */
  private var cards: List<Float> = emptyList()

  /** The rows between the two edge zones, in pixels: neither the blur nor the fade reaches a child that is a layer of its own. */
  val sharpFrom get() = if (topSharp < 0f) 0 else (topSharp * resources.displayMetrics.density).roundToInt()
  val sharpTo get() = if (bottomSharp < 0f) height else (bottomSharp * resources.displayMetrics.density).roundToInt()

  private var applied: List<Float>? = null
  private var built: RenderEffect? = null
  private var parts: Pair<List<Float>, Parts>? = null

  init { setWillNotDraw(false) }

  /**
   * Builds the effect when its inputs change and sets it on every call. React Native's
   * BaseViewManager clears every view's RenderEffect after each props transaction (its CSS `filter`
   * support, `LayerEffectsHelper.apply`), just before Expo calls this; returning early on unchanged
   * inputs left the view with no effect at all after any re-render that kept them (the light chat's
   * title row showed the conversation sharp under it).
   */
  fun update() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || width <= 0 || height <= 0) return
    glass?.let { cards = it }
    variance.to(uniformSigma * uniformSigma, rampMs)
    glazing.to(if (glass == null) 0f else 1f, glassRampMs)
    apply()
  }

  /** A strength on its way to the one asked for. */
  private inner class Shown {
    var value = 0f
      private set
    private var goal: Float? = null
    private val ramp = FrameRamp(this@EdgeBlurView)

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun to(next: Float, ms: Int) {
      if (next == goal) return
      val from = value
      val first = goal == null
      goal = next
      if (first || ms <= 0) land() else ramp.start(ms) {
        value = from + (next - from) * FADE.getInterpolation(it)
        apply()
      }
    }

    fun land() {
      ramp.cancel()
      goal?.let { value = it }
    }
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun apply() {
    if (glass == null && glazing.value == 0f) cards = emptyList()
    val d = resources.displayMetrics.density
    val shape = listOf(width.toFloat(), height.toFloat(), topSharp, topFull, bottomSharp, bottomFull, sigma, if (fade) 1f else 0f, d,
      if (refraction) 1f else 0f) + cards
    val key = shape + variance.value + glazing.value
    if (key != applied) {
      applied = key
      val reused = parts?.takeIf { it.first == shape } ?: (shape to buildParts(d)).also { parts = it }
      built = reused.second.effect(d)
    }
    setRenderEffect(built)
  }

  override fun onDetachedFromWindow() {
    super.onDetachedFromWindow()
    variance.land()
    glazing.land()
    update()
  }

  /** The runtime shaders, compiled once per layout: a ramp only changes how strongly they and the platform blurs between them show. */
  private inner class Parts(val edges: RenderEffect?, val masks: List<Mask>, val lens: RenderEffect?) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun effect(d: Float): RenderEffect? {
      val content = chain(edges, blurEffect(sqrt(variance.value) * d))
      // Premultiplied colours under complementary masks: each card's sum is the blur inside it and what
      // the earlier cards left outside it. The cards never overlap, so each blurs the plain content.
      val glazed = masks.fold(content) { outside, card ->
        RenderEffect.createBlendModeEffect(chain(card.part(inside = false), outside)!!,
          chain(card.part(inside = true), blurEffect(card.sigma * d, content))!!, BlendMode.PLUS)
      }
      // The lens bends what the other effects already drew.
      return chain(lens, glazed)
    }
  }

  /** What a card of [sigma] keeps of its blurred backdrop, and what it leaves of the plain one. */
  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private inner class Mask(val sigma: Float, private val shader: RuntimeShader) {
    fun part(inside: Boolean): RenderEffect = RenderEffect.createRuntimeShaderEffect(shader.apply {
      setFloatUniform("strength", glazing.value)
      setFloatUniform("inside", if (inside) 1f else 0f)
    }, "content")
  }

  /** [outer] over what [inner] drew; either may be missing. */
  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun chain(outer: RenderEffect?, inner: RenderEffect?): RenderEffect? =
    if (outer != null && inner != null) RenderEffect.createChainEffect(outer, inner) else outer ?: inner

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun buildParts(d: Float): Parts {
    val masks = cards.chunked(6).filter { it.size == 6 && it[2] > 0f && it[3] > 0f && it[5] > 0f }.map { card ->
      Mask(card[5], RuntimeShader(GLASS_MASK).apply {
        setFloatUniform("rect", card[0] * d, card[1] * d, card[2] * d, card[3] * d)
        setFloatUniform("radius", minOf(card[4], card[2] / 2f, card[3] / 2f) * d)
      })
    }
    val lens = if (!refraction) null else RenderEffect.createRuntimeShaderEffect(RuntimeShader(EDGE_REFRACTION).apply {
      setFloatUniform("sides", 1f, 1f)
      setFloatUniform("size", width.toFloat(), height.toFloat())
      setFloatUniform("edge", 12f * d)
      setFloatUniform("blurZone", 28f * d)
      setFloatUniform("maxSigma", 6f * d)
      setFloatUniform("flare", 0.25f)
      setFloatUniform("dispersion", 0.4f)
      setFloatUniform("density", d)
    }, "content")
    return Parts(edgeEffect(d), masks, lens)
  }

  /** The platform's Gaussian blur of [input] (the content when null), [sigma] in px; [input] itself when it is too small to see. */
  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun blurEffect(sigma: Float, input: RenderEffect? = null): RenderEffect? {
    // RenderEffect's blur takes a radius, σ = 0.57735 r + 0.5 (as the window backdrop converts it).
    val radius = (sigma - 0.5f) / 0.57735f
    if (radius <= 0f) return input
    return if (input == null) RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
      else RenderEffect.createBlurEffect(radius, radius, input, Shader.TileMode.CLAMP)
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun edgeEffect(d: Float): RenderEffect? {
    if (topSharp < 0f && bottomSharp < 0f) return null
    fun pass(dx: Float, dy: Float, share: Float, withFade: Boolean) = RenderEffect.createRuntimeShaderEffect(RuntimeShader(SHADER).apply {
      setFloatUniform("size", width.toFloat(), height.toFloat())
      setFloatUniform("dir", dx, dy)
      setFloatUniform("zones", if (topSharp < 0f) -1f else topSharp * d, topFull * d, if (bottomSharp < 0f) -1f else bottomSharp * d, bottomFull * d)
      setFloatUniform("sigmaMax", sigma * d * share)
      setFloatUniform("fade", if (withFade && fade) 1f else 0f)
    }, "content")
    var passes: RenderEffect? = null
    ROUNDS.forEachIndexed { i, share ->
      val last = i == ROUNDS.lastIndex
      for (vertical in listOf(true, false)) {
        // The fade applies once, in the very last pass.
        val next = pass(if (vertical) 0f else 1f, if (vertical) 1f else 0f, share, last && !vertical)
        passes = chain(next, passes)
      }
    }
    return passes
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    update()
  }

  private companion object {
    /** `chatMotion.fadeEase`, which what lies over the blur fades with. */
    val FADE = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
    /** σ share per round (0.2² + 0.4² + 0.894² ≈ 1); each round's tap step ≤ the σ before it. */
    val ROUNDS = floatArrayOf(0.2f, 0.4f, 0.894f)

    /** taku-home `Shaders.EDGE_REFRACTION`, verbatim (a test keeps the two identical). */
    const val EDGE_REFRACTION = """
    uniform shader content;
    uniform float2 size;
    uniform float edge;
    uniform float blurZone;
    uniform float maxSigma;
    uniform float flare;
    uniform float dispersion;
    uniform float density;
    uniform float2 sides;
    half4 tap(float2 p) { return content.eval(clamp(p, float2(0.5), size - 0.5)); }
    half4 main(float2 p) {
      float d = min(sides.x > 0.5 ? p.x : 1e6, sides.y > 0.5 ? size.x - p.x : 1e6);
      if (d >= max(edge, blurZone)) return content.eval(p);
      float t = smoothstep(0.0, 1.0, clamp(1.0 - d / edge, 0.0, 1.0));
      float stretch = 1.0 + flare * t * t;
      float cy = size.y * 0.5;
      float qy = cy + (p.y - cy) / stretch;
      float shift = dispersion * t * t * density;
      float b = clamp(1.0 - d / blurZone, 0.0, 1.0);
      float sigma = maxSigma * b * b;
      if (sigma < 0.35) {
        half4 cr = tap(float2(p.x, qy + shift));
        half4 cg = tap(float2(p.x, qy));
        half4 cb = tap(float2(p.x, qy - shift));
        return half4(cr.r, cg.g, cb.b, max(cr.a, max(cg.a, cb.a)));
      }
      float stepLen = sigma * 0.4;
      half4 r = half4(0.0); half4 g = half4(0.0); half4 bl = half4(0.0);
      float wsum = 0.0;
      for (int i = -6; i <= 6; i++) {
        float x = float(i) * stepLen;
        float w = exp(-0.5 * x * x / (sigma * sigma));
        r += tap(float2(p.x + x, qy + shift)) * w;
        g += tap(float2(p.x + x, qy)) * w;
        bl += tap(float2(p.x + x, qy - shift)) * w;
        wsum += w;
      }
      r /= wsum; g /= wsum; bl /= wsum;
      return half4(r.r, g.g, bl.b, max(r.a, max(g.a, bl.a)));
    }
  """
    /** Keeps [strength] of the content inside a rounded rect, or the rest of it; with a one-pixel anti-aliased edge. */
    const val GLASS_MASK = """
      uniform shader content;
      uniform float4 rect;
      uniform float radius;
      uniform float strength;
      uniform float inside;
      half4 main(float2 p) {
        float2 half_size = rect.zw * 0.5;
        float2 q = abs(p - (rect.xy + half_size)) - half_size + radius;
        float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
        float m = clamp(0.5 - dist, 0.0, 1.0) * strength;
        return content.eval(p) * half(inside > 0.5 ? m : 1.0 - m);
      }
    """
    /** σ follows a smoothstep from each sharp edge to its full edge; the fade (1 − t²) trails it. */
    const val SHADER = """
      uniform shader content;
      uniform float2 size;
      uniform float2 dir;
      uniform float4 zones;
      uniform float sigmaMax;
      uniform float fade;
      float ramp(float y, float sharp, float full) {
        if (sharp < 0.0) return 0.0;
        float t = clamp((y - sharp) / (full - sharp), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
      }
      half4 main(float2 p) {
        // RenderEffect evaluates beyond the view's bounds; the clamped taps there would repeat the
        // edge column (a scrollbar, a bubble) across whatever lies beside the view.
        if (p.x < 0.0 || p.y < 0.0 || p.x > size.x || p.y > size.y) return half4(0.0);
        float t = max(ramp(p.y, zones.x, zones.y), ramp(p.y, zones.z, zones.w));
        float sigma = sigmaMax * t;
        half4 c;
        if (sigma < 0.35) {
          c = content.eval(p);
        } else {
          float stepLen = sigma * 0.25;
          half4 acc = half4(0.0);
          float wsum = 0.0;
          for (int i = -12; i <= 12; i++) {
            float x = float(i) * stepLen;
            float w = exp(-0.5 * x * x / (sigma * sigma));
            acc += content.eval(clamp(p + dir * x, float2(0.5), size - 0.5)) * w;
            wsum += w;
          }
          c = acc / wsum;
        }
        if (fade > 0.5) c *= half(1.0 - t * t);
        return c;
      }
    """
  }
}
