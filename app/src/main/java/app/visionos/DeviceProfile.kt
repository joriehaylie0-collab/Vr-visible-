package app.visionos

import android.app.ActivityManager
import android.content.Context
import android.os.Build

enum class Tier { LOW, MID, HIGH }

/**
 * Describes what THIS phone can handle. Everything that depends on the
 * hardware (camera size, fps, quality) is decided here, never hard-coded
 * for one phone. Add new rules here to support more devices.
 */
data class DeviceProfile(
    val model: String,
    val soc: String,
    val ramGb: Float,
    val cores: Int,
    val tier: Tier,
    val camWidth: Int,
    val camHeight: Int,
    val camFps: Int,
    val supported: Boolean,
    val notes: List<String>
) {
    companion object {
        fun detect(ctx: Context): DeviceProfile {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val ramGb = mi.totalMem / 1_000_000_000f // reported a bit below the box number
            val cores = Runtime.getRuntime().availableProcessors()
            val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
            val notes = mutableListOf<String>()

            // 6 GB phones report about 5.5 GB, 8 GB phones about 7.4 GB.
            val supported = ramGb >= 5.4f && Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
            val tier = when {
                ramGb >= 7.0f && cores >= 8 -> Tier.HIGH
                ramGb >= 5.4f -> Tier.MID
                else -> Tier.LOW
            }
            if (!supported) notes += "Below the planned minimum (6 GB RAM, 64-bit)."

            // Passthrough resolution is the first heat lever. Start modest on every tier.
            val (w, h) = when (tier) {
                Tier.HIGH, Tier.MID -> 1280 to 720
                Tier.LOW -> 960 to 540
            }
            return DeviceProfile(
                model = "${Build.MANUFACTURER} ${Build.MODEL}",
                soc = soc, ramGb = ramGb, cores = cores, tier = tier,
                camWidth = w, camHeight = h, camFps = 30,
                supported = supported, notes = notes
            )
        }
    }
}

/**
 * Describes the VR viewer (the plastic headset), NOT the phone.
 * Different viewers have different lenses, so these values must be
 * adjustable. Defaults are typical Cardboard-style numbers.
 */
data class ViewerProfile(
    var k1: Float = 0.34f,       // lens distortion coefficients
    var k2: Float = 0.55f,
    var ipdShift: Float = 0.0f,  // moves each eye image sideways (fine tune)
    var rotationSteps: Int = 0,  // 0..3 = 0/90/180/270 degrees (camera orientation)
    var flipX: Boolean = false,
    var flipY: Boolean = false
)
