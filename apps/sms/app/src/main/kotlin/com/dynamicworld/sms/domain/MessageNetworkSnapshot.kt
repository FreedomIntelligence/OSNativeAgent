package com.dynamicworld.sms.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock

/** One framework observation drives both the send decision and its audit. */
data class MessageNetworkSnapshot(
    val observedAt: Long,
    val elapsedRealtimeMs: Long,
    val activeNetwork: String?,
    val internet: Boolean,
    val notSuspended: Boolean,
    val validated: Boolean,
    val transports: List<String>,
) {
    // This simulated SMS transport does not require HTTPS validation.
    val available: Boolean get() = activeNetwork != null && internet && notSuspended

    companion object {
        fun read(context: Context): MessageNetworkSnapshot {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val network = connectivity?.activeNetwork
            val caps = network?.let(connectivity::getNetworkCapabilities)
            return MessageNetworkSnapshot(
                observedAt = System.currentTimeMillis(),
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                activeNetwork = network?.toString(),
                internet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
                notSuspended = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) == true,
                validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                transports = listOf("wifi" to NetworkCapabilities.TRANSPORT_WIFI,
                    "cellular" to NetworkCapabilities.TRANSPORT_CELLULAR,
                    "ethernet" to NetworkCapabilities.TRANSPORT_ETHERNET,
                    "vpn" to NetworkCapabilities.TRANSPORT_VPN)
                    .filter { caps?.hasTransport(it.second) == true }.map { it.first },
            )
        }
    }
}
