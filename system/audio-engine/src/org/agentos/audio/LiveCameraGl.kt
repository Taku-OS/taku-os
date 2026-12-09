// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Turns camera frames upright on the GPU. The camera fills one external (OES) texture through a
 * `SurfaceTexture`; each frame is drawn turned into the encoder's input surface and, while one is
 * attached, the viewfinder surface. A raw H.264/VP8 stream carries no rotation flag, so the pixels
 * themselves are turned. Every call runs on the video thread, which owns the EGL context.
 */
internal class LiveCameraGl {
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var encoder = EGL14.EGL_NO_SURFACE
    private var preview = EGL14.EGL_NO_SURFACE
    private var current = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var positionAt = 0
    private var matrixAt = 0
    private var turnAt = 0
    private var texture: SurfaceTexture? = null
    private var cameraTarget: Surface? = null
    private val matrix = FloatArray(16)
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    val previewAttached get() = preview != EGL14.EGL_NO_SURFACE

    /**
     * Creates the context on [encoderInput] and the texture the camera writes [width] x [height] frames
     * to; returns the surface to hand to the camera. [frame] runs on the caller's thread for each frame.
     */
    fun open(encoderInput: Surface, width: Int, height: Int, handler: android.os.Handler, frame: () -> Unit): Surface {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if(display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) throw failure("display")
        // One config serves the encoder (recordable) and the viewfinder window.
        val wanted = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
        val found = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if(!EGL14.eglChooseConfig(display, wanted, 0, found, 0, 1, count, 0) || count[0] < 1) throw failure("config")
        config = found[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if(context == EGL14.EGL_NO_CONTEXT) throw failure("context")
        setEncoder(encoderInput)
        program = link()
        positionAt = GLES20.glGetAttribLocation(program, "aPosition")
        matrixAt = GLES20.glGetUniformLocation(program, "uMatrix")
        turnAt = GLES20.glGetUniformLocation(program, "uTurn")
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        if(GLES20.glGetError() != GLES20.GL_NO_ERROR || textureId == 0) throw failure("texture")
        val created = SurfaceTexture(textureId)
        texture = created
        created.setDefaultBufferSize(width, height)
        created.setOnFrameAvailableListener({ frame() }, handler)
        return Surface(created).also { cameraTarget = it }
    }

    /** Points drawing at a new encoder input (the encoder was rebuilt), or at none while it is replaced. */
    fun setEncoder(encoderInput: Surface?) {
        if(encoder != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            current = EGL14.EGL_NO_SURFACE
            EGL14.eglDestroySurface(display, encoder)
            encoder = EGL14.EGL_NO_SURFACE
        }
        if(encoderInput == null) return
        encoder = EGL14.eglCreateWindowSurface(display, config, encoderInput, intArrayOf(EGL14.EGL_NONE), 0)
        if(encoder == EGL14.EGL_NO_SURFACE) throw failure("encoder surface")
        use(encoder)
    }

    /** False when [target] cannot take a window surface (released, or another producer is connected to it). */
    fun attachPreview(target: Surface): Boolean {
        detachPreview()
        if(context == EGL14.EGL_NO_CONTEXT || !target.isValid) return false
        val created = runCatching { EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0) }.getOrNull()
        if(created == null || created == EGL14.EGL_NO_SURFACE) { EGL14.eglGetError(); return false }
        preview = created
        // The video thread must never wait for the display's vsync.
        if(EGL14.eglMakeCurrent(display, preview, preview, context)) { current = preview; EGL14.eglSwapInterval(display, 0) }
        else { EGL14.eglGetError(); current = EGL14.EGL_NO_SURFACE }
        return true
    }

    fun detachPreview() {
        if(preview == EGL14.EGL_NO_SURFACE) return
        if(current == preview) {
            // A surface is destroyed only once it is no longer current.
            if(encoder == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, encoder, encoder, context)) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                current = EGL14.EGL_NO_SURFACE
            } else current = encoder
        }
        EGL14.eglDestroySurface(display, preview)
        preview = EGL14.EGL_NO_SURFACE
    }

    /** Latches the camera's newest frame into the texture, with the matrix that samples it. */
    fun latch() {
        val source = texture ?: throw failure("texture")
        use(encoder)
        source.updateTexImage()
        source.getTransformMatrix(matrix)
    }

    /** Draws the latched frame into the encoder, stamped [timeNs] on the monotonic clock. */
    fun drawEncoder(width: Int, height: Int, turn: FloatArray, timeNs: Long) {
        use(encoder)
        paint(0, 0, width, height, turn)
        EGLExt.eglPresentationTimeANDROID(display, encoder, timeNs)
        if(!EGL14.eglSwapBuffers(display, encoder)) throw failure("encoder swap")
    }

    /**
     * Draws the latched frame letterboxed onto the viewfinder as a [width] x [height] picture. False
     * once its surface is gone (`EGL_BAD_NATIVE_WINDOW`, `EGL_BAD_SURFACE`); the encoder is unaffected.
     */
    fun drawPreview(width: Int, height: Int, turn: FloatArray, fallbackWidth: Int, fallbackHeight: Int): Boolean {
        if(preview == EGL14.EGL_NO_SURFACE) return false
        if(current != preview) {
            if(!EGL14.eglMakeCurrent(display, preview, preview, context)) { EGL14.eglGetError(); current = EGL14.EGL_NO_SURFACE; return false }
            current = preview
        }
        val size = IntArray(2)
        val known = EGL14.eglQuerySurface(display, preview, EGL14.EGL_WIDTH, size, 0) &&
            EGL14.eglQuerySurface(display, preview, EGL14.EGL_HEIGHT, size, 1) && size[0] > 0 && size[1] > 0
        if(!known) { EGL14.eglGetError(); size[0] = fallbackWidth; size[1] = fallbackHeight }
        val box = LiveCameraPolicy.fit(width, height, size[0], size[1])
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        paint(box[0], box[1], box[2], box[3], turn)
        if(EGL14.eglSwapBuffers(display, preview)) return true
        EGL14.eglGetError()
        return false
    }

    /** The upper-left 2x2 of the last latched sampling matrix, for the start-up log only. */
    fun matrixSummary(): String = "${matrix[0]},${matrix[4]},${matrix[1]},${matrix[5]}"

    fun release() {
        runCatching { texture?.setOnFrameAvailableListener(null) }
        runCatching { cameraTarget?.release() }; cameraTarget = null
        runCatching { texture?.release() }; texture = null
        if(display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if(preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, preview)
            if(encoder != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoder)
            if(context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            // Android counts display references; this drops only the one taken in open().
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY; context = EGL14.EGL_NO_CONTEXT; config = null
        encoder = EGL14.EGL_NO_SURFACE; preview = EGL14.EGL_NO_SURFACE; current = EGL14.EGL_NO_SURFACE
        program = 0; textureId = 0
    }

    private fun use(surface: EGLSurface) {
        if(surface == EGL14.EGL_NO_SURFACE) throw failure("no encoder surface")
        if(current == surface) return
        if(!EGL14.eglMakeCurrent(display, surface, surface, context)) { current = EGL14.EGL_NO_SURFACE; throw failure("make current") }
        current = surface
    }

    private fun paint(x: Int, y: Int, width: Int, height: Int, turn: FloatArray) {
        GLES20.glViewport(x, y, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniformMatrix4fv(matrixAt, 1, false, matrix, 0)
        GLES20.glUniform4f(turnAt, turn[0], turn[1], turn[2], turn[3])
        GLES20.glEnableVertexAttribArray(positionAt)
        GLES20.glVertexAttribPointer(positionAt, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun link(): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val status = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            if(id == 0 || status[0] == 0) throw failure("shader")
            return id
        }
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(id, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        if(id == 0 || status[0] == 0) throw failure("program")
        return id
    }

    private fun failure(step: String) = IllegalStateException("camera renderer $step egl=0x${Integer.toHexString(EGL14.eglGetError())}")

    private companion object {
        /**
         * `aPosition * 0.5` is the centred output coordinate. [LiveCameraPolicy.transform] (uTurn, row
         * major) turns and crops it first; the `SurfaceTexture` matrix is applied last because it
         * expects coordinates of the natural-pose image in 0..1.
         */
        const val VERTEX = "attribute vec2 aPosition;\nuniform mat4 uMatrix;\nuniform vec4 uTurn;\nvarying vec2 vTexture;\n" +
            "void main() {\n  gl_Position = vec4(aPosition, 0.0, 1.0);\n  vec2 c = aPosition * 0.5;\n" +
            "  vec2 t = vec2(uTurn.x * c.x + uTurn.y * c.y, uTurn.z * c.x + uTurn.w * c.y) + 0.5;\n" +
            "  vTexture = (uMatrix * vec4(t, 0.0, 1.0)).xy;\n}\n"
        const val FRAGMENT = "#extension GL_OES_EGL_image_external : require\nprecision mediump float;\n" +
            "uniform samplerExternalOES uTexture;\nvarying vec2 vTexture;\nvoid main() { gl_FragColor = texture2D(uTexture, vTexture); }\n"
    }
}
