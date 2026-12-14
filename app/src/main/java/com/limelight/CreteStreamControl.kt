package com.limelight

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.limelight.binding.input.GyroAssistantMode
import com.limelight.nvstream.NvConnection

/**
 * CreteOS build: CreteOS's game menu lists this stream's settings and changes them, so they live in CreteOS's own
 * menu (owner, 13 Dec: streaming should feel like part of CreteOS, not another app). Same protocol as the GeForce
 * NOW engine's CreteEngineControl:
 *  - MSG_READ (1): reply carries "items" (one Bundle per setting) and "active".
 *  - MSG_PERFORM (2) with "item" and "direction" (-1, 0, 1): change one, then reply as for a read.
 * The service is exported only to holders of CreteOS's signature permission (io.latent.creteos.permission.STREAM_STATS).
 */
internal object CreteStreamControl {
    const val MSG_READ = 1
    const val MSG_PERFORM = 2

    /** The stream in front, set by Game while it streams. */
    @Volatile var game: Game? = null
    /** The last bitrate asked for, until the PC confirms it (conn.currentBitrate then catches up). */
    @Volatile private var requestedKbps: Int? = null
    /** The gaming PC refused a change during this stream (Sunshine without live bitrate answers 404). */
    @Volatile private var bitrateRefused = false

    private fun item(key: String, label: String, kind: String, value: String? = null, detail: String? = null,
                     on: Boolean = false, icon: String = "settings", closesMenu: Boolean = false) = Bundle().apply {
        putString("key", key); putString("label", label); putString("kind", kind); putString("value", value)
        putString("detail", detail); putBoolean("on", on); putString("icon", icon); putBoolean("closesMenu", closesMenu)
    }

    fun state(): Bundle = Bundle().apply {
        val current = game
        putBoolean("active", current != null && current.conn != null)
        putParcelableArrayList("items", ArrayList(runCatching { current?.let(::items) }.getOrNull().orEmpty()))
    }

    private fun items(game: Game): List<Bundle> = buildList {
        val conn = game.conn ?: return@buildList
        val kbps = requestedKbps ?: conn.currentBitrate
        add(item("bitrate", "Bitrate", "STEP", "${(kbps + 500) / 1000} Mbps",
            if (bitrateRefused) "The gaming PC can't change it during a stream; set it before Start stream"
            else "Changes on the gaming PC straight away", icon = "speed"))
        val perf = game.performanceOverlayMode
        add(item("perf", "Performance overlay", "STEP", when (perf) {
            Game.PerformanceOverlayMode.HIDDEN -> "Off"
            Game.PerformanceOverlayMode.FLOATING -> "Floating"
            Game.PerformanceOverlayMode.LOCKED -> "Pinned"
        }, "Frame rate, latency and bitrate over the game", on = perf != Game.PerformanceOverlayMode.HIDDEN, icon = "stats"))
        if (game.prefConfig.enableMic) add(item("mic", "Microphone", "ACTION", icon = "mic"))
        add(item("keyboard", "Type on the PC", "ACTION", detail = "Opens the keyboard over the game", icon = "keyboard",
            closesMenu = true))
        add(item("mouse", "Controller as mouse", "ACTION", detail = "Switches the PC's mouse mode on or off",
            icon = "controller", closesMenu = true))
        add(item("gyro", "Gyro assist", "STEP", when (game.creteGyroMode()) {
            GyroAssistantMode.OFF -> "Off"
            GyroAssistantMode.RIGHT_STICK -> "Right stick"
            GyroAssistantMode.MOUSE -> "Mouse"
        }, "Turns the controller's motion into aiming", on = game.creteGyroMode() != GyroAssistantMode.OFF,
            icon = "controller"))
        add(item("esc", "Send Esc", "ACTION", icon = "key", closesMenu = true))
        add(item("win", "Send the Windows key", "ACTION", icon = "key", closesMenu = true))
        add(item("gameBar", "Xbox Game Bar", "ACTION", detail = "Windows + G on the gaming PC", icon = "key",
            closesMenu = true))
        add(item("altTab", "Send Alt+Tab", "ACTION", icon = "key", closesMenu = true))
        add(item("altF4", "Send Alt+F4", "ACTION", detail = "Closes the window in front on the PC", icon = "key",
            closesMenu = true))
        if (game.prefConfig.enableHdr) add(item("hdr", "Switch HDR on the PC", "ACTION", detail = "Windows + Alt + B",
            icon = "sharpen", closesMenu = true))
    }

    fun perform(key: String, direction: Int) {
        val game = game ?: return
        val conn = game.conn ?: return
        val actions = StreamActionExecutor(game, { game.conn })
        when (key) {
            "bitrate" -> {
                val current = requestedKbps ?: conn.currentBitrate
                val mbps = (current + 500) / 1000
                val step = if (mbps < 10 || (mbps == 10 && direction < 0)) 1 else 5
                val next = when (direction) {
                    0 -> if (mbps + step > 200) 2 else mbps + step
                    else -> (mbps + direction * step).coerceIn(2, 200)
                }
                val kbps = next * 1000
                requestedKbps = kbps
                conn.setBitrate(kbps, object : NvConnection.BitrateAdjustmentCallback {
                    override fun onSuccess(newBitrate: Int) {
                        Handler(Looper.getMainLooper()).post {
                            bitrateRefused = false
                            if (requestedKbps == kbps) requestedKbps = null
                            game.updateActiveBitrateInMemory(newBitrate)
                        }
                    }
                    override fun onFailure(errorMessage: String) {
                        Handler(Looper.getMainLooper()).post {
                            bitrateRefused = true
                            if (requestedKbps == kbps) requestedKbps = null
                        }
                    }
                })
            }
            "perf" -> {
                val order = listOf(Game.PerformanceOverlayMode.HIDDEN, Game.PerformanceOverlayMode.FLOATING,
                    Game.PerformanceOverlayMode.LOCKED)
                val index = order.indexOf(game.performanceOverlayMode)
                val next = if (direction == 0) (index + 1) % order.size else (index + direction).coerceIn(0, order.lastIndex)
                game.setPerformanceOverlayMode(order[next])
            }
            "mic" -> game.handleMicrophoneMenuAction()
            "keyboard" -> game.toggleKeyboard()
            "mouse" -> actions.execute("toggle_remote_mouse")
            "gyro" -> game.creteCycleGyroMode()
            "gameBar" -> actions.execute("open_game_bar")
            "esc" -> actions.execute("send_esc")
            "win" -> actions.execute("send_win")
            "altTab" -> actions.execute("send_alt_tab")
            "altF4" -> actions.execute("send_alt_f4")
            "hdr" -> actions.execute("toggle_hdr")
        }
    }

    /** A new stream: its own bitrate state, never the last stream's (13 Dec review). */
    fun attach(game: Game) {
        this.game = game
        requestedKbps = null
        bitrateRefused = false
    }

    /**
     * Ask CreteOS to open its game menu over this stream (needs CreteOS's signature permission to arrive). CreteOS
     * answers whether it opened; if not (or it is not there), [fallback] opens this app's own menu.
     */
    fun requestCreteMenu(context: android.content.Context, fallback: () -> Unit) {
        val sent = runCatching {
            context.sendOrderedBroadcast(Intent("io.latent.creteos.action.OPEN_GAME_MENU").setPackage("io.latent.creteos"),
                CreteStreamReport.PERMISSION,
                object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: android.content.Context, i: Intent) {
                        if (resultCode != android.app.Activity.RESULT_OK) fallback()
                    }
                }, Handler(Looper.getMainLooper()), android.app.Activity.RESULT_CANCELED, null, null)
        }.isSuccess
        if (!sent) fallback()
    }

    /** Forget a stream that has gone (Game.onDestroy). */
    fun release(game: Game) {
        if (this.game === game) {
            this.game = null
            requestedKbps = null
            bitrateRefused = false
        }
    }

}

/** Answers CreteOS's game menu (see [CreteStreamControl]); CreteOS build only, signature-permission protected. */
class CreteStreamControlService : Service() {
    private val handler = Handler(Looper.getMainLooper()) { message ->
        if (!BuildConfig.CRETE_BUILD) return@Handler true
        if (message.what == CreteStreamControl.MSG_PERFORM) {
            val key = message.data?.getString("item")
            val direction = message.data?.getInt("direction") ?: 0
            // Keys and the keyboard: CreteOS closes its menu first and asks for a short wait (13 Dec review).
            val delayMs = (message.data?.getLong("delayMs") ?: 0L).coerceIn(0L, 2_000L)
            if (key != null) Handler(Looper.getMainLooper()).postDelayed({
                runCatching { CreteStreamControl.perform(key, direction) }
                    .onFailure { LimeLog.warning("CreteOS could not change $key: ${it.message}") }
            }, delayMs)
        }
        val reply = message.replyTo
        if (reply != null) {
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching { reply.send(Message.obtain(null, message.what).apply { data = CreteStreamControl.state() }) }
            }, if (message.what == CreteStreamControl.MSG_PERFORM) 150L else 0L)
        }
        true
    }
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}
