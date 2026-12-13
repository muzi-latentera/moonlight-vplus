package com.limelight

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder

import com.limelight.ui.ThemedActivity
import com.limelight.computers.ComputerDatabaseManager
import com.limelight.computers.ComputerManagerService
import com.limelight.computers.HostRouteLauncher
import com.limelight.computers.PairStatePreflight
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvApp
import com.limelight.nvstream.http.NvHTTP
import com.limelight.nvstream.http.PairingManager
import com.limelight.nvstream.wol.WakeOnLanSender
import com.limelight.utils.CacheHelper
import com.limelight.utils.HostCacheKey
import com.limelight.utils.Dialog
import com.limelight.utils.AppSettingsManager
import com.limelight.utils.ServerHelper
import com.limelight.utils.SpinnerDialog
import com.limelight.utils.UiHelper
import com.limelight.utils.AppCacheManager

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import org.xmlpull.v1.XmlPullParserException

import java.io.IOException
import java.io.StringReader
import java.util.UUID

class ShortcutTrampoline : ThemedActivity() {
    private var uuidString: String? = null
    private var app: NvApp? = null
    /** CreteOS build: an app named by CreteOS that the cached app list does not know yet (resolved live, below). */
    private var pendingAppName: String? = null
    private val intentStack = ArrayList<Intent>()

    private var wakeHostTries = 10
    private var computer: ComputerDetails? = null

    companion object {
        /** IPv4 address CreteOS holds a route to for this stream (CreteOS build only). */
        const val CRETE_HOST_ADDRESS_EXTRA = "CreteHostAddress"
        const val CRETE_KEEP_STREAM_EXTRA = "CreteKeepStream"
        const val CRETE_RESUME_STREAM_EXTRA = "CreteResumeStream"
        const val CRETE_LOADING_ART_EXTRA = "CreteLoadingArt"
    }
    private var blockingLoadSpinner: SpinnerDialog? = null

    private var managerBinder: ComputerManagerService.ComputerManagerBinder? = null

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollingCollectJob: Job? = null
    private var handlingLaunch = false

    private val serviceConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, binder: IBinder) {
            val localBinder = binder as ComputerManagerService.ComputerManagerBinder

            uiScope.launch {
                withContext(Dispatchers.IO) {
                    localBinder.waitForReady()
                }
                managerBinder = localBinder

                computer = managerBinder?.getComputer(uuidString!!)

                if (computer == null) {
                    Dialog.displayDialog(this@ShortcutTrampoline,
                            resources.getString(R.string.conn_error_title),
                            resources.getString(R.string.scut_pc_not_found),
                            true)

                    blockingLoadSpinner?.dismiss()
                    blockingLoadSpinner = null

                    if (managerBinder != null) {
                        unbindService(serviceConnection)
                        managerBinder = null
                    }
                    return@launch
                }

                applyCreteHostAddress(computer!!)
                managerBinder?.invalidateStateForComputer(computer?.uuid!!)

                pollingCollectJob?.cancel()
                pollingCollectJob = uiScope.launch {
                    localBinder.computerUpdates
                        .filter { it.uuid.equals(uuidString, ignoreCase = true) }
                        .collect { details -> handleDetails(details) }
                }
                localBinder.startPolling()
            }
        }

        override fun onServiceDisconnected(className: ComponentName) {
            managerBinder = null
        }
    }

    /**
     * CreteOS build only. CreteOS holds a route on one of the PC's adapters for the stream and the PC
     * refuses this device on its other addresses, so the saved address can fail. Use the address
     * CreteOS hands over (Windows CreteOS passes the literal IP to Moonlight the same way).
     */
    private fun applyCreteHostAddress(details: ComputerDetails) {
        if (!BuildConfig.CRETE_BUILD) return
        val address = intent.getStringExtra(CRETE_HOST_ADDRESS_EXTRA) ?: return
        val octets = address.split('.')
        if (octets.size != 4 || octets.any { part -> part.toIntOrNull()?.takeIf { it in 0..255 } == null }) return
        val port = details.manualAddress?.port ?: details.localAddress?.port ?: NvHTTP.DEFAULT_HTTP_PORT
        val tuple = ComputerDetails.AddressTuple(address, port)
        // Only for this launch: the user's own manual address comes back when the trampoline closes.
        if (!creteAddressApplied) { creteOriginalManual = details.manualAddress; creteAddressApplied = true }
        details.manualAddress = tuple
        details.activeAddress = tuple
    }

    private var creteAddressApplied = false
    private var creteOriginalManual: ComputerDetails.AddressTuple? = null

    /** Undo [applyCreteHostAddress] in the saved PC entry (a successful poll writes it to the database). */
    private fun restoreCreteHostAddress() {
        if (!creteAddressApplied) return
        creteAddressApplied = false
        val details = computer ?: return
        details.manualAddress = creteOriginalManual
        runCatching { managerBinder?.updateComputer(details) }
    }

    private fun handleDetails(details: ComputerDetails) {
        if (handlingLaunch) return
        if (details.state == ComputerDetails.State.OFFLINE && details.macAddress != null && --wakeHostTries >= 0) {
            val comp = computer ?: return
            // WoL 必须在 IO 线程发送 UDP，handleDetails 由 uiScope (Main) collect 调用，
            // 直接调 sendWolPacket 会触发 NetworkOnMainThreadException。
            uiScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        WakeOnLanSender.sendWolPacket(comp)
                    }
                    managerBinder?.invalidateStateForComputer(comp.uuid!!)
                } catch (e: IOException) {
                    e.printStackTrace()
                }
            }
            return
        }

        if (details.state == ComputerDetails.State.UNKNOWN) return

        blockingLoadSpinner?.dismiss()
        blockingLoadSpinner = null

        if (managerBinder == null) {
            finish()
            return
        }

        handlingLaunch = true
        if (details.pairState == PairingManager.PairState.PAIRED ||
            (details.state == ComputerDetails.State.OFFLINE && details.serverCert != null)) {
            val binder = managerBinder!!
            HostRouteLauncher.run(this, uiScope, binder, details, onCancel = {
                cleanupServiceBinding()
                finish()
            }) { session ->
                uiScope.launch {
                    if (PairStatePreflight.isConfirmedNotPaired(session, binder, "Shortcut start")) {
                        Dialog.displayDialog(this@ShortcutTrampoline,
                                resources.getString(R.string.conn_error_title),
                                resources.getString(R.string.scut_not_paired),
                                true)
                    } else if (app == null && pendingAppName != null && !resolvePendingApp(session, binder)) {
                        Dialog.displayDialog(this@ShortcutTrampoline,
                                resources.getString(R.string.conn_error_title),
                                resources.getString(R.string.scut_invalid_app_id),
                                true)
                    } else {
                        launchShortcutForDetails(session, binder)
                    }
                    cleanupServiceBinding()
                }
            }
            return
        } else if (details.state == ComputerDetails.State.OFFLINE) {
            Dialog.displayDialog(this@ShortcutTrampoline,
                    resources.getString(R.string.conn_error_title),
                    resources.getString(R.string.error_pc_offline),
                    true)
        } else if (details.pairState != PairingManager.PairState.PAIRED) {
            Dialog.displayDialog(this@ShortcutTrampoline,
                    resources.getString(R.string.conn_error_title),
                    resources.getString(R.string.scut_not_paired),
                    true)
        }

        cleanupServiceBinding()
    }

    private fun copyCreteAudio(target: Intent) {
        if (!BuildConfig.CRETE_BUILD) return
        for (key in listOf("CreteAudioOutput", "CreteMicrophone")) {
            intent.getIntExtra(key, -1).takeIf { it > 0 }?.let { target.putExtra(key, it) }
        }
    }

    private fun launchShortcutForDetails(
        details: ComputerDetails,
        binder: ComputerManagerService.ComputerManagerBinder
    ) {
        if (app != null) {
            if (details.runningGameId == 0 || details.runningGameId == app?.appId) {
                intentStack.add(ServerHelper.createStartIntent(this@ShortcutTrampoline, app!!, details, binder).also {
                    AppSettingsManager.forwardExternalSessionSettings(intent, it)
                    copyCreteAudio(it)
                    if (BuildConfig.CRETE_BUILD && intent.getBooleanExtra(CRETE_KEEP_STREAM_EXTRA, false)) {
                        it.putExtra(CRETE_KEEP_STREAM_EXTRA, true)
                        intent.getByteArrayExtra(CRETE_LOADING_ART_EXTRA)?.takeIf { art -> art.size <= 180_000 }
                            ?.let { art -> it.putExtra(CRETE_LOADING_ART_EXTRA, art) }
                    }
                })
                finish()
                startActivities(intentStack.toTypedArray())
            } else {
                val startIntent = ServerHelper.createStartIntent(this@ShortcutTrampoline, app!!, details, binder)
                AppSettingsManager.forwardExternalSessionSettings(intent, startIntent)
                copyCreteAudio(startIntent)

                UiHelper.displayQuitConfirmationDialog(this@ShortcutTrampoline, {
                    intentStack.add(startIntent)
                    finish()
                    startActivities(intentStack.toTypedArray())
                }, {
                    finish()
                })
            }
        } else {
            var i = Intent(this@ShortcutTrampoline, PcView::class.java)
            i.action = Intent.ACTION_MAIN
            i.flags = Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK
            intentStack.add(i)

            i = Intent(intent)
            i.setClass(this@ShortcutTrampoline, AppView::class.java)
            i.putExtra(AppView.SELECTED_ADDRESS_EXTRA, details.activeAddress?.address)
            i.putExtra(AppView.SELECTED_PORT_EXTRA, details.activeAddress?.port ?: 0)
            i.putExtra(AppView.SELECTED_HTTPS_PORT_EXTRA, details.httpsPort)
            intentStack.add(i)

            if (details.runningGameId != 0) {
                val actualApp = getNvAppById(details.runningGameId, uuidString!!)
                if (actualApp != null) {
                    intentStack.add(ServerHelper.createStartIntent(this@ShortcutTrampoline, actualApp, details, binder))
                } else {
                    intentStack.add(ServerHelper.createStartIntent(this@ShortcutTrampoline,
                            NvApp("", details.runningGameId, false), details, binder))
                }
            }

            // ShortcutTrampoline is noHistory, so let CLEAR_TASK replace its task as
            // part of this launch. Finishing first can leave the system without a
            // task while it processes this multi-activity start request.
            startActivities(intentStack.toTypedArray())
        }
    }

    private fun cleanupServiceBinding() {
        restoreCreteHostAddress()
        if (managerBinder != null) {
            pollingCollectJob?.cancel()
            pollingCollectJob = null
            managerBinder?.stopPolling()
            unbindService(serviceConnection)
            managerBinder = null
        }
    }

    protected fun validateInput(uuidString: String?, appIdString: String?, nameString: String?): Boolean {
        if (uuidString == null && nameString == null) {
            Dialog.displayDialog(this@ShortcutTrampoline,
                    resources.getString(R.string.conn_error_title),
                    resources.getString(R.string.scut_invalid_uuid),
                    true)
            return false
        }

        if (uuidString != null && uuidString.isNotEmpty()) {
            try {
                UUID.fromString(uuidString)
            } catch (ex: IllegalArgumentException) {
                Dialog.displayDialog(this@ShortcutTrampoline,
                        resources.getString(R.string.conn_error_title),
                        resources.getString(R.string.scut_invalid_uuid),
                        true)
                return false
            }
        } else {
            if (nameString == null || nameString.isEmpty()) {
                Dialog.displayDialog(this@ShortcutTrampoline,
                        resources.getString(R.string.conn_error_title),
                        resources.getString(R.string.scut_invalid_uuid),
                        true)
                return false
            }
        }

        if (appIdString != null && appIdString.isNotEmpty()) {
            try {
                appIdString.toInt()
            } catch (ex: NumberFormatException) {
                Dialog.displayDialog(this@ShortcutTrampoline,
                        resources.getString(R.string.conn_error_title),
                        resources.getString(R.string.scut_invalid_app_id),
                        true)
                return false
            }
        }

        return true
    }

    private fun getNvAppById(appId: Int, uuidString: String): NvApp? {
        try {
            val cacheKey = HostCacheKey.fromUuid(uuidString)
                ?: return getLastNvAppFromPreferences(appId, uuidString)
            val rawAppList = CacheHelper.readInputStreamToString(CacheHelper.openCacheFileForInput(cacheDir, "applist", cacheKey))
            if (rawAppList.isEmpty()) {
                return getLastNvAppFromPreferences(appId, uuidString)
            }

            val applist = NvHTTP.getAppListByReader(StringReader(rawAppList))
            for (nvApp in applist) {
                if (nvApp.appId == appId) {
                    val cacheManager = AppCacheManager(this)
                    cacheManager.saveAppInfo(uuidString, nvApp)
                    return nvApp
                }
            }

            return getLastNvAppFromPreferences(appId, uuidString)
        } catch (e: IOException) {
            e.printStackTrace()
            return getLastNvAppFromPreferences(appId, uuidString)
        } catch (e: XmlPullParserException) {
            e.printStackTrace()
            return getLastNvAppFromPreferences(appId, uuidString)
        }
    }

    /** The app ID for [name] in the cached app list of the PC, or null when the list is missing or lacks it. */
    private fun cachedAppIdByName(uuid: String, name: String): Int? = try {
        val cacheKey = HostCacheKey.fromUuid(uuid) ?: throw IOException("Host cache identifier is unavailable")
        val raw = CacheHelper.readInputStreamToString(CacheHelper.openCacheFileForInput(cacheDir, "applist", cacheKey))
        if (raw.isEmpty()) null
        else NvHTTP.getAppListByReader(StringReader(raw)).firstOrNull { it.appName == name }?.appId
    } catch (e: IOException) {
        null
    } catch (e: XmlPullParserException) {
        null
    }

    /**
     * CreteOS build: read the PC's app list now (the host is confirmed and paired), cache it as the app list poller
     * does, and resolve [pendingAppName]. False when the PC does not list it.
     */
    private suspend fun resolvePendingApp(
        details: ComputerDetails,
        binder: ComputerManagerService.ComputerManagerBinder,
    ): Boolean {
        val name = pendingAppName ?: return false
        val address = details.activeAddress ?: return false
        val uuid = details.uuid ?: uuidString ?: return false
        val raw = withContext(Dispatchers.IO) {
            runCatching {
                NvHTTP(address, details.httpsPort, binder.getUniqueId(), "", details.serverCert,
                    com.limelight.binding.PlatformBinding.getCryptoProvider(this@ShortcutTrampoline)).getAppListRaw()
            }.onFailure { LimeLog.warning("CreteOS launch: app list not read: ${it.message}") }.getOrNull()
        } ?: return false
        HostCacheKey.fromUuid(uuid)?.let { key ->
            runCatching {
                CacheHelper.openCacheFileForOutput(cacheDir, "applist", key).use { CacheHelper.writeStringToOutputStream(it, raw) }
            }
        }
        val appId = runCatching { NvHTTP.getAppListByReader(StringReader(raw)).firstOrNull { it.appName == name }?.appId }
            .getOrNull() ?: return false
        LimeLog.info("CreteOS launch: $name is app $appId on the PC")
        setIntent(Intent(intent).putExtra(Game.EXTRA_APP_ID, appId))
        app = NvApp(name, appId, intent.getBooleanExtra(Game.EXTRA_APP_HDR, false))
        pendingAppName = null
        return true
    }

    private fun getLastNvAppFromPreferences(appId: Int, uuidString: String): NvApp? {
        return try {
            val cacheManager = AppCacheManager(this)
            cacheManager.getAppInfo(uuidString, appId)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (BuildConfig.CRETE_BUILD && intent.getBooleanExtra(CRETE_RESUME_STREAM_EXTRA, false)) {
            val resumed = Game.resumeCreteStream(
                intent.getStringExtra(AppView.UUID_EXTRA),
                intent.getStringExtra(Game.EXTRA_APP_ID)?.toIntOrNull(),
                intent.getStringExtra(Game.EXTRA_APP_NAME),
            )
            if (!resumed) android.widget.Toast.makeText(this, "The Moonlight stream is no longer open.",
                android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }

        // Built into CreteOS, this window is see-through (Theme.CreteTrampoline) and shows nothing: CreteOS's own
        // launch cover beneath stays in view (13 Dec, S25: a dark "Connecting to Bosgame…" screen sat over it). The
        // separate CreteOS build of Moonlight keeps its opaque theme, so it keeps its own cover.
        UiHelper.notifyNewRootView(this)
        if (BuildConfig.CRETE_BUILD && intent.getBooleanExtra(CRETE_KEEP_STREAM_EXTRA, false) &&
            !CreteSeeThrough.isTranslucent(this))
            setContentView(com.limelight.utils.CreteLoadingCover(this))
        val dbManager = ComputerDatabaseManager(this)

        uuidString = intent.getStringExtra(AppView.UUID_EXTRA)
        val nameString = intent.getStringExtra(AppView.NAME_EXTRA)

        val appIdString = intent.getStringExtra(Game.EXTRA_APP_ID)
        val appNameString = intent.getStringExtra(Game.EXTRA_APP_NAME)

        if (!validateInput(uuidString, appIdString, nameString)) {
            return
        }

        if (uuidString == null || uuidString?.isEmpty() == true) {
            val foundComputer = dbManager.getComputerByName(nameString!!)

            if (foundComputer == null) {
                Dialog.displayDialog(this@ShortcutTrampoline,
                        resources.getString(R.string.conn_error_title),
                        resources.getString(R.string.scut_pc_not_found),
                        true)
                return
            }

            uuidString = foundComputer.uuid
            setIntent(Intent(intent).putExtra(AppView.UUID_EXTRA, uuidString))
        }

        if (appIdString != null && appIdString.isNotEmpty()) {
            app = NvApp(intent.getStringExtra(Game.EXTRA_APP_NAME) ?: "",
                    appIdString.toInt(),
                    intent.getBooleanExtra(Game.EXTRA_APP_HDR, false))

            val cachedApp = getLastNvAppFromPreferences((app?.appId ?: 0), uuidString!!)
            if (cachedApp?.cmdList != null) {
                app?.setCmdList(cachedApp.cmdList.toString())
            }
        } else if (appNameString != null && appNameString.isNotEmpty()) {
            val appId = cachedAppIdByName(uuidString!!, appNameString)
            if (appId != null) {
                setIntent(Intent(intent).putExtra(Game.EXTRA_APP_ID, appId))
                app = NvApp(appNameString, appId, intent.getBooleanExtra(Game.EXTRA_APP_HDR, false))
                val cachedApp = getLastNvAppFromPreferences(appId, uuidString!!)
                if (cachedApp?.cmdList != null) {
                    app?.setCmdList(cachedApp.cmdList.toString())
                }
            } else if (BuildConfig.CRETE_BUILD) {
                // Built into CreteOS, a newly paired client has no cached app list yet: ask the PC once it answers
                // (resolvePendingApp), instead of "Provided App is not valid" (13 Dec 2026).
                pendingAppName = appNameString
            } else {
                Dialog.displayDialog(this@ShortcutTrampoline,
                        resources.getString(R.string.conn_error_title),
                        resources.getString(R.string.scut_invalid_app_id),
                        true)
                return
            }
        }

        bindService(Intent(this, ComputerManagerService::class.java), serviceConnection,
                Service.BIND_AUTO_CREATE)

        if (!BuildConfig.CRETE_BUILD || !intent.getBooleanExtra(CRETE_KEEP_STREAM_EXTRA, false))
            blockingLoadSpinner = SpinnerDialog.displayDialog(this, resources.getString(R.string.conn_establishing_title),
                    resources.getString(R.string.applist_connect_msg), true)
    }

    override fun onStop() {
        super.onStop()

        uiScope.cancel()
        blockingLoadSpinner?.dismiss()
        blockingLoadSpinner = null

        Dialog.closeDialogs()

        restoreCreteHostAddress()
        if (managerBinder != null) {
            managerBinder?.stopPolling()
            unbindService(serviceConnection)
            managerBinder = null
        }

        finish()
    }
}
