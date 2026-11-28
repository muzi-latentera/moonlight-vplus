package com.limelight

import android.content.Context
import android.content.Intent

/**
 * CreteOS build only: when a stream ends, hand CreteOS the whole-stream averages it shows as
 * "Last measured Moonlight stream" on the game page (Windows reads the same numbers from Moonlight).
 * Only CreteOS can receive it (signature permission); nothing leaves the device.
 */
internal object CreteStreamReport {
    const val ACTION = "io.latent.creteos.action.MOONLIGHT_STREAM_STATS"
    const val PERMISSION = "io.latent.creteos.permission.STREAM_STATS"
    private const val CRETEOS = "io.latent.creteos"

    fun send(
        context: Context,
        incomingFps: Float,
        renderedFps: Float,
        rttMs: Int?,
        networkFrameLossPercent: Float?,
        terminationCode: Int?,
        appName: String? = null,
    ) {
        if (!BuildConfig.CRETE_BUILD) return
        if (!incomingFps.isFinite() || !renderedFps.isFinite() || incomingFps <= 0f) {
            LimeLog.info("CreteOS stream report skipped: no frames measured")
            return
        }
        val intent = Intent(ACTION).setPackage(CRETEOS)
            .putExtra("endedAt", System.currentTimeMillis() / 1000L)
            .putExtra("incomingFps", incomingFps)
            .putExtra("renderedFps", renderedFps)
        rttMs?.takeIf { it > 0 }?.let { intent.putExtra("networkRttMs", it) }
        networkFrameLossPercent?.takeIf { it.isFinite() && it >= 0f }?.let { intent.putExtra("networkFrameLossPercent", it) }
        terminationCode?.takeIf { it != 0 }?.let { intent.putExtra("terminationCode", it) }
        // CreteOS credits only its own game streams (MoonDeckStream), never a desktop stream started here.
        appName?.takeIf { it.isNotBlank() }?.let { intent.putExtra("appName", it) }
        runCatching { context.sendBroadcast(intent, PERMISSION) }
            .onSuccess { LimeLog.info("CreteOS stream report sent: ${incomingFps}/${renderedFps} fps, rtt ${rttMs}") }
            .onFailure { LimeLog.warning("CreteOS stream report failed: ${it.message}") }
    }
}
