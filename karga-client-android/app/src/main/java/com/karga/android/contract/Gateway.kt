package com.karga.android.contract

import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.contract.generated.ApprovalRequestParams
import com.karga.android.contract.generated.ApprovalRespondParams
import com.karga.android.contract.generated.ApprovalResult
import com.karga.android.contract.generated.ClientCapabilitiesParams
import com.karga.android.contract.generated.ClientCapabilitiesResult
import com.karga.android.contract.generated.ConfigGetParams
import com.karga.android.contract.generated.ConfigGetResult
import com.karga.android.contract.generated.FileAttachParams
import com.karga.android.contract.generated.FileAttachResult
import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.contract.generated.GatewayMethods
import com.karga.android.contract.generated.GatewayReadyPayload
import com.karga.android.contract.generated.PingParams
import com.karga.android.contract.generated.AttachedImageResult
import com.karga.android.contract.generated.ImageAttachBytesParams
import com.karga.android.contract.generated.PingResult
import com.karga.android.contract.generated.PromptSubmitParams
import com.karga.android.contract.generated.PromptSubmitResult
import com.karga.android.contract.generated.RequestCancelPayload
import com.karga.android.contract.generated.SessionCreateParams
import com.karga.android.contract.generated.SessionCreateResult
import com.karga.android.contract.generated.SessionEventsSinceParams
import com.karga.android.contract.generated.SessionEventsSinceResult
import com.karga.android.contract.generated.SessionInterruptParams
import com.karga.android.contract.generated.SessionInterruptResult
import com.karga.android.contract.generated.SessionListParams
import com.karga.android.contract.generated.SessionListResult
import com.karga.android.contract.generated.SessionMostRecentParams
import com.karga.android.contract.generated.SessionMostRecentResult
import com.karga.android.contract.generated.SessionResumeParams
import com.karga.android.contract.generated.SessionResumeResult
import com.karga.android.contract.generated.StreamDeltaPayload
import com.karga.android.contract.generated.TranscriptMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * Typed send/request helpers over the generated models — one function per
 * Karga v1 method (the constants live in [GatewayMethods]). These build
 * wire text via [GatewayWire]; A3's transport owns ids, correlation and the
 * socket itself.
 *
 * Params are strictly the contract's schema (extra="forbid" server-side):
 * never add keys that are not in the generated params models. The one key
 * added outside them is [eventsSince]'s `replay_epoch`, which Hermes 1.0's
 * contract has and this build's snapshot does not.
 */
object Gateway {

    // ── connection lifecycle ────────────────────────────────────────────

    fun ping(id: Long): String =
        GatewayWire.request(id, GatewayMethods.PING, PingParams(), PingParams.serializer())

    fun capabilities(id: Long, serverRequests: Boolean = true): String =
        GatewayWire.request(
            id,
            GatewayMethods.CLIENT_CAPABILITIES,
            ClientCapabilitiesParams(serverRequests = serverRequests),
            ClientCapabilitiesParams.serializer(),
        )

    fun decodePing(response: GatewayFrame.Response): PingResult = response.resultAs(PingResult.serializer())

    fun decodeCapabilities(response: GatewayFrame.Response): ClientCapabilitiesResult =
        response.resultAs(ClientCapabilitiesResult.serializer())

    fun decodeGatewayReady(event: GatewayFrame.Event): GatewayReadyPayload =
        check(event.frame.params.type == GatewayEvents.GATEWAY_READY) { "not a gateway.ready event" }
            .let { event.payloadAs(GatewayReadyPayload.serializer()) }

    // ── session lifecycle (brief 6c: one continuous thread) ─────────────

    fun sessionCreate(id: Long, params: SessionCreateParams): String =
        GatewayWire.request(id, GatewayMethods.SESSION_CREATE, params, SessionCreateParams.serializer())

    fun decodeSessionCreate(response: GatewayFrame.Response): SessionCreateResult =
        response.resultAs(SessionCreateResult.serializer())

    fun promptSubmit(id: Long, sessionId: String, text: String, queued: Boolean? = null): String =
        GatewayWire.request(
            id,
            GatewayMethods.PROMPT_SUBMIT,
            PromptSubmitParams(
                sessionId = sessionId,
                text = JsonPrimitive(text),
                queued = queued,
            ),
            PromptSubmitParams.serializer(),
        )

    /**
     * image.attach_bytes: queue one image for the NEXT turn (PROTOCOL.md v1
     * subset — photos go to vision; magic bytes decide the type, [filename]
     * only hints the extension). Call before [promptSubmit].
     */
    fun imageAttachBytes(id: Long, sessionId: String, contentBase64: String, filename: String? = null): String =
        GatewayWire.request(
            id,
            GatewayMethods.IMAGE_ATTACH_BYTES,
            ImageAttachBytesParams(sessionId = sessionId, contentBase64 = contentBase64, filename = filename),
            ImageAttachBytesParams.serializer(),
        )

    fun decodeImageAttach(response: GatewayFrame.Response): AttachedImageResult =
        response.resultAs(AttachedImageResult.serializer())

    /**
     * file.attach (N15): stage a non-image file from BYTES — `data_url`
     * carries them (the phone's storage is never gateway-visible, the
     * remote-upload path Desktop uses too); `name` labels the staged file.
     * The result's `ref_text` (`@file:attachments/...`) goes into the next
     * prompt's text. Call before [promptSubmit].
     */
    fun fileAttach(
        id: Long,
        sessionId: String,
        dataUrl: String,
        name: String,
    ): String =
        GatewayWire.request(
            id,
            GatewayMethods.FILE_ATTACH,
            FileAttachParams(sessionId = sessionId, dataUrl = dataUrl, name = name),
            FileAttachParams.serializer(),
        )

    fun decodeFileAttach(response: GatewayFrame.Response): FileAttachResult =
        response.resultAs(FileAttachResult.serializer())

    /**
     * prompt.submit acks (A8 / A7-F2): the result must carry at least one
     * field the contract knows — an ack with only unknown keys is a
     * garbage-but-shaped response and must not read as success.
     * `ignoreUnknownKeys` stays on for forward compatibility, so *extra*
     * keys remain fine.
     */
    fun decodePromptSubmit(response: GatewayFrame.Response): PromptSubmitResult {
        val result = response.frame.result
        if (result is JsonObject &&
            (0 until PromptSubmitResult.serializer().descriptor.elementsCount)
                .none { result.containsKey(PromptSubmitResult.serializer().descriptor.getElementName(it)) }
        ) {
            throw RpcException(4000, "prompt.submit ack carries no known field (keys=${result.keys})")
        }
        return response.resultAs(PromptSubmitResult.serializer())
    }

    /**
     * `session.events.since` after [lastSeen]. With [replayEpoch] the replay is asked for under the epoch the seq counts
     * in: Hermes 1.0's session authority gives each session one of its own, and answers a replay asked without it as
     * truncated, with no event (BL-09). The generated params have no such field, so the key is added to the JSON here.
     * Only a session authority is asked this way: the older wire's contract refuses a key it does not know.
     */
    fun eventsSince(id: Long, sessionId: String, lastSeen: Long, replayEpoch: String? = null): String {
        val params = SessionEventsSinceParams(sessionId = sessionId, lastSeen = lastSeen)
        if (replayEpoch == null) {
            return GatewayWire.request(id, GatewayMethods.SESSION_EVENTS_SINCE, params, SessionEventsSinceParams.serializer())
        }
        val stamped = JsonObject(
            GatewayJson.encodeToJsonElement(SessionEventsSinceParams.serializer(), params).jsonObject +
                ("replay_epoch" to JsonPrimitive(replayEpoch)),
        )
        return GatewayWire.request(id, GatewayMethods.SESSION_EVENTS_SINCE, stamped, JsonObject.serializer())
    }

    fun decodeEventsSince(response: GatewayFrame.Response): SessionEventsSinceResult =
        response.resultAs(SessionEventsSinceResult.serializer())

    /** `request.cancel` event payload — withdraws an open srq card. */
    fun decodeRequestCancel(event: GatewayFrame.Event): RequestCancelPayload =
        check(event.frame.params.type == GatewayEvents.REQUEST_CANCEL) { "not a request.cancel event" }
            .let { event.payloadAs(RequestCancelPayload.serializer()) }

    fun sessionResume(id: Long, params: SessionResumeParams): String =
        GatewayWire.request(id, GatewayMethods.SESSION_RESUME, params, SessionResumeParams.serializer())

    /**
     * N13 (Step 0): a resume reply is decoded ROW BY ROW — one value the
     * generated models do not know (a strict enum member Hermes added since
     * this build's contract snapshot, an evolved nested shape) must cost at
     * most ITS row, never all 466. Proven live-shaped: the PM's 8 Oct fixture
     * dies whole at `messages[2].labels[0].kind` and both open paths swallowed
     * the exception into a blank screen. Salvage order per row: as-is →
     * without `labels` (the only nested typed structure; a lost label costs a
     * card's emoji/app words, not the message) → dropped. A reply whose
     * `messages` is not an array, or that fails decode after salvage, throws
     * as before — the open paths' degrade rule (N13 Fix 2) turns that into a
     * visible status line, never a silent blank.
     *
     * HQ4-08 (X1-A): each row is decoded ONCE, straight into the result. The old
     * shape probed every row with a throwaway decode, then decoded the whole
     * reply again — measured 1.86 ms vs 0.47 ms single-pass on a real 466-row
     * payload, and it ran on the caller's (Main) thread at the exact moment the
     * thread is painted. The small envelope (info, counts, inflight, queued, …)
     * is decoded with an empty `messages` array and the rows are attached.
     */
    fun decodeSessionResume(response: GatewayFrame.Response): SessionResumeResult {
        response.frame.error?.let { throw RpcException(it.code, it.message, it.data) }
        val raw: JsonElement = checkNotNull(response.frame.result) { "response without result or error" }
        val result = raw as? JsonObject
            ?: return GatewayJson.decodeFromJsonElement(SessionResumeResult.serializer(), raw)
        val messages = result["messages"] as? JsonArray
            ?: return GatewayJson.decodeFromJsonElement(SessionResumeResult.serializer(), result)
        val rows = ArrayList<TranscriptMessage>(messages.size)
        for (element in messages) {
            val row = runCatching { GatewayJson.decodeFromJsonElement(TranscriptMessage.serializer(), element) }
                .recoverCatching { failure ->
                    val stripped = (element as? JsonObject)
                        ?.takeIf { it.containsKey("labels") }
                        ?.let { JsonObject(it.toMutableMap().apply { remove("labels") }) }
                        ?: throw failure
                    GatewayJson.decodeFromJsonElement(TranscriptMessage.serializer(), stripped)
                }
                .getOrNull() // undecodable even stripped: the row is dropped, never the reply
            if (row != null) rows.add(row)
        }
        val envelope = JsonObject(result.toMutableMap().apply { put("messages", JsonArray(emptyList())) })
        return GatewayJson.decodeFromJsonElement(SessionResumeResult.serializer(), envelope).copy(messages = rows)
    }

    fun sessionList(id: Long, params: SessionListParams = SessionListParams()): String =
        GatewayWire.request(id, GatewayMethods.SESSION_LIST, params, SessionListParams.serializer())

    fun decodeSessionList(response: GatewayFrame.Response): SessionListResult =
        response.resultAs(SessionListResult.serializer())

    /**
     * D8: `session.delete {session_id, profile}` — deletes one STORED session +
     * its transcripts upstream (methods_session.py:1179; `params.profile`
     * selects the profile store, methods_session.py:1191); refuses the ACTIVE
     * session (4023) and 404s unknown ids (4007). No bulk method exists.
     */
    fun sessionDelete(id: Long, sessionId: String, profile: String? = null): String =
        GatewayWire.request(
            id,
            GatewayMethods.SESSION_DELETE,
            com.karga.android.contract.generated.SessionDeleteParams(sessionId = sessionId, profile = profile),
            com.karga.android.contract.generated.SessionDeleteParams.serializer(),
        )

    fun decodeSessionDelete(response: GatewayFrame.Response): com.karga.android.contract.generated.SessionDeleteResult =
        response.resultAs(com.karga.android.contract.generated.SessionDeleteResult.serializer())

    /**
     * D8 PM live check: `session.active_list` — the LOADED chats. A finished
     * chat stays loaded (delete → 4023); only `idle` rows may close→delete.
     */
    fun sessionActiveList(id: Long, profile: String? = null): String =
        GatewayWire.request(
            id,
            GatewayMethods.SESSION_ACTIVE_LIST,
            com.karga.android.contract.generated.SessionActiveListParams(profile = profile),
            com.karga.android.contract.generated.SessionActiveListParams.serializer(),
        )

    fun decodeSessionActiveList(response: GatewayFrame.Response): com.karga.android.contract.generated.SessionActiveListResult =
        response.resultAs(com.karga.android.contract.generated.SessionActiveListResult.serializer())

    /** D8 PM live check: `session.close {session_id: <active-row id>}` — the
     *  idle-loaded chat must be closed before session.delete can take it. */
    fun sessionClose(id: Long, sessionId: String): String =
        GatewayWire.request(
            id,
            GatewayMethods.SESSION_CLOSE,
            com.karga.android.contract.generated.SessionCloseParams(sessionId = sessionId),
            com.karga.android.contract.generated.SessionCloseParams.serializer(),
        )

    fun decodeSessionClose(response: GatewayFrame.Response): com.karga.android.contract.generated.SessionCloseResult =
        response.resultAs(com.karga.android.contract.generated.SessionCloseResult.serializer())

    fun sessionMostRecent(id: Long, params: SessionMostRecentParams = SessionMostRecentParams()): String =
        GatewayWire.request(id, GatewayMethods.SESSION_MOST_RECENT, params, SessionMostRecentParams.serializer())

    fun decodeSessionMostRecent(response: GatewayFrame.Response): SessionMostRecentResult =
        response.resultAs(SessionMostRecentResult.serializer())

    fun sessionInterrupt(id: Long, sessionId: String): String =
        GatewayWire.request(
            id,
            GatewayMethods.SESSION_INTERRUPT,
            SessionInterruptParams(sessionId = sessionId),
            SessionInterruptParams.serializer(),
        )

    fun decodeSessionInterrupt(response: GatewayFrame.Response): SessionInterruptResult =
        response.resultAs(SessionInterruptResult.serializer())

    fun configGet(id: Long, key: String, params: ConfigGetParams): String =
        GatewayWire.request(id, GatewayMethods.CONFIG_GET, params, ConfigGetParams.serializer())

    fun decodeConfigGet(response: GatewayFrame.Response): ConfigGetResult =
        response.resultAs(ConfigGetResult.serializer())

    // ── streaming payloads (message thread rendering) ───────────────────

    fun decodeMessageDelta(event: GatewayFrame.Event): StreamDeltaPayload =
        check(event.frame.params.type == GatewayEvents.MESSAGE_DELTA) { "not a message.delta event" }
            .let { event.payloadAs(StreamDeltaPayload.serializer()) }

    // ── approvals (the agent asking V) ──────────────────────────────────

    fun decodeApproval(request: GatewayFrame.ServerRequest): ApprovalRequestParams {
        check(request.frame.method == "approval") { "not an approval request" }
        return GatewayJson.decodeFromJsonElement(ApprovalRequestParams.serializer(), request.frame.params)
    }

    /** Answer an approval server request with a plain response frame (Framing kind 3). */
    fun approvalAnswer(srqId: String, choice: ApprovalChoice, all: Boolean? = null): String =
        GatewayWire.srqAnswer(srqId, ApprovalResult(choice = choice, all = all), ApprovalResult.serializer())

    /** The `approval.respond` RPC variant (request_id-based, not srq-frame based). */
    fun approvalRespond(
        id: Long,
        sessionId: String,
        requestId: String,
        choice: ApprovalChoice,
        all: Boolean? = null,
    ): String =
        GatewayWire.request(
            id,
            GatewayMethods.APPROVAL_RESPOND,
            ApprovalRespondParams(
                sessionId = sessionId,
                requestId = requestId,
                choice = GatewayJson.encodeToJsonElement(ApprovalChoice.serializer(), choice)
                    .jsonPrimitive.content,
                all = all,
            ),
            ApprovalRespondParams.serializer(),
        )
}
