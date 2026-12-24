package com.karga.android.net

import com.karga.android.contract.generated.ApprovalRequestParams
import com.karga.android.contract.generated.ClarifyRequestParams
import com.karga.android.contract.generated.SecretRequestParams
import com.karga.android.contract.generated.ServerRequestMethods
import com.karga.android.contract.generated.SudoRequestParams
import com.karga.android.contract.generated.VaultCodeRequestParams
import com.karga.android.contract.generated.VaultSaveLoginRequestParams
import com.karga.android.contract.generated.VaultUnlockRequestParams
import kotlinx.serialization.json.JsonObject

/**
 * A server→client request (PROTOCOL.md Framing kind 3, `srq-…` id): the
 * agent asking V something. Surfaced on [GatewayClient.prompts]; the UI
 * answers via the client's `respond*` functions, which send plain JSON-RPC
 * response frames carrying the same id.
 *
 * [Cancelled] is the `request.cancel` withdrawal — not answerable, it tells
 * the UI to dismiss a card that is still open.
 */
sealed interface AgentPrompt {

    /** The `srq-<12hex>` frame id — the handle answers must echo. */
    val srqId: String

    /** Owning session, when the request carries one (routing per PROTOCOL.md Gotchas). */
    val sessionId: String?

    /** Answerable requests. */
    sealed interface Active : AgentPrompt

    /** Dangerous command; params redacted server-side — render what's sent. */
    data class Approval(override val srqId: String, val params: ApprovalRequestParams) : Active {
        override val sessionId: String? get() = params.sessionId
    }

    /** Single question/choices or a batch (`questions`). */
    data class Clarify(override val srqId: String, val params: ClarifyRequestParams) : Active {
        override val sessionId: String? get() = params.sessionId
    }

    /** Masked secret input (never logged). */
    data class Secret(override val srqId: String, val params: SecretRequestParams) : Active {
        override val sessionId: String? get() = params.sessionId
    }

    /** Sudo password (original command included, redacted). */
    data class Sudo(override val srqId: String, val params: SudoRequestParams) : Active {
        override val sessionId: String? get() = params.sessionId
    }

    /** One-time vault code. */
    data class VaultCode(override val srqId: String, val params: VaultCodeRequestParams) : Active {
        override val sessionId: String? get() = params.sessionId
    }

    /** Vault master unlock. */
    data class VaultUnlock(override val srqId: String, val params: VaultUnlockRequestParams) : Active {
        override val sessionId: String? get() = params.sessionId
    }

    /** Save-login confirmation. */
    data class VaultSaveLogin(override val srqId: String, val params: VaultSaveLoginRequestParams) : Active {
        override val sessionId: String? get() = params.sessionId
    }

    /**
     * Anything else — desktop-pane bridges (`terminal.read`, `preview.read`,
     * `window.read`, `tour`, …) and future methods. Answer with
     * `GatewayClient.respondUnsupported` so the agent thread never stalls.
     */
    data class Generic(
        override val srqId: String,
        val method: String,
        val params: JsonObject,
    ) : Active {
        override val sessionId: String? get() = null
    }

    /** `request.cancel` — the request was withdrawn; dismiss the card. */
    data class Cancelled(
        override val srqId: String,
        override val sessionId: String?,
        val method: String,
        val reason: String,
    ) : AgentPrompt

    companion object {
        /** Decode an srq frame (or an `open_requests` replay entry) into its typed shape. */
        fun decode(srqId: String, method: String, params: JsonObject): Active = when (method) {
            ServerRequestMethods.APPROVAL ->
                Approval(srqId, decodeParams(params, ApprovalRequestParams.serializer()))
            ServerRequestMethods.CLARIFY ->
                Clarify(srqId, decodeParams(params, ClarifyRequestParams.serializer()))
            ServerRequestMethods.SUDO ->
                Sudo(srqId, decodeParams(params, SudoRequestParams.serializer()))
            ServerRequestMethods.SECRET ->
                Secret(srqId, decodeParams(params, SecretRequestParams.serializer()))
            ServerRequestMethods.VAULT_CODE ->
                VaultCode(srqId, decodeParams(params, VaultCodeRequestParams.serializer()))
            ServerRequestMethods.VAULT_UNLOCK_PROMPT ->
                VaultUnlock(srqId, decodeParams(params, VaultUnlockRequestParams.serializer()))
            ServerRequestMethods.VAULT_SAVE_LOGIN ->
                VaultSaveLogin(srqId, decodeParams(params, VaultSaveLoginRequestParams.serializer()))
            else -> Generic(srqId, method, params)
        }

        /** Read [lenient]ly (BL-41): a key of a later Hermes, or an object without what this contract requires, is left out. */
        private fun <T> decodeParams(params: JsonObject, serializer: kotlinx.serialization.KSerializer<T>): T =
            com.karga.android.contract.lenient(serializer, params)
    }
}
