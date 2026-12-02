package com.android.systemui.taku.lockscreen

import android.graphics.RenderEffect
import android.graphics.RuntimeShader

/** Two separable, bounded Gaussian passes. Radius starts at zero at the top of the region.
 * Unlike a sharp/blurred slice join, both image value and radius are continuous at that edge.
 * Effects are created on size changes only; the content remains a live RenderNode.
 */
internal object TakuProgressiveBlur {
    fun effect(width: Int, height: Int, radius: Float): RenderEffect {
        fun pass(x: Float, y: Float): RenderEffect {
            val shader = RuntimeShader(SOURCE).apply {
                setFloatUniform("size", width.toFloat(), height.toFloat())
                setFloatUniform("axis", x, y)
                setFloatUniform("radius", radius)
            }
            return RenderEffect.createRuntimeShaderEffect(shader, "content")
        }
        return RenderEffect.createChainEffect(pass(0f, 1f), pass(1f, 0f))
    }
    private const val SOURCE = """
        uniform shader content;
        uniform float2 size;
        uniform float2 axis;
        uniform float radius;
        half4 sampleAt(float2 p) { return content.eval(clamp(p, float2(0.5), size-float2(0.5))); }
        half4 main(float2 p) {
            float t = smoothstep(0.0, 1.0, p.y / max(size.y, 1.0));
            float2 d = axis * radius * t * 0.5;
            return sampleAt(p)*0.204164 +
                (sampleAt(p-d)+sampleAt(p+d))*0.180174 +
                (sampleAt(p-2.0*d)+sampleAt(p+2.0*d))*0.123832 +
                (sampleAt(p-3.0*d)+sampleAt(p+3.0*d))*0.066282 +
                (sampleAt(p-4.0*d)+sampleAt(p+4.0*d))*0.027630;
        }
    """
}
