package app.ptgallery.backup

import app.ptgallery.common.backup.ConditionEvaluator
import app.ptgallery.common.backup.NetworkDecision
import app.ptgallery.common.backup.NetworkPolicyEvaluator
import app.ptgallery.common.backup.UploadContext
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.model.WaitReason
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.common.telegram.UploadRequest
import app.ptgallery.data.network.DeviceConditionsProvider
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

sealed interface SupervisedResult {
    data class Uploaded(val document: RemoteDocument) : SupervisedResult
    data class Failed(val error: AppError) : SupervisedResult

    /** Stopped because the network or device no longer satisfies the policy. */
    data class Interrupted(val reason: WaitReason) : SupervisedResult

    /** The user paused or removed this item. */
    data object Withdrawn : SupervisedResult
}

/**
 * Wraps every upload in continuous policy enforcement. Eligibility is checked immediately
 * before sending, and again on every network, settings or queue change while sending. On a
 * violation the Telegram client is cut off from the network first, then the transfer is
 * cancelled, which deletes the unsent message.
 */
class UploadSupervisor(
    private val gateway: TelegramGateway,
    private val network: NetworkStatusProvider,
    private val conditions: DeviceConditionsProvider,
    private val settings: SettingsStore,
    private val clock: () -> Long,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val recheckIntervalMs: Long = 2_000,
    private val appOpen: () -> Boolean = { true },
) {
    fun today(): Long = Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDate().toEpochDay()

    /** Why an upload of [bytes] may not run right now, or null. */
    fun blockingReason(current: AppSettings, userInitiated: Boolean, itemBytes: Long, bytesToSend: Long): WaitReason? {
        if (current.queuePaused) return WaitReason.USER_PAUSED
        if (closedOut(current)) return WaitReason.APP_CLOSED
        ConditionEvaluator.blockingReason(conditions.current(), current.conditions)?.let { return it }
        val decision = NetworkPolicyEvaluator.evaluate(
            network.current(),
            current.networkPolicy,
            UploadContext(userInitiated, itemBytes, current.mobileBytesOn(today()), bytesToSend),
        )
        return (decision as? NetworkDecision.Blocked)?.reason
    }

    /** The app is closed and the user wants backup only while it's open. */
    fun closedOut(current: AppSettings): Boolean = !current.backupWhileClosed && !appOpen()

    private fun onMobile(current: AppSettings, userInitiated: Boolean): Boolean {
        val decision = NetworkPolicyEvaluator.evaluate(
            network.current(), current.networkPolicy, UploadContext(userInitiated, 0, 0, 0),
        )
        return (decision as? NetworkDecision.Allowed)?.countsAsMobile == true
    }

    /**
     * @param wanted emits false once the user no longer wants this upload.
     * @param itemBytes size of the whole media item, for the per-item mobile limit.
     */
    suspend fun upload(
        request: UploadRequest,
        itemBytes: Long,
        userInitiated: Boolean,
        wanted: Flow<Boolean>,
        onProgress: suspend (Long) -> Unit = {},
    ): SupervisedResult {
        val total = request.file.length()
        blockingReason(settings.current(), userInitiated, itemBytes, total)?.let {
            return SupervisedResult.Interrupted(it)
        }
        gateway.setNetwork(network.current().toGatewayNetwork())
        // Bytes of this transfer already added to the daily mobile counter.
        val accounted = AtomicLong(0)
        val result = coroutineScope {
            val verdict = CompletableDeferred<SupervisedResult>()
            val progress = Channel<Long>(Channel.CONFLATED)
            val latest = AtomicLong(0)
            val mobile = AtomicBoolean(onMobile(settings.current(), userInitiated))

            suspend fun account(sent: Long, force: Boolean) {
                val delta = sent - accounted.get()
                if (delta <= 0 || (!force && delta < ACCOUNTING_STEP)) return
                accounted.set(sent)
                if (!mobile.get()) return
                val day = today()
                settings.update { it.copy(mobileUsageDay = day, mobileUsageBytes = it.mobileBytesOn(day) + delta) }
            }

            val reporter = launch {
                for (sent in progress) {
                    account(sent, force = false)
                    onProgress(sent)
                }
            }
            val upload = async {
                gateway.upload(request) { sent ->
                    latest.set(sent)
                    progress.trySend(sent)
                }
            }
            val guard = launch {
                val ticker = flow {
                    while (true) {
                        emit(Unit)
                        delay(recheckIntervalMs)
                    }
                }
                val triggers = merge(ticker, network.changes.onStart { emit(network.current()) })
                combine(triggers, settings.settings, wanted) { _, current, keep -> current to keep }
                    .collect { (current, keep) ->
                        if (!keep) {
                            verdict.complete(SupervisedResult.Withdrawn)
                            return@collect
                        }
                        val reason = blockingReason(
                            current, userInitiated, itemBytes, (total - accounted.get()).coerceAtLeast(0),
                        )
                        if (reason != null) {
                            verdict.complete(SupervisedResult.Interrupted(reason))
                        } else {
                            mobile.set(onMobile(current, userInitiated))
                        }
                    }
            }
            val outcome = select {
                upload.onAwait {
                    when (it) {
                        is Outcome.Success -> SupervisedResult.Uploaded(it.value)
                        is Outcome.Failure -> SupervisedResult.Failed(it.error)
                    }
                }
                verdict.onAwait { violation ->
                    gateway.setNetwork(GatewayNetwork.NONE)
                    upload.cancelAndJoin()
                    violation
                }
            }
            guard.cancelAndJoin()
            progress.close()
            reporter.join()
            account(if (outcome is SupervisedResult.Uploaded) total else latest.get(), force = true)
            outcome
        }
        // The pending message is gone, so the client may go back online for sign-in and restore.
        if (result is SupervisedResult.Interrupted) gateway.setNetwork(network.current().toGatewayNetwork())
        return result
    }

    private companion object {
        const val ACCOUNTING_STEP = 256L * 1024
    }
}
