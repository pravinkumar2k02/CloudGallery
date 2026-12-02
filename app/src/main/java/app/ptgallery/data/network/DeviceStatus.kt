package app.ptgallery.data.network

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import app.ptgallery.common.backup.DeviceConditions
import app.ptgallery.common.backup.NetworkSnapshot
import app.ptgallery.common.backup.Transport
import app.ptgallery.common.telegram.GatewayNetwork
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge

interface NetworkStatusProvider {
    fun current(): NetworkSnapshot

    /** Emits on every relevant change; may also re-emit the current state periodically. */
    val changes: Flow<NetworkSnapshot>

    /** Emits when the device moves to a different network, even one of the same kind. */
    val switches: Flow<Unit> get() = emptyFlow()
}

interface DeviceConditionsProvider {
    fun current(): DeviceConditions
}

fun NetworkSnapshot.toGatewayNetwork(): GatewayNetwork = when {
    !connected -> GatewayNetwork.NONE
    transport == Transport.WIFI || transport == Transport.ETHERNET -> GatewayNetwork.WIFI
    transport == Transport.CELLULAR -> if (roaming) GatewayNetwork.MOBILE_ROAMING else GatewayNetwork.MOBILE
    else -> GatewayNetwork.OTHER
}

class AndroidNetworkStatus(context: Context) : NetworkStatusProvider {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    override fun current(): NetworkSnapshot {
        val network = manager.activeNetwork ?: return NetworkSnapshot.OFFLINE
        val capabilities = manager.getNetworkCapabilities(network) ?: return NetworkSnapshot.OFFLINE
        return snapshot(capabilities)
    }

    private val callbacks: Flow<NetworkSnapshot> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                trySend(snapshot(capabilities))
            }

            override fun onLost(network: Network) {
                trySend(NetworkSnapshot.OFFLINE)
            }
        }
        trySend(current())
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }

    /** Data Saver changes raise no network callback, so the state is also re-read periodically. */
    private val polling: Flow<NetworkSnapshot> = flow {
        while (true) {
            delay(POLL_MS)
            emit(current())
        }
    }

    override val changes: Flow<NetworkSnapshot> = merge(callbacks, polling).distinctUntilChanged()

    override val switches: Flow<Unit> = callbackFlow {
        var current: Network? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (current != null && current != network) trySend(Unit)
                current = network
            }
        }
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }

    private fun snapshot(capabilities: NetworkCapabilities): NetworkSnapshot {
        // Cellular wins over any other transport (for example a VPN over mobile): fail closed.
        val transport = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.CELLULAR
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.ETHERNET
            else -> Transport.OTHER
        }
        val dataSaver = manager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        val roaming = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            isRoaming(capabilities)
        } else {
            @Suppress("DEPRECATION")
            manager.activeNetworkInfo?.isRoaming == true
        }
        return NetworkSnapshot(
            transport = transport,
            validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            roaming = roaming,
            dataSaverRestricted = dataSaver,
        )
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun isRoaming(capabilities: NetworkCapabilities) =
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)

    private companion object {
        const val POLL_MS = 3_000L
    }
}

class AndroidDeviceConditions(private val context: Context) : DeviceConditionsProvider {
    private val power = context.getSystemService(PowerManager::class.java)

    override fun current(): DeviceConditions {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val hot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isSevere()
        return DeviceConditions(
            charging = plugged != 0 || status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL,
            batteryPercent = if (level >= 0 && scale > 0) level * 100 / scale else 100,
            powerSaveMode = power.isPowerSaveMode,
            thermallyThrottled = hot,
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun isSevere() = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
}
