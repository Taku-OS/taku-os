package com.android.systemui.taku.lockscreen

import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader

/** Glyph-local glass: translucent face and directional inner bevel; never an outer glow.
 * Figma 979:599 uses white at .64 with Glass. Coverage comes from the exact glyph mask,
 * so highlights cannot expand a digit, close its counters or change its stroke width.
 */
internal class TakuClockGlass {
    var color: Int = Color.WHITE
    private val shader = RuntimeShader(SOURCE)
    private var lastDensity = Float.NaN
    private var lastOpacity = Float.NaN
    private var lastHeight = Float.NaN
    private var lastColor = 0

    fun apply(node: RenderNode, density: Float, opacity: Float, height: Float) {
        if (lastDensity == density && lastOpacity == opacity && lastHeight == height && lastColor == color) return
        lastDensity = density
        lastOpacity = opacity
        lastHeight = height
        lastColor = color
        shader.setFloatUniform("edge", 0.65f * density)
        shader.setFloatUniform("opacity", opacity)
        shader.setFloatUniform("height", height.coerceAtLeast(1f))
        shader.setFloatUniform("tint", Color.red(color)/255f, Color.green(color)/255f, Color.blue(color)/255f)
        // RenderEffect snapshots uniforms; publish only after setting them.
        node.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "glyph"))
    }

    companion object {
        private const val SOURCE = """
            uniform shader glyph;
            uniform float edge;
            uniform float opacity;
            uniform float height;
            uniform float3 tint;
            half4 main(float2 p) {
                float a = float(glyph.eval(p).a);
                if (a <= 0.0) return half4(0.0);
                float light = max(0.0, a - float(glyph.eval(p-float2(edge, edge)).a));
                float shade = max(0.0, a - float(glyph.eval(p+float2(edge, edge)).a));
                float face = opacity - 0.065*sin(clamp(p.y/height, 0.0, 1.0)*3.14159265);
                float alpha = clamp(a*face + light*0.30 + shade*0.10, 0.0, a);
                float3 rgb = clamp(tint*(1.0 - 0.38*shade), 0.0, 1.0);
                return half4(half3(rgb*alpha), half(alpha));
            }
        """
    }
}
