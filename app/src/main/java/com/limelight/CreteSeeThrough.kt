package com.limelight

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup

/**
 * CreteOS build: a stream CreteOS started belongs to CreteOS's launch cover until CreteOS has confirmed the game.
 *
 * - **See-through until the first video frame**, so CreteOS's own cover (in the CreteOS window beneath) is all the
 *   player sees, as with the built-in GeForce NOW. Before this, a dark screen with "Starting RTSP handshake…" sat between
 *   CreteOS's cover and the game for about 4 s (13 Dec, S25, Onimusha). After that frame the stream itself shows
 *   CreteOS's cover until the game is up: CreteOS draws it on the gaming PC (host_presentation.py).
 * - **Holding B (or Back/Esc) for 1.2 s cancels** for as long as CreteOS shows its cover (it is asked once a second), as
 *   on CreteOS's own cover: CreteOS cancels the launch (the PC launch and the stream end, and this window closes with
 *   them). On the PC the cover is only a picture, so before this a held B went to the PC and nothing cancelled (13 Dec,
 *   S25). While nothing of this window shows, it takes every button; once the stream shows, buttons still reach the PC
 *   (Steam's dialogs stay usable through CreteOS's cover there) and only a long B hold is watched. If CreteOS cannot
 *   cancel while nothing of this window shows, the window closes itself.
 *
 * See-through needs Activity.setTranslucent (Android 11+); on older versions the window is opaque from the start
 * (Theme.CreteStream), and only the buttons stay with the cover.
 */
internal class CreteSeeThrough(private val activity: Activity) {
    /** See-through: nothing of this window shows yet. */
    var active = false
        private set
    /** CreteOS's launch cover is up (see-through or drawn on the PC): a long B hold cancels the launch. */
    private var covered = false
    /** Nothing of this window shows yet: every button and stick is the cover's. */
    val blocksInput: Boolean get() = active

    private val handler = Handler(Looper.getMainLooper())
    private val content: View get() = activity.findViewById(android.R.id.content)
    private val cancelHold = Runnable { if (active || covered) cancel() }
    /** A stream that never draws (a decoder or connection failure with its own dialog) must not stay invisible. */
    private val safety = Runnable { end() }
    /** CreteOS gives up on an unconfirmed game after 3 minutes (MoonDeckExitGate); never hold the buttons longer. */
    private val coverSafety = Runnable { uncover() }
    private val askCover = Runnable { askCreteOsCover() }
    private var windowBackground: Drawable? = null
    private var lastKey = ""

    /** [creteStart]: CreteOS started this stream and its cover is beneath. Otherwise the window turns opaque now. */
    fun begin(creteStart: Boolean) {
        LimeLog.info("CreteOS cover: begin (CreteOS start: $creteStart)")
        if (!creteStart) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.setTranslucent(false)
            return
        }
        covered = true
        handler.postDelayed(askCover, ASK_EVERY_MS)
        handler.postDelayed(coverSafety, COVER_SAFETY_MS)
        // Only a window whose theme is see-through (Theme.CreteStream, built into CreteOS) can show CreteOS beneath.
        // The separate CreteOS build of Moonlight keeps its opaque theme and its own cover (13 Dec review).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !isTranslucent(activity)) return
        active = true
        // The window background resolves to black on Samsung (DecorView: setWindowBackground ff000000) and hid
        // CreteOS's cover until the first frame (13 Dec, S25).
        windowBackground = activity.window.decorView.background
        activity.window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        content.alpha = 0f
        // A video surface ignores its parents' alpha. An opaque one also gets a black "Background" layer from Android
        // that no alpha hides, and it covered CreteOS's cover until the first frame (13 Dec, S25). A translucent
        // surface gets none; decoded video frames are opaque anyway. Set before the surface exists (onCreate).
        surfaces(content).forEach {
            it.holder.setFormat(PixelFormat.TRANSLUCENT)
            it.alpha = 0f
        }
        handler.postDelayed(safety, SAFETY_MS)
    }

    /** The first video frame is on screen (or the stream is going): show this window. */
    fun end() {
        if (!active) return
        LimeLog.info("CreteOS cover: first frame, the stream shows")
        active = false
        handler.removeCallbacks(safety)
        content.alpha = 1f
        surfaces(content).forEach { it.alpha = 1f }
        activity.window.setBackgroundDrawable(windowBackground ?: ColorDrawable(Color.BLACK))
        windowBackground = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.setTranslucent(false)
    }

    /** True when the key is taken here: everything but volume while nothing of this window shows. */
    fun onKey(event: KeyEvent): Boolean {
        if (!active && !covered) return false
        // One event can come twice: StreamView's pre-IME hand-off, then the activity's dispatch. Android reuses event
        // objects, so compare what the event says.
        val key = "${event.deviceId}/${event.keyCode}/${event.action}/${event.repeatCount}/${event.eventTime}"
        if (key == lastKey) return active
        lastKey = key
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> return false
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    LimeLog.info("CreteOS cover: B held (cancels at 1.2 s)")
                    handler.removeCallbacks(cancelHold)
                    handler.postDelayed(cancelHold, CANCEL_HOLD_MS)
                } else if (event.action == KeyEvent.ACTION_UP) handler.removeCallbacks(cancelHold)
            }
        }
        return active
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        active = false
        covered = false
    }

    private fun uncover() {
        if (!covered) return
        LimeLog.info("CreteOS cover: gone, the buttons go to the stream")
        covered = false
        handler.removeCallbacks(askCover)
        handler.removeCallbacks(coverSafety)
        handler.removeCallbacks(cancelHold)
    }

    private fun surfaces(view: View): List<SurfaceView> = when (view) {
        is SurfaceView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { surfaces(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** Ask CreteOS whether its launch cover is still up; RESULT_OK while it is. No answer counts as gone. */
    private fun askCreteOsCover() {
        if (!covered || activity.isFinishing) return
        val sent = runCatching {
            activity.sendOrderedBroadcast(Intent(ACTION_COVER).setPackage(CRETE_PACKAGE),
                CreteStreamReport.PERMISSION,
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        if (resultCode == Activity.RESULT_OK) handler.postDelayed(askCover, ASK_EVERY_MS)
                        else uncover()
                    }
                }, handler, Activity.RESULT_CANCELED, null, null)
        }.isSuccess
        if (!sent) uncover()
    }

    private fun cancel() {
        LimeLog.info("CreteOS cover: asking CreteOS to cancel the launch")
        val sent = runCatching {
            activity.sendOrderedBroadcast(Intent(ACTION_CANCEL_LAUNCH).setPackage(CRETE_PACKAGE),
                CreteStreamReport.PERMISSION,
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        if (resultCode == Activity.RESULT_OK) return
                        // CreteOS no longer has a launch to cancel. An invisible window closes; a showing stream stays.
                        if (active && !activity.isFinishing) activity.finish() else uncover()
                    }
                }, handler, Activity.RESULT_CANCELED, null, null)
        }.isSuccess
        if (!sent) {
            if (active && !activity.isFinishing) activity.finish() else uncover()
        }
    }

    companion object {
        /** Whether [activity]'s theme makes its window see-through (CreteOS's engine themes). */
        fun isTranslucent(activity: Activity): Boolean {
            val values = activity.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
            return try { values.getBoolean(0, false) } finally { values.recycle() }
        }

        /** CreteOS's cover: 1.2 s (Windows CANCEL_HOLD, launch_cover.rs). */
        private const val CANCEL_HOLD_MS = 1_200L
        /** The first frame comes seconds after this window opens (MoonDeckStream streams from the start). */
        private const val SAFETY_MS = 30_000L
        private const val ASK_EVERY_MS = 1_000L
        private const val COVER_SAFETY_MS = 200_000L
        private const val CRETE_PACKAGE = "io.latent.creteos"
        private const val ACTION_CANCEL_LAUNCH = "io.latent.creteos.action.CANCEL_LAUNCH"
        private const val ACTION_COVER = "io.latent.creteos.action.LAUNCH_COVER"
    }
}
