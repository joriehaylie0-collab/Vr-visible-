package app.visionos

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.view.View
import android.widget.Toast

/**
 * Step 1: passthrough + stereo + thermal watch.
 * Volume keys help you calibrate on any phone/viewer without rebuilding:
 *   Volume Up   -> rotate camera 90 degrees (use until the room looks upright)
 *   Volume Down -> flip horizontally, then vertically (cycles)
 */
class MainActivity : Activity() {
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: StereoRenderer
    private lateinit var profile: DeviceProfile
    private lateinit var camera: CameraSource
    private lateinit var governor: ThermalGovernor
    private val viewer = ViewerProfile()
    private var flipState = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        profile = DeviceProfile.detect(this)
        governor = ThermalGovernor(this)
        camera = CameraSource(this, profile)
        camera.onError = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } }

        glView = GLSurfaceView(this).apply { setEGLContextClientVersion(2) }
        renderer = StereoRenderer(glView, viewer, governor) { texture ->
            // runs on the GL thread once the texture exists
            if (hasCameraPermission()) startCamera(texture) else pendingTexture = texture
        }
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        setContentView(glView)

        val tip = if (profile.supported) "" else "\nBelow planned minimum."
        Toast.makeText(
            this,
            "${profile.model} | ${profile.soc} | ${"%.1f".format(profile.ramGb)} GB | ${profile.tier}$tip",
            Toast.LENGTH_LONG
        ).show()

        if (!hasCameraPermission()) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private var pendingTexture: android.graphics.SurfaceTexture? = null

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startCamera(texture: android.graphics.SurfaceTexture) {
        camera.start(texture)
        renderer.camAspect = camera.size.width.toFloat() / camera.size.height
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (hasCameraPermission()) {
            pendingTexture?.let { t -> glView.queueEvent { startCamera(t) } }
        } else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> {
            viewer.rotationSteps = (viewer.rotationSteps + 1) % 4
            Toast.makeText(this, "rotation ${viewer.rotationSteps * 90}", Toast.LENGTH_SHORT).show(); true
        }
        KeyEvent.KEYCODE_VOLUME_DOWN -> {
            flipState = (flipState + 1) % 4
            viewer.flipX = flipState and 1 != 0
            viewer.flipY = flipState and 2 != 0
            Toast.makeText(this, "flipX=${viewer.flipX} flipY=${viewer.flipY}", Toast.LENGTH_SHORT).show(); true
        }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        governor.start()
        glView.onResume()
    }

    override fun onPause() {
        governor.stop()
        camera.stop()
        glView.onPause()
        super.onPause()
    }
}
