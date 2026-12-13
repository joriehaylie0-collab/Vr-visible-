package app.visionos

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.google.ar.core.Anchor
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Layers 1-4 of the system, step 2 version:
 *  1) passthrough (camera picture)
 *  2) one picture per eye, with lens pre-distortion
 *  3) head tracking from ARCore (when available)
 *  4) a window (panel) that stays where you put it in the room
 *
 * Every frame:  scene -> offscreen texture (both eyes) -> distortion pass -> screen.
 * The offscreen texture shrinks when the phone gets hot.
 * If ARCore is not available, it runs in step-1 mode (passthrough only, no panel).
 */
class StereoRenderer(
    private val view: GLSurfaceView,
    private val viewer: ViewerProfile,
    private val governor: ThermalGovernor,
    private val ar: ArTracker,
    private val displayRotation: () -> Int,
    private val onFallbackTexture: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    // ---- settings you can tune ----
    @Volatile var camAspect: Float = 16f / 9f   // only used in fallback mode
    @Volatile var recenter: Boolean = false     // set true to put the panel in front of you again
    var eyeSeparation: Float = 0.063f           // metres between the two eyes
    var panelDistance: Float = 1.5f             // metres in front of you when placed
    @Volatile var fps: Int = 0
        private set
    @Volatile var tracking: Boolean = false
        private set

    // ---- GL objects ----
    private var camProg = 0
    private var objProg = 0
    private var distProg = 0
    private var camTex = 0
    private var fbo = 0
    private var fboTex = 0
    private var fboW = 0
    private var fboH = 0
    private var w = 1
    private var h = 1
    private var geometryDirty = true
    private var texBound = false

    // ---- fallback camera (no ARCore) ----
    private var st: SurfaceTexture? = null
    @Volatile private var frameReady = false
    private val stMatrix = FloatArray(16)

    // ---- per-frame data ----
    private val camM = FloatArray(16)   // maps eye picture coords -> camera texture coords
    private val viewM = FloatArray(16)
    private val projM = FloatArray(16)
    private val model = FloatArray(16)
    private val eyeView = FloatArray(16)
    private val tmp = FloatArray(16)
    private val mvp = FloatArray(16)
    private val shift = FloatArray(16)
    private val texPts = FloatArray(6)
    private var hasPanel = false
    private var anchor: Anchor? = null

    private var fpsCount = 0
    private var fpsStamp = System.nanoTime()

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    // ------------------------------------------------------------------ shaders
    private val vsCam = """
        attribute vec2 aPos;
        varying vec2 vV;
        void main() {
            vV = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);
            gl_Position = vec4(aPos, 0.0, 1.0);
        }
    """.trimIndent()

    private val fsCam = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES uTex;
        uniform mat4 uM;
        uniform vec2 uFlip;
        varying vec2 vV;
        void main() {
            vec2 v = mix(vV, 1.0 - vV, uFlip);
            vec2 t = (uM * vec4(v, 0.0, 1.0)).xy;
            gl_FragColor = texture2D(uTex, t);
        }
    """.trimIndent()

    private val vsObj = """
        uniform mat4 uMVP;
        attribute vec2 aPos;
        varying vec2 vP;
        void main() {
            vP = aPos;
            gl_Position = uMVP * vec4(aPos, 0.0, 1.0);
        }
    """.trimIndent()

    // a simple test window: dark glass, grid, bright border
    private val fsObj = """
        precision mediump float;
        varying vec2 vP;
        void main() {
            vec2 a = abs(vP);
            float border = step(0.95, max(a.x, a.y));
            vec2 g = fract((vP * 0.5 + 0.5) * vec2(16.0, 9.0));
            float grid = step(0.96, max(g.x, g.y));
            vec3 col = vec3(0.07, 0.09, 0.16) + vec3(0.10, 0.20, 0.40) * grid;
            col = mix(col, vec3(0.20, 0.80, 1.00), border);
            gl_FragColor = vec4(col, 0.88);
        }
    """.trimIndent()

    private val vsDist = """
        attribute vec2 aPos;
        varying vec2 vUv;
        void main() {
            vUv = aPos * 0.5 + 0.5;
            gl_Position = vec4(aPos, 0.0, 1.0);
        }
    """.trimIndent()

    private val fsDist = """
        precision mediump float;
        uniform sampler2D uTex;
        uniform float uRegion;
        uniform float uShift;
        uniform float uK1;
        uniform float uK2;
        varying vec2 vUv;
        void main() {
            vec2 p = vUv * 2.0 - 1.0;
            float r2 = dot(p, p);
            vec2 q = p * (1.0 + uK1 * r2 + uK2 * r2 * r2);
            if (abs(q.x) > 1.0 || abs(q.y) > 1.0) { gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
            vec2 uv = q * 0.5 + 0.5;
            uv.x = clamp(uv.x + uShift, 0.0, 1.0) * 0.5 + uRegion;
            gl_FragColor = texture2D(uTex, uv);
        }
    """.trimIndent()

    // ------------------------------------------------------------------ lifecycle
    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        camProg = link(compile(GLES20.GL_VERTEX_SHADER, vsCam), compile(GLES20.GL_FRAGMENT_SHADER, fsCam))
        objProg = link(compile(GLES20.GL_VERTEX_SHADER, vsObj), compile(GLES20.GL_FRAGMENT_SHADER, fsObj))
        distProg = link(compile(GLES20.GL_VERTEX_SHADER, vsDist), compile(GLES20.GL_FRAGMENT_SHADER, fsDist))

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        camTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // the GL context was (re)created: old GL objects are gone
        fbo = 0; fboTex = 0; fboW = 0; fboH = 0
        texBound = false
        geometryDirty = true

        if (ar.session == null) {
            st = SurfaceTexture(camTex).also {
                it.setOnFrameAvailableListener(this)
                onFallbackTexture(it)
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width; h = height
        geometryDirty = true
    }

    override fun onFrameAvailable(s: SurfaceTexture?) {
        frameReady = true
        view.requestRender()
    }

    override fun onDrawFrame(gl: GL10?) {
        ensureFbo()
        val s = ar.session
        val ok = if (s != null) updateAr(s) else updateFallback()
        if (!ok) return

        drawScene()
        drawDistorted()

        fpsCount++
        val now = System.nanoTime()
        if (now - fpsStamp >= 1_000_000_000L) { fps = fpsCount; fpsCount = 0; fpsStamp = now }
    }

    // ------------------------------------------------------------------ per-frame updates
    /** Offscreen texture size follows the heat: smaller when the phone is hot. */
    private fun ensureFbo() {
        if (w <= 1 || h <= 1) return
        val scale = if (governor.frameSkip > 1) 0.7f else 1f
        val fw = ((w * scale).toInt() / 2) * 2
        val fh = (h * scale).toInt()
        if (fbo == 0 || fw != fboW || fh != fboH) {
            makeFbo(fw, fh)
            fboW = fw; fboH = fh
            geometryDirty = true
        }
    }

    private fun updateAr(s: Session): Boolean {
        if (fboW <= 0) return false
        if (geometryDirty) {
            s.setDisplayGeometry(displayRotation(), fboW / 2, fboH)
            geometryDirty = false
        }
        if (!texBound) {
            s.setCameraTextureName(camTex)
            texBound = true
        }
        val frame = try { s.update() } catch (e: CameraNotAvailableException) { return false }

        // where do the corners of one eye picture land in the camera texture?
        frame.transformCoordinates2d(
            Coordinates2d.VIEW_NORMALIZED, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            Coordinates2d.TEXTURE_NORMALIZED, texPts
        )
        val t00x = texPts[0]; val t00y = texPts[1]
        System.arraycopy(floatArrayOf(
            texPts[2] - t00x, texPts[3] - t00y, 0f, 0f,
            texPts[4] - t00x, texPts[5] - t00y, 0f, 0f,
            0f, 0f, 1f, 0f,
            t00x, t00y, 0f, 1f
        ), 0, camM, 0, 16)

        val camera = frame.camera
        tracking = camera.trackingState == TrackingState.TRACKING
        hasPanel = false
        if (tracking) {
            camera.getViewMatrix(viewM, 0)
            camera.getProjectionMatrix(projM, 0, 0.05f, 50f)
            if (anchor == null || recenter) {
                recenter = false
                anchor?.detach()
                val pose = camera.displayOrientedPose.compose(Pose.makeTranslation(0f, 0f, -panelDistance))
                anchor = s.createAnchor(pose)
            }
            val a = anchor
            if (a != null && a.trackingState == TrackingState.TRACKING) {
                a.pose.toMatrix(model, 0)
                Matrix.scaleM(model, 0, 0.32f, 0.18f, 1f)   // 64 x 36 cm window
                hasPanel = true
            }
        }
        return true
    }

    private fun updateFallback(): Boolean {
        if (!frameReady || fboW <= 0) return false
        frameReady = false
        val t = st ?: return false
        t.updateTexImage()
        t.getTransformMatrix(stMatrix)

        val eyeAspect = (fboW / 2f) / fboH
        val sx: Float; val sy: Float
        if (eyeAspect < camAspect) { sx = eyeAspect / camAspect; sy = 1f } else { sx = 1f; sy = camAspect / eyeAspect }
        val crop = floatArrayOf(
            sx, 0f, 0f, 0f,
            0f, -sy, 0f, 0f,
            0f, 0f, 1f, 0f,
            0.5f - 0.5f * sx, 0.5f + 0.5f * sy, 0f, 1f
        )
        Matrix.multiplyMM(camM, 0, stMatrix, 0, crop, 0)
        hasPanel = false
        tracking = false
        return true
    }

    // ------------------------------------------------------------------ drawing
    private fun drawScene() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glViewport(0, 0, fboW, fboH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val ew = fboW / 2
        for (eye in 0..1) {
            GLES20.glViewport(eye * ew, 0, ew, fboH)
            drawCamera()
            if (hasPanel) drawPanel(eye)
        }
    }

    private fun drawCamera() {
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(camProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glUniform1i(loc(camProg, "uTex"), 0)
        GLES20.glUniformMatrix4fv(loc(camProg, "uM"), 1, false, camM, 0)
        GLES20.glUniform2f(loc(camProg, "uFlip"), if (viewer.flipX) 1f else 0f, if (viewer.flipY) 1f else 0f)
        drawQuad(camProg)
    }

    private fun drawPanel(eye: Int) {
        // left eye sits to the left of the head centre, right eye to the right
        val dx = if (eye == 0) eyeSeparation / 2f else -eyeSeparation / 2f
        Matrix.setIdentityM(shift, 0)
        Matrix.translateM(shift, 0, dx, 0f, 0f)
        Matrix.multiplyMM(eyeView, 0, shift, 0, viewM, 0)
        Matrix.multiplyMM(tmp, 0, eyeView, 0, model, 0)
        Matrix.multiplyMM(mvp, 0, projM, 0, tmp, 0)

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(objProg)
        GLES20.glUniformMatrix4fv(loc(objProg, "uMVP"), 1, false, mvp, 0)
        drawQuad(objProg)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawDistorted() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(distProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glUniform1i(loc(distProg, "uTex"), 0)
        GLES20.glUniform1f(loc(distProg, "uK1"), viewer.k1)
        GLES20.glUniform1f(loc(distProg, "uK2"), viewer.k2)
        for (eye in 0..1) {
            GLES20.glViewport(eye * (w / 2), 0, w / 2, h)
            GLES20.glUniform1f(loc(distProg, "uRegion"), if (eye == 0) 0f else 0.5f)
            GLES20.glUniform1f(loc(distProg, "uShift"), if (eye == 0) viewer.ipdShift else -viewer.ipdShift)
            drawQuad(distProg)
        }
    }

    private fun drawQuad(prog: Int) {
        val pos = GLES20.glGetAttribLocation(prog, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    // ------------------------------------------------------------------ GL helpers
    private fun makeFbo(fw: Int, fh: Int) {
        if (fbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0)
        }
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        fboTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, fw, fh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun loc(prog: Int, name: String) = GLES20.glGetUniformLocation(prog, name)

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
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        return p
    }
}
