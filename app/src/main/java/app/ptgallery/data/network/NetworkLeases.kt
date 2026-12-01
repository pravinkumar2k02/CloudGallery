package app.ptgallery.data.network

import app.ptgallery.common.backup.NetworkDecision
import app.ptgallery.common.backup.NetworkPolicyEvaluator
import app.ptgallery.common.backup.NetworkPolicySettings
import app.ptgallery.common.backup.NetworkSnapshot
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Work the user started that still needs Telegram while the app isn't on screen: a sync, a
 * recovery scan, a download or a preview. Without a lease, the app takes Telegram offline in
 * the background whenever automatic uploads aren't allowed.
 */
class NetworkLeases {
    /** [allowOnce]: the user agreed to use a connection the network settings would rule out. */
    data class Lease(val id: Long, val allowOnce: Boolean)

    private val ids = AtomicLong()
    private val mutableActive = MutableStateFlow<List<Lease>>(emptyList())
    val active: StateFlow<List<Lease>> = mutableActive.asStateFlow()

    suspend fun <T> hold(allowOnce: Boolean, block: suspend () -> T): T {
        val lease = Lease(ids.incrementAndGet(), allowOnce)
        mutableActive.update { it + lease }
        try {
            return block()
        } finally {
            mutableActive.update { it - lease }
        }
    }

    companion object {
        /** Whether any held lease may use this connection. The network settings still apply. */
        fun permit(leases: List<Lease>, snapshot: NetworkSnapshot, policy: NetworkPolicySettings): Boolean =
            leases.any { NetworkPolicyEvaluator.evaluateRestore(snapshot, policy, it.allowOnce) is NetworkDecision.Allowed }
    }
}
