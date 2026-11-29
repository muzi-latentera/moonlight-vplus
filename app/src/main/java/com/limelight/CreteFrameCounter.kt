package com.limelight

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.limelight.binding.video.PerformanceInfo
import java.util.Locale
import kotlin.math.roundToInt

private const val LEVEL = "level"
private fun counterPrefs(context: Context) = context.getSharedPreferences("crete_frame_counter", Context.MODE_PRIVATE)

/** The CreteOS build exports this only to apps using the shared signing key. */
class CreteFrameCounterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "io.latent.creteos.action.FRAME_COUNTER" || !isOrderedBroadcast) return
        val prefs = counterPrefs(context)
        val requested = intent.getIntExtra(LEVEL, -1)
        if (requested in 0..2) prefs.edit().putInt(LEVEL, requested).apply()
        resultCode = prefs.getInt(LEVEL, 0)
    }
}

/** The counter belongs to the video Activity and never takes touch or controller focus. */
internal class CreteFrameCounter(activity: Activity) {
    private val prefs = counterPrefs(activity)
    @Volatile private var level = prefs.getInt(LEVEL, 0)
    @Volatile private var suppressed = false
    private val chip = TextView(activity).apply {
        fun dp(units: Int) = (units * resources.displayMetrics.density).roundToInt()
        textSize = 14f
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        setTextColor(Color.rgb(242, 239, 229))
        setPadding(dp(10), dp(4), dp(10), dp(4))
        background = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(0xeb0c0f14.toInt())
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
        activity.addContentView(this, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        ).apply { marginStart = dp(12); topMargin = dp(12) })
    }
    private val hide = Runnable { chip.visibility = View.GONE }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == LEVEL) {
            level = prefs.getInt(LEVEL, 0)
            if (level == 0) hide.run()
        }
    }

    init { prefs.registerOnSharedPreferenceChangeListener(preferenceListener) }

    fun setPictureInPicture(active: Boolean) {
        suppressed = active
        if (active) hide.run()
    }

    fun update(reading: PerformanceInfo) {
        val mode = level
        val fps = reading.renderedFps.takeIf { it.isFinite() && it in 1f..1000f } ?: return
        if (mode == 0 || suppressed) return
        val label = buildString {
            append(fps.roundToInt()).append(" FPS")
            if (mode == 2) {
                reading.onePercentLowFps.takeIf { it.isFinite() && it in 1f..1000f }
                    ?.let { append("  ·  1% ").append(it.roundToInt()) }
                reading.frameIntervalMs.takeIf { it.isFinite() && it > 0 }
                    ?.let { append("  ·  ").append(String.format(Locale.getDefault(), "%.1f ms", it)) }
            }
        }
        chip.post {
            if (level != mode || suppressed) return@post
            chip.text = label
            chip.visibility = View.VISIBLE
            chip.removeCallbacks(hide)
            chip.postDelayed(hide, 3_000L)
        }
    }

    fun close() {
        suppressed = true
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        chip.removeCallbacks(hide)
    }
}
