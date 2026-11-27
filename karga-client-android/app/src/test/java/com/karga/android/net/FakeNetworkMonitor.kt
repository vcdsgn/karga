package com.karga.android.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** N8 P3 test double: the reconnect loop sees exactly what the test sets. */
class FakeNetworkMonitor(
    initial: NetworkState = NetworkState(hasNetwork = false, hasVpn = false),
) : NetworkMonitor {

    private val _state = MutableStateFlow(initial)
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    /**
     * N8.1: what [refresh] installs — the JVM fake has no platform to
     * re-read, so the test scripts the live reading. Null = no-op.
     */
    var nextRefresh: NetworkState? = null

    override fun refresh() {
        nextRefresh?.let { _state.value = it }
    }

    fun setNetwork(up: Boolean) {
        _state.value = _state.value.copy(hasNetwork = up)
    }

    fun setVpn(up: Boolean) {
        _state.value = _state.value.copy(hasVpn = up)
    }
}
