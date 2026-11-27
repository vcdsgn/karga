package com.karga.android.net

import com.karga.android.pairing.KargaPairingUri
import com.karga.android.pairing.PairingOffer
import com.karga.android.pairing.PairingResult
import com.karga.android.pairing.userMessage

/**
 * Scan-to-pair state machine on the Karga v1 contract (the only pairing path since KARGA-CUT2). Only [State.Paired]
 * means the device was admitted; every other outcome leaves the user on a
 * message they can act on.
 */
class QrPairingController(
    private val join: suspend (offer: PairingOffer, signer: DeviceKeySigner) -> PairingResult,
) {
    sealed interface State {
        data object Idle : State
        data class Pairing(val offer: PairingOffer) : State
        data class Paired(val fingerprint: String, val payload: PairingOffer) : State
        data class Failed(val reason: String) : State
        /** Camera permission denied — manual steps remain the path. */
        data object CameraDenied : State
    }

    private var _state: State = State.Idle
    val state: State get() = _state

    fun onCameraPermissionDenied() {
        _state = State.CameraDenied
    }

    fun onDismissed() {
        _state = State.Idle
    }

    /** Scan delivered a URI: parse as Karga v1, sign and join, then settle. */
    suspend fun onScanned(uri: String, signer: DeviceKeySigner): State {
        val offer = KargaPairingUri.parse(uri).getOrNull()
        if (offer == null) {
            _state = State.Failed("Not a supported pairing QR")
            return _state
        }
        _state = State.Pairing(offer)
        val result = runCatching { join(offer, signer) }.getOrElse { PairingResult.Failed }
        _state = when (result) {
            is PairingResult.Paired -> State.Paired(result.fingerprint, offer)
            else -> State.Failed(result.userMessage())
        }
        return _state
    }
}
