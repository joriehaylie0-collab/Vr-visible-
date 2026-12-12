package app.visionos

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/**
 * Layers 1 + 2 of the system:
 *  1) passthrough: camera picture drawn to the screen
 *  2) one picture per eye with lens pre-distortion (barrel)
 * Frame-driven: draws only when the camera delivers a frame, and skips
 * frames when the ThermalGovernor asks for it.
 */
class StereoRenderer(
    private val view: GLSurfaceView,
    private val viewer: ViewerProfile,
    private val governor: ThermalGovernor,
    private val onTexture: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    @Volatile var camAspect: Float = 16f / 9f
    @Volatile var fps: Int = 0
        private set

    private var program = 0
    private var texId = 0
    private var st: SurfaceTexture? = null
    private val stMatrix = FloatArray(16)
    @Volatile private var frameReady = false
    private var frameCounter = 0
    private var w = 1
    private var h = 1

    private var fpsCount = 0
    private var fpsStamp = System.nanoTime()

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    private val vsrc = """
        attribute vec2 aPos;
        varying vec2 vUv;
        void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
    """.trimIndent()

    private val fsrc = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES uTex;
        uniform mat4 uST;
        uniform mat2 uRot;
        uniform vec2 uScale;
        uniform vec2 uFlip;
        uniform vec2 uShift;
        uniform float uK1;
        uniform float uK2;
        varying vec2 vUv;
        void main() {
            vec2 p = vUv * 2.0 - 1.0;
            float r2 = dot(p, p);
            vec2 q = p * (1.0 + uK1 * r2 + uK2 * r2 * r2);
            if (abs(q.x) > 1.0 || abs(q.y) > 1.0) { gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
            vec2 c = uRot * (q * uFlip * uScale) * 0.5 + vec2(0.5) + uShift;
            vec2 t = (uST * vec4(c, 0.0, 1.0)).xy;
            gl_FragColor = texture2D(uTex, t);
        }
    """.trimIndent()

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        program = link(compile(GLES20.GL_VERTEX_SHADER, vsrc), compile(GLES20.GL_FRAGMENT_SHADER, fsrc))
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        texId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        st = SurfaceTexture(texId).also {
            it.setOnFrameAvailableListener(this)
            onTexture(it)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { w = width; h = height }

    override fun onFrameAvailable(s: SurfaceTexture?) {
        frameReady = true
        view.requestRender()
    }

    override fun onDrawFrame(gl: GL10?) {
        val tex = st ?: return
        if (frameReady) {
            frameReady = false
            tex.updateTexImage()          // always consume, even if we skip drawing
            tex.getTransformMatrix(stMatrix)
        } else return

        frameCounter++
        if (frameCounter % governor.frameSkip != 0) return

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)

        val eyeAspect = (w / 2f) / h
        val sx: Float; val sy: Float
        if (eyeAspect < camAspect) { sx = eyeAspect / camAspect; sy = 1f } else { sx = 1f; sy = camAspect / eyeAspect }

        val a = Math.toRadians(90.0 * viewer.rotationSteps)
        val c = cos(a).toFloat(); val s = sin(a).toFloat()

        GLES20.glUniform1i(loc("uTex"), 0)
        GLES20.glUniformMatrix4fv(loc("uST"), 1, false, stMatrix, 0)
        GLES20.glUniformMatrix2fv(loc("uRot"), 1, false, floatArrayOf(c, s, -s, c), 0)
        GLES20.glUniform2f(loc("uScale"), sx, sy)
        GLES20.glUniform2f(loc("uFlip"), if (viewer.flipX) -1f else 1f, if (viewer.flipY) -1f else 1f)
        GLES20.glUniform1f(loc("uK1"), viewer.k1)
        GLES20.glUniform1f(loc("uK2"), viewer.k2)

        val pos = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)

        // left eye, then right eye
        GLES20.glViewport(0, 0, w / 2, h)
        GLES20.glUniform2f(loc("uShift"), viewer.ipdShift, 0f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glViewport(w / 2, 0, w / 2, h)
        GLES20.glUniform2f(loc("uShift"), -viewer.ipdShift, 0f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        fpsCount++
        val now = System.nanoTime()
        if (now - fpsStamp >= 1_000_000_000L) { fps = fpsCount; fpsCount = 0; fpsStamp = now }
    }

    private fun loc(name: String) = GLES20.glGetUniformLocation(program, name)

    private fun compile(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "Shader error: " + GLES20.glGetShaderInfoLog(sh) }
        return sh
    }

    private fun link(v: Int, f: Int): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        return p
    }
}
