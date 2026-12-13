package app.visionos

import android.app.Activity
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import java.util.EnumSet
import kotlin.math.abs

/**
 * Layer 3 of the system: where is the head?
 * Wraps ARCore (6DoF tracking). Everything is switched OFF except what we need,
 * because heat is the real limit: no plane detection, no depth, no light estimation.
 * If ARCore is missing or the phone is not certified, `session` stays null and the
 * app falls back to step-1 mode (passthrough only).
 */
class ArTracker(private val activity: Activity, private val profile: DeviceProfile) {
    var session: Session? = null
        private set
    @Volatile var statusMessage: String = ""
        private set
    private var installRequested = false

    /** True when a session exists. May ask Google Play to install/update ARCore. */
    fun ensureSession(): Boolean {
        if (session != null) return true
        return try {
            val status = ArCoreApk.getInstance().requestInstall(activity, !installRequested)
            if (status == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                installRequested = true
                statusMessage = "Installing ARCore..."
                false
            } else {
                session = create()
                true
            }
        } catch (e: Exception) {
            statusMessage = "ARCore unavailable: ${e.javaClass.simpleName}"
            false
        }
    }

    private fun create(): Session {
        val s = Session(activity)

        // pick a 30 fps camera config closest to the size our DeviceProfile wants
        val filter = CameraConfigFilter(s)
            .setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
        val best = s.getSupportedCameraConfigs(filter).minByOrNull {
            abs(it.imageSize.width - profile.camWidth) + abs(it.imageSize.height - profile.camHeight)
        }
        if (best != null) s.setCameraConfig(best)

        val cfg = Config(s)
        cfg.setUpdateMode(Config.UpdateMode.BLOCKING)          // paces rendering to camera frames
        cfg.setFocusMode(Config.FocusMode.AUTO)
        cfg.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED)
        cfg.setLightEstimationMode(Config.LightEstimationMode.DISABLED)
        cfg.setDepthMode(Config.DepthMode.DISABLED)
        cfg.setInstantPlacementMode(Config.InstantPlacementMode.DISABLED)
        s.configure(cfg)
        return s
    }

    fun resume(): Boolean {
        val s = session ?: return false
        return try {
            s.resume()
            true
        } catch (e: CameraNotAvailableException) {
            statusMessage = "Camera is busy"
            s.close()
            session = null
            false
        }
    }

    fun pause() {
        session?.pause()
    }

    fun close() {
        session?.close()
        session = null
    }
}
