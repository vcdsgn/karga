package com.karga.android.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * N8 P3: the network facts the reconnect loop parks on. Interface so the
 * loop stays JVM-testable (FakeNetworkMonitor in tests); the platform
 * implementation is [AndroidNetworkMonitor].
 */
interface NetworkMonitor {
    val state: StateFlow<NetworkState>

    /**
     * N8.1/N8.2: re-read live state (`activeNetwork` + its capabilities, a
     * scan of all live networks for the VPN transport) and replace the
     * live-read facts — the callback trail can be stale (a registration
     * that matches nothing, a lost onLost). The VPN-network set is NOT
     * replaced: callbacks only ever report an existing network once, at
     * registration, so a snapshot that dropped the set would lose it for
     * good. The loop calls this just before it parks and again whenever
     * the 15-minute valve cycles back around.
     */
    fun refresh()
}

/** [hasNetwork] = a default network exists; [hasVpn] = a network with TRANSPORT_VPN (Tailscale up). */
data class NetworkState(val hasNetwork: Boolean, val hasVpn: Boolean)

/**
 * N8 P3: hosts that exist only behind the tailnet — a 100.64.0.0/10
 * (CGNAT) address or a `*.ts.net` name. Anything else (LAN, public name)
 * is dialable with the VPN down, and the loop must not wait for it.
 */
fun requiresTailnetVpn(host: String): Boolean {
    val h = host.trim().trimEnd('.').lowercase()
    if (h.isEmpty()) return false
    if (h.endsWith(".ts.net")) return true
    val octets = h.split('.')
    if (octets.size != 4) return false
    val nums = octets.map { it.toIntOrNull() ?: return false }
    if (nums.any { it !in 0..255 }) return false
    return nums[0] == 100 && nums[1] in 64..127
}

// ── N8.1: the monitor's pure state machine ─────────────────────────────

/** Callback surface of the monitor, as pure events (JVM-testable). */
sealed interface NetworkEvent {
    /** Default-network callback `onAvailable`, carrying that network's VPN-transport bit. */
    data class DefaultAvailable(val vpnTransport: Boolean) : NetworkEvent

    data object DefaultLost : NetworkEvent

    /** Default-network callback `onCapabilitiesChanged` — the VPN bit of the current default. */
    data class DefaultCapabilities(val vpnTransport: Boolean) : NetworkEvent

    /** VPN-watcher `onAvailable`/`onLost`, keyed by network identity so two VPNs are distinct. */
    data class VpnAvailable(val network: Any) : NetworkEvent

    data class VpnLost(val network: Any) : NetworkEvent

    /**
     * [NetworkMonitor.refresh]: fresh live readings replace the facts they
     * own — [hasNetwork], the default network's VPN bit, and the live VPN
     * scan — while the VPN-network set stays (the watcher owns it).
     */
    data class LiveSnapshot(
        val hasNetwork: Boolean,
        /** The active network's TRANSPORT_VPN bit (the default bit). */
        val vpnTransport: Boolean,
        /** Any live network carries TRANSPORT_VPN (`cm.allNetworks` scan), recomputed every refresh. */
        val liveVpn: Boolean,
    ) : NetworkEvent
}

/** Reducer state: the public facts plus the bookkeeping that derives them. */
data class MonitorState(
    val hasNetwork: Boolean = false,
    val vpnNetworks: Set<Any> = emptySet(),
    val defaultHasVpnTransport: Boolean = false,
    val liveVpn: Boolean = false,
) {
    /** True while any VPN network exists, the default rides the VPN transport, or the live scan finds one. */
    val hasVpn: Boolean get() = vpnNetworks.isNotEmpty() || defaultHasVpnTransport || liveVpn
}

/** Pure transition — the platform layer only translates callbacks into [NetworkEvent]s. */
fun reduce(state: MonitorState, event: NetworkEvent): MonitorState = when (event) {
    is NetworkEvent.DefaultAvailable -> state.copy(hasNetwork = true, defaultHasVpnTransport = event.vpnTransport)
    NetworkEvent.DefaultLost -> state.copy(hasNetwork = false, defaultHasVpnTransport = false)
    is NetworkEvent.DefaultCapabilities -> state.copy(defaultHasVpnTransport = event.vpnTransport)
    is NetworkEvent.VpnAvailable -> state.copy(vpnNetworks = state.vpnNetworks + event.network)
    is NetworkEvent.VpnLost -> state.copy(vpnNetworks = state.vpnNetworks - event.network)
    is NetworkEvent.LiveSnapshot -> state.copy(
        hasNetwork = event.hasNetwork,
        defaultHasVpnTransport = event.vpnTransport,
        liveVpn = event.liveVpn,
        // vpnNetworks is kept: a snapshot cannot re-learn it — callbacks
        // report an existing network's onAvailable only once (N8.2).
    )
}

/**
 * N8 P3 / N8.1: ConnectivityManager-backed [NetworkMonitor]. Seeded by
 * [refresh] from the live state (so the loop never parks while the first
 * callback is still in flight), then kept current by two watchers:
 * the default-network callback (availability + its capability stream) and
 * a TRANSPORT_VPN watcher. [create] returns null when the platform
 * refuses registration: the client then behaves exactly as before N8.
 */
class AndroidNetworkMonitor private constructor(
    private val cm: ConnectivityManager,
) : NetworkMonitor {

    private val lock = Any()
    private var monitorState = MonitorState()

    private val _state = MutableStateFlow(NetworkState(hasNetwork = false, hasVpn = false))
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    private fun apply(event: NetworkEvent) {
        val public = synchronized(lock) {
            monitorState = reduce(monitorState, event)
            NetworkState(hasNetwork = monitorState.hasNetwork, hasVpn = monitorState.hasVpn)
        }
        _state.value = public
    }

    override fun refresh() {
        val active = cm.activeNetwork
        apply(
            NetworkEvent.LiveSnapshot(
                hasNetwork = active != null,
                vpnTransport = active?.let { vpnTransportOf(it) } == true,
                liveVpn = liveVpnPresent(),
            ),
        )
    }

    /**
     * Any live network with the VPN transport. The scan backs the callback
     * trail up from the other direction: it finds a VPN the callbacks have
     * not (yet) reported, and re-derives false when every VPN is gone.
     */
    @Suppress("DEPRECATION") // allNetworks: deprecated since API 31, still functional; no non-deprecated network enumeration exists at minSdk 26
    private fun liveVpnPresent(): Boolean = cm.allNetworks.any { vpnTransportOf(it) }

    private fun vpnTransportOf(network: Network): Boolean =
        cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            apply(NetworkEvent.DefaultAvailable(vpnTransportOf(network)))
        }

        override fun onLost(network: Network) {
            apply(NetworkEvent.DefaultLost)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            apply(NetworkEvent.DefaultCapabilities(networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)))
        }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            apply(NetworkEvent.VpnAvailable(network))
        }

        override fun onLost(network: Network) {
            apply(NetworkEvent.VpnLost(network))
        }
    }

    companion object {
        fun create(context: Context): AndroidNetworkMonitor? =
            try {
                val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
                AndroidNetworkMonitor(cm).apply {
                    refresh() // seed from live state — the loop must not park on a cold callback
                    cm.registerDefaultNetworkCallback(defaultCallback)
                    cm.registerNetworkCallback(
                        NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                            // N8.1: Builder() starts from default capabilities that
                            // include NET_CAPABILITY_NOT_VPN — a VPN network never has
                            // that capability, so the request must drop it or it can
                            // never match anything (NetworkRequest.java:326-332,
                            // NetworkCapabilities.java:316,800-809).
                            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            .build(),
                        vpnCallback,
                    )
                }
            } catch (e: Exception) {
                null // registration refused → today's behaviour
            }
    }
}
