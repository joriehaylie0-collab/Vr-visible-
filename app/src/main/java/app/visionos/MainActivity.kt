package app.visionos

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast

/**
 * Step 2: head tracking + a window that stays in the room.
 *   Volume Up   -> put the window in front of you again (recenter)
 *   Volume Down -> flip the picture (only needed if the picture is upside down / mirrored)
 * Without ARCore the app still runs in step-1 mode (passthrough only).
 */
class MainActivity : Activity() {
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: StereoRenderer
    private lateinit var profile: DeviceProfile
    private lateinit var camera: CameraSource
    private lateinit var governor: ThermalGovernor
    private lateinit var ar: ArTracker
    private val viewer = ViewerProfile()
    private var flipState = 0
    private var rendererSet = false
    private var resumed = false
    private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        profile = DeviceProfile.detect(this)
        governor = ThermalGovernor(this)
        camera = CameraSource(this, profile)
        camera.onError = { msg -> runOnUiThread { toast(msg) } }
        ar = ArTracker(this, profile)

        glView = GLSurfaceView(this).apply { setEGLContextClientVersion(2) }
        renderer = StereoRenderer(glView, viewer, governor, ar, ::currentRotation) { texture ->
            // GL thread, only used when ARCore is not available
            camera.start(texture)
            renderer.camAspect = camera.size.width.toFloat() / camera.size.height
        }
        setContentView(glView)

        toast("${profile.model} | ${profile.soc} | ${"%.1f".format(profile.ramGb)} GB | ${profile.tier}")
    }

    @Suppress("DEPRECATION")
    private fun currentRotation(): Int = windowManager.defaultDisplay.rotation

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startPipeline() {
        if (running) return
        val arOk = ar.ensureSession() && ar.resume()
        if (!arOk && ar.statusMessage.isNotEmpty()) toast(ar.statusMessage)
        if (!rendererSet) {
            glView.setRenderer(renderer)
            rendererSet = true
        }
        // with ARCore the camera frames pace the loop; without it we draw when a frame arrives
        glView.renderMode =
            if (arOk) GLSurfaceView.RENDERMODE_CONTINUOUSLY else GLSurfaceView.RENDERMODE_WHEN_DIRTY
        glView.onResume()
        running = true
        toast(if (arOk) "ARCore tracking: ON" else "ARCore tracking: OFF (passthrough only)")
    }

    private fun stopPipeline() {
        if (!running) return
        running = false
        camera.stop()
        ar.pause()
        glView.onPause()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        governor.start()
        if (hasCameraPermission()) startPipeline()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (hasCameraPermission()) { if (resumed) startPipeline() }
        else toast("Camera permission is required")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> {
            renderer.recenter = true
            toast("recenter"); true
        }
        KeyEvent.KEYCODE_VOLUME_DOWN -> {
            flipState = (flipState + 1) % 4
            viewer.flipX = flipState and 1 != 0
            viewer.flipY = flipState and 2 != 0
            toast("flipX=${viewer.flipX} flipY=${viewer.flipY}"); true
        }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        resumed = false
        governor.stop()
        stopPipeline()
        super.onPause()
    }

    override fun onDestroy() {
        ar.close()
        super.onDestroy()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
