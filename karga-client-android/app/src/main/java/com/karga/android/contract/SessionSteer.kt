package com.karga.android.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire types for two RPCs as their callers read them (`session.steer`, `process.stop`). The generated models of both
 * exist since the cut from Hermes 1.1.0 (BL-41: `SessionCorrectionResult`, `ProcessStopResult`); these stay until
 * the callers move to them. Shapes are copied verbatim from the gateway contract
 * (gateway-contract.openrpc.json: SessionCorrectionResult / ProcessStopResult) and decoded through the same
 * tolerant [kotlinx.serialization] path.
 */
@Serializable
data class SessionSteerResult(
    /** CorrectionStatus on the wire: "queued" (accepted), "rejected" (session idle). */
    val status: String,
    val text: String? = null,
)

@Serializable
data class ProcessStopResult(
    /** How many background processes were killed (`/stop`). */
    val killed: Int = 0,
)
