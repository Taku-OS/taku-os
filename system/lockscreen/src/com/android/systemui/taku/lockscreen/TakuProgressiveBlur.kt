package com.android.systemui.taku.lockscreen

import android.graphics.RenderEffect
import android.graphics.RuntimeShader

/** Two separable, bounded Gaussian passes. Radius starts at zero at the top of the region.
 * Unlike a sharp/blurred slice join, both image value and radius are continuous at that edge.
 * Effects are created on size changes only; the content remains a live RenderNode.
 */
internal object TakuProgressiveBlur {
    fun effect(width: Int, height: Int, radius: Float, start: Float = 0f, span: Float = height.toFloat(), dense: Boolean = false): RenderEffect {
        fun pass(x: Float, y: Float): RenderEffect {
            val shader = RuntimeShader(COMMON + if (dense) DENSE else SPARSE).apply {
                setFloatUniform("size", width.toFloat(), height.toFloat())
                setFloatUniform("axis", x, y)
                setFloatUniform("radius", radius)
                setFloatUniform("start", start)
                setFloatUniform("span", span)
            }
            return RenderEffect.createRuntimeShaderEffect(shader, "content")
        }
        return RenderEffect.createChainEffect(pass(0f, 1f), pass(1f, 0f))
    }
    private const val COMMON = """
        uniform shader content;
        uniform float2 size;
        uniform float2 axis;
        uniform float radius;
        uniform float start;
        uniform float span;
        half4 sampleAt(float2 p) { return content.eval(clamp(p, float2(0.5), size-float2(0.5))); }
        half4 main(float2 p) {
            if (p.y <= start) return content.eval(p);
            float t = smoothstep(0.0, 1.0, (p.y-start) / max(span, 1.0));
    """
    private const val SPARSE = """
            float2 d = axis * radius * t * 0.5;
            return sampleAt(p)*0.204164 +
                (sampleAt(p-d)+sampleAt(p+d))*0.180174 +
                (sampleAt(p-2.0*d)+sampleAt(p+2.0*d))*0.123832 +
                (sampleAt(p-3.0*d)+sampleAt(p+3.0*d))*0.066282 +
                (sampleAt(p-4.0*d)+sampleAt(p+4.0*d))*0.027630;
        }
    """

    // Dense taps avoid repeated text silhouettes when high-contrast cards enter the glass band.
    private const val DENSE = """
            float2 d = axis * radius * t * 0.125;
            return sampleAt(p)*0.051893312 +
                (sampleAt(p-1.0*d)+sampleAt(p+1.0*d))*0.051489475 +
                (sampleAt(p-2.0*d)+sampleAt(p+2.0*d))*0.050296723 +
                (sampleAt(p-3.0*d)+sampleAt(p+3.0*d))*0.048369885 +
                (sampleAt(p-4.0*d)+sampleAt(p+4.0*d))*0.045795687 +
                (sampleAt(p-5.0*d)+sampleAt(p+5.0*d))*0.042686274 +
                (sampleAt(p-6.0*d)+sampleAt(p+6.0*d))*0.039171127 +
                (sampleAt(p-7.0*d)+sampleAt(p+7.0*d))*0.035388164 +
                (sampleAt(p-8.0*d)+sampleAt(p+8.0*d))*0.031474885 +
                (sampleAt(p-9.0*d)+sampleAt(p+9.0*d))*0.027560330 +
                (sampleAt(p-10.0*d)+sampleAt(p+10.0*d))*0.023758489 +
                (sampleAt(p-11.0*d)+sampleAt(p+11.0*d))*0.020163568 +
                (sampleAt(p-12.0*d)+sampleAt(p+12.0*d))*0.016847292 +
                (sampleAt(p-13.0*d)+sampleAt(p+13.0*d))*0.013858204 +
                (sampleAt(p-14.0*d)+sampleAt(p+14.0*d))*0.011222716 +
                (sampleAt(p-15.0*d)+sampleAt(p+15.0*d))*0.008947529 +
                (sampleAt(p-16.0*d)+sampleAt(p+16.0*d))*0.007022996;
        }
    """
}
