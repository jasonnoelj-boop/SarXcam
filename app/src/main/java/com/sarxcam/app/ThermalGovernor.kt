package com.sarxcam.app

import android.content.Context
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.Executors

/**
 * Watches the phone's thermal state and tells the live portrait pipeline how hard it may work.
 * Normal: depth refresh ~1.6x/s. Warm: ~1x/s. Hot: ~0.5x/s and fewer bokeh samples. Critical: depth frozen.
 */
object ThermalGovernor {
    private const val TAG = "SarXcamThermal"

    /** Minimum gap between live depth runs. */
    @Volatile var depthIntervalMs = 600L
        private set
    /** 0 = full quality, 1 = reduced, 2 = minimal. The GL pass reads this to drop bokeh samples. */
    @Volatile var level = 0
        private set
    @Volatile var statusName = "NONE"
        private set

    private var registered = false

    fun start(ctx: Context) {
        if (registered) return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        apply(pm.currentThermalStatus)
        pm.addThermalStatusListener(Executors.newSingleThreadExecutor()) { apply(it) }
        registered = true
    }

    private fun apply(status: Int) {
        when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> { depthIntervalMs = 4000; level = 2; statusName = "CRITICAL" }
            status >= PowerManager.THERMAL_STATUS_SEVERE -> { depthIntervalMs = 2000; level = 2; statusName = "SEVERE" }
            status >= PowerManager.THERMAL_STATUS_MODERATE -> { depthIntervalMs = 1000; level = 1; statusName = "MODERATE" }
            status >= PowerManager.THERMAL_STATUS_LIGHT -> { depthIntervalMs = 800; level = 0; statusName = "LIGHT" }
            else -> { depthIntervalMs = 600; level = 0; statusName = "NONE" }
        }
        Log.i(TAG, "thermal status=$statusName -> depth every ${depthIntervalMs}ms, quality level=$level")
    }
}
