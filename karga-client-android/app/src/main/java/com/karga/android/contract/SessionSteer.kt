package com.karga.android.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Hand-written wire types for the two A1 RPCs that are outside the generated
 * v1 method subset (`android/tools/gen_contract.py` METHODS — owned by another
 * lane). Shapes are copied verbatim from the gateway contract
 * (gateway-contract.openrpc.json: SessionCorrectionResult / ProcessStopResult)
 * and decoded through the same tolerant [kotlinx.serialization] path.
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
