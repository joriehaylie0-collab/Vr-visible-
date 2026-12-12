package app.visionos

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/** Opens the back camera and streams frames into a SurfaceTexture (passthrough). */
class CameraSource(private val ctx: Context, private val profile: DeviceProfile) {
    private val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null

    @Volatile var size: Size = Size(profile.camWidth, profile.camHeight)
        private set
    var onError: ((String) -> Unit)? = null

    private fun pickBackCamera(): String? =
        manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }

    private fun pickSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val sizes = map.getOutputSizes(SurfaceTexture::class.java).toList()
        val wide = sizes.filter { abs(it.width.toFloat() / it.height - 16f / 9f) < 0.02f }
        val pool = if (wide.isNotEmpty()) wide else sizes
        return pool.minByOrNull {
            abs(it.width - profile.camWidth) + abs(it.height - profile.camHeight)
        } ?: Size(profile.camWidth, profile.camHeight)
    }

    @SuppressLint("MissingPermission")
    fun start(texture: SurfaceTexture) {
        val id = pickBackCamera() ?: return onError?.invoke("No back camera") ?: Unit
        val chars = manager.getCameraCharacteristics(id)
        size = pickSize(chars)
        texture.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(texture)

        thread = HandlerThread("camera").also { it.start() }
        handler = Handler(thread!!.looper)

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                            ranges?.firstOrNull { it == Range(profile.camFps, profile.camFps) }?.let {
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                            }
                        }.build()
                        s.setRepeatingRequest(req, null, handler)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        onError?.invoke("Camera session failed")
                    }
                }, handler)
            }
            override fun onDisconnected(camera: CameraDevice) { camera.close() }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close(); onError?.invoke("Camera error $error")
            }
        }, handler)
    }

    fun stop() {
        session?.close(); session = null
        device?.close(); device = null
        thread?.quitSafely(); thread = null; handler = null
    }
}
