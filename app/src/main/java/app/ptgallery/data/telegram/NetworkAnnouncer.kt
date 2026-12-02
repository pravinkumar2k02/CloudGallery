package app.ptgallery.data.telegram

import app.ptgallery.common.telegram.GatewayNetwork
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tells Telegram's client library which network it may use, only when that changes. Every
 * announcement makes the library drop and reopen all its connections, so repeating one would
 * slow down whatever is asked of it next.
 *
 * @param send returns true once the library has accepted the announcement.
 */
class NetworkAnnouncer(private val send: suspend (GatewayNetwork) -> Boolean) {
    private val lock = Mutex()
    private var accepted: GatewayNetwork? = null

    /** @param again announce even if unchanged: the device moved to another network of the same kind. */
    suspend fun announce(wanted: () -> GatewayNetwork, again: Boolean = false) = lock.withLock {
        val network = wanted()
        if (!again && accepted == network) return@withLock
        // Unknown until accepted, so a lost or cancelled announcement is repeated.
        accepted = null
        if (send(network)) accepted = network
    }
}
