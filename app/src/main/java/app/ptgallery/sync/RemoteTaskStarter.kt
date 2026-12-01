package app.ptgallery.sync

import app.ptgallery.common.backup.Transport
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.restore.RestoreEngine
import javax.inject.Inject

/** What the user must agree to before a sync or recovery scan starts on this connection. */
enum class ConnectionNeed {
    NONE,

    /** Allowed by the settings, but metered: a large read can cost money. */
    METERED,

    /** The settings rule this connection out; only the user can allow it, for this run. */
    OVERRIDE,
}

class RemoteTaskStarter @Inject constructor(
    private val control: RemoteTaskControl,
    private val network: NetworkStatusProvider,
    private val restore: RestoreEngine,
) {
    suspend fun connectionNeed(): ConnectionNeed {
        if (restore.mobileConfirmationNeeded()) return ConnectionNeed.OVERRIDE
        val current = network.current()
        val metered = current.connected && (current.transport == Transport.CELLULAR || current.metered)
        return if (metered) ConnectionNeed.METERED else ConnectionNeed.NONE
    }

    /** Resumes the last run when asked and possible; otherwise starts a new one. */
    suspend fun launch(kind: RemoteTaskKind, resume: Boolean, secret: RecoverySecret?, allowOnce: Boolean) {
        if (!resume || !control.resume(kind, secret, allowOnce)) control.start(kind, secret, allowOnce)
    }

    suspend fun cancel(kind: RemoteTaskKind) = control.cancel(kind)
}
