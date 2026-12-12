package app.visionos

import android.content.Context
import android.os.PowerManager

/**
 * Watches the phone's heat state and tells the renderer how much work to skip.
 * Heat is the real limit of this kind of system, so every heavy layer added
 * later (tracking, hands, voice) should read `frameSkip` / `level` from here.
 */
class ThermalGovernor(ctx: Context) {
    private val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager

    @Volatile var status: Int = PowerManager.THERMAL_STATUS_NONE
        private set

    /** 1 = draw every frame, 2 = every second frame, ... */
    val frameSkip: Int
        get() = when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 3
            status >= PowerManager.THERMAL_STATUS_MODERATE -> 2
            else -> 1
        }

    val label: String
        get() = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "none"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
            else -> "emergency"
        }

    private val listener = PowerManager.OnThermalStatusChangedListener { status = it }

    fun start() {
        status = pm.currentThermalStatus
        pm.addThermalStatusListener(listener)
    }

    fun stop() = pm.removeThermalStatusListener(listener)
}
