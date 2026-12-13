package com.limelight

import android.app.Application
import com.limelight.binding.crypto.AndroidCryptoProvider
import com.limelight.utils.AppTheme

/**
 * Moonlight V+ built into CreteOS (owner, 13 Dec 2026): CreteOS's Application runs this in its `:moonlight` process in
 * place of LimelightApplication.onCreate. Theme and client-certificate warm-up only: Firebase, the crash reporter
 * (CreteOS's own handler stays) and configuration sync do not run inside CreteOS.
 */
object CreteEmbedded {
    @JvmStatic
    fun startProcess(app: Application) {
        AppTheme.applyStoredAppTheme(app)
        Thread({
            runCatching { AndroidCryptoProvider(app).getClientCertificate() }
        }, "cert-warmup").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
            start()
        }
    }
}
