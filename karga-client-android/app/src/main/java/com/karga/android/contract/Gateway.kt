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
import com.karga.android.contract.generated.CanonicalAttachment
import com.karga.android.contract.generated.ImageAttachBytesParams
import com.karga.android.contract.generated.PingResult
import com.karga.android.contract.generated.PromptSubmitParams
import com.karga.android.contract.generated.PromptSubmitResult
import com.karga.android.contract.generated.PromptSubmitStatus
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Typed send/request helpers over the generated models — one function per
 * Karga v1 method (the constants live in [GatewayMethods]). These build
 * wire text via [GatewayWire]; A3's transport owns ids, correlation and the
 * socket itself.
 *
 * Params are strictly the contract's schema (extra="forbid" server-side):
 * never add keys that are not in the generated params models. The models are cut from Hermes 1.1.0's contract and
 * hold both wires (BL-41): a key only the canonical wire knows (`submission_id`, `attachments`, `replay_epoch`) is
 * a generated field too, sent only to a session authority.
 */
object Gateway {

    /** A picture a `prompt.submit` names (BL-12): where `image.attach_bytes` keeps it, and the type the server read from it. */
    data class Attachment(val path: String, val mime: String)

    /** An `image.attach_bytes` answer as the chat reads it (BL-12): whether the server took the picture, and where it keeps it with its type. */
    data class AttachedImage(val attached: Boolean, val path: String?, val mime: String?)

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

    /**
     * `prompt.submit` as the contract has it. With [submissionId] (BL-11) the frame carries the phone's own
     * `submission_id`, a field of the canonical wire: a repeat under it is answered with the same admission. Only a
     * session authority is asked this way; the older wire's contract refuses a key it does not know. With
     * [attachments] (BL-12) the frame names the message's pictures as `{path, mime}`, and Hermes takes exactly those,
     * whatever else was staged; an empty list is refused, so none is sent without one.
     */
    fun promptSubmit(
        id: Long,
        sessionId: String,
        text: String,
        queued: Boolean? = null,
        submissionId: String? = null,
        attachments: List<Attachment> = emptyList(),
    ): String = GatewayWire.request(
        id,
        GatewayMethods.PROMPT_SUBMIT,
        PromptSubmitParams(
            sessionId = sessionId,
            text = JsonPrimitive(text),
            queued = queued,
            submissionId = submissionId,
            attachments = attachments.takeIf { it.isNotEmpty() }?.map { CanonicalAttachment(path = it.path, mime = it.mime) },
        ),
        PromptSubmitParams.serializer(),
    )

    /** `runtime.describe`, once per socket (BL-12): the frame has no params at all, so no bot is put on it. */
    fun runtimeDescribe(id: Long): String = GatewayWire.request(id, GatewayMethods.RUNTIME_DESCRIBE)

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

    /**
     * An `image.attach_bytes` answer (BL-12): the `mime` the server read from the bytes is the canonical wire's, and the
     * older wire says none: a `prompt.submit` names the picture as `{path, mime}`.
     */
    fun decodeImageAttach(response: GatewayFrame.Response): AttachedImage =
        response.resultAs(AttachedImageResult.serializer()).let { AttachedImage(it.attached, it.path, it.mime) }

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
     * What a `prompt.submit` answer says of the admission (BL-11): the result the contract knows, and the admission's
     * [word] — `admission` when karga-core puts Hermes' own beside `status`, else `status` itself.
     */
    data class PromptAdmission(val result: PromptSubmitResult, val word: String?) {
        /** The admission started: the turn runs under this submission, or ran. */
        val started: Boolean get() = word == "started"

        /** The admission is over: the turn ran and ended, or was lost with a restart. There is nothing left to wait for. */
        val over: Boolean get() = word == "terminal" || word == "unknown"
    }

    /**
     * A `prompt.submit` answer, read tolerantly (BL-11). The word of the admission is `admission` when the answer has
     * it, else `status`, read as it came: a repeat is answered `started`, `queued`, `terminal` or `unknown`, and a
     * karga-core from before passed Hermes' word through as `status`, where this contract knows only streaming,
     * queued, steered and redirected. Such a word used to fail the whole decode, and the send ended as interrupted.
     * The rest of the answer is read as before; an unknown word leaves [PromptSubmitResult.status] unset.
     */
    fun decodeAdmission(response: GatewayFrame.Response): PromptAdmission {
        val result = response.frame.result as? JsonObject ?: return PromptAdmission(decodePromptSubmit(response), null)
        fun word(key: String): String? = (result[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val status = word("status")
        val admission = word("admission") ?: status
        val known = status == null || runCatching { GatewayJson.decodeFromJsonElement(PromptSubmitStatus.serializer(), JsonPrimitive(status)) }.isSuccess
        if (known) return PromptAdmission(decodePromptSubmit(response), admission)
        // the rest is read when it holds a field the contract knows; a word alone is the answer (nothing is claimed of a turn)
        val fields = PromptSubmitResult.serializer().descriptor
        val names = (0 until fields.elementsCount).map(fields::getElementName).toSet()
        val rest = if (result.keys.any { it != "status" && it in names }) {
            decodePromptSubmit(GatewayFrame.Response(response.frame.copy(result = JsonObject(result - "status"))))
        } else {
            PromptSubmitResult()
        }
        return PromptAdmission(rest, admission)
    }

    /**
     * `session.events.since` after [lastSeen]. With [replayEpoch] the replay is asked for under the epoch the seq counts
     * in: Hermes 1.0's session authority gives each session one of its own, and answers a replay asked without it as
     * truncated, with no event (BL-09). Only a session authority is asked this way: the older wire's contract refuses
     * a key it does not know.
     */
    fun eventsSince(id: Long, sessionId: String, lastSeen: Long, replayEpoch: String? = null): String =
        GatewayWire.request(
            id,
            GatewayMethods.SESSION_EVENTS_SINCE,
            SessionEventsSinceParams(sessionId = sessionId, lastSeen = lastSeen, replayEpoch = replayEpoch),
            SessionEventsSinceParams.serializer(),
        )

    fun decodeEventsSince(response: GatewayFrame.Response): SessionEventsSinceResult =
        response.resultAs(SessionEventsSinceResult.serializer())

    /** `request.cancel` event payload — withdraws an open srq card. */
    fun decodeRequestCancel(event: GatewayFrame.Event): RequestCancelPayload =
        check(event.frame.params.type == GatewayEvents.REQUEST_CANCEL) { "not a request.cancel event" }
            .let { event.payloadAs(RequestCancelPayload.serializer()) }

    fun sessionResume(id: Long, params: SessionResumeParams): String =
        GatewayWire.request(id, GatewayMethods.SESSION_RESUME, params, SessionResumeParams.serializer())

    /**
     * An admission Hermes 1.0 lists in a `session.resume` answer's `pending` (BL-11): the message under [inputId],
     * which is the `submission_id` the phone sent it under, [started] as the turn that runs or waiting in the queue
     * ([queued]), or of a standing the apps do not know; [text] as it went in, and [steering] when it is on its way
     * into the running turn. Turns are told apart by it, never by text: two messages can say the same thing.
     */
    data class PendingAdmission(val admissionId: String?, val status: String, val inputId: String?, val text: String?, val steering: Boolean = false) {
        val started: Boolean get() = status == "started"
        val queued: Boolean get() = status == "queued"
    }

    /**
     * What a `session.resume` answer says of the chat's messages by identity (BL-11), as Hermes 1.0's canonical wire
     * says it. [pending] is the admissions not over yet, in order, and [rowIds] the submissions
     * each row the answer kept was sent under: a user's row one, several when they were joined into it, any other none.
     * Both null when the answer lists no `pending`: the older wire, where turns are told apart as before.
     */
    class ResumeIds(val pending: List<PendingAdmission>?, val rowIds: List<List<String>>?) {
        /** The answer lists the admissions: the wire of ids. Else the older wire, and nothing here is to be trusted. */
        val listed: Boolean get() = pending != null

        /** The admission of the turn that runs: the first started one that is not on its way into a turn. */
        val started: PendingAdmission? get() = pending?.firstOrNull { it.started && !it.steering }

        val queued: List<PendingAdmission> get() = pending.orEmpty().filter { it.queued && !it.steering }
    }

    /** A `session.resume` answer: the result the contract knows, and what it says by identity beside it. */
    class ResumeAnswer(val result: SessionResumeResult, val ids: ResumeIds) {
        operator fun component1(): SessionResumeResult = result
        operator fun component2(): ResumeIds = ids
    }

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
     *
     * BL-11: read tolerantly beside the rows, raw as they came, what Hermes 1.0 says of the chat by identity
     * ([ResumeIds]): `pending`, and each user row's `display_metadata.submission_id` (`submission_ids` when
     * several were joined into the row). A row the salvage dropped has no entry; the older wire lists nothing.
     * The hand reader of `pending` stays although the model has the field: it asks less of an admission (its status
     * alone must be there), where the model requires nine fields and would drop the entry.
     *
     * BL-41: the envelope is read [lenient]ly: a part the model cannot read (`todo_state` in other words than the
     * contract's) is left out, and the rows open as they are.
     *
     * BL-22: the session authority's wire (0.23.4 to 1.1.0) sends the RAW rows, which the model reads but knows no call
     * of: a call is on the assistant row before it (`tool_calls`, several in one row), and the tool's row has the whole
     * result as `content`, its `tool_call_id` and its `tool_name`, and no `name`, `args` or `context`. Each tool row is
     * filled here, from the element already read: `name` from the row, else its call's, else `tool_name`; `args` from the
     * row, else its call's `arguments` when they are the text of a JSON object. The calls are remembered by id as their
     * rows come, before the rows that answer them, and dropped with the decode; nothing of a row is kept twice. The
     * older wire's display rows carry all three and are left as they are.
     */
    fun decodeSessionResume(response: GatewayFrame.Response): ResumeAnswer {
        response.frame.error?.let { throw RpcException(it.code, it.message, it.data) }
        val raw: JsonElement = checkNotNull(response.frame.result) { "response without result or error" }
        val result = raw as? JsonObject
            ?: return ResumeAnswer(lenient(SessionResumeResult.serializer(), raw), ResumeIds(null, null))
        val messages = result["messages"] as? JsonArray
            ?: return ResumeAnswer(lenient(SessionResumeResult.serializer(), result), ResumeIds(pendingOf(result), null))
        val rows = ArrayList<TranscriptMessage>(messages.size)
        val rowIds = ArrayList<List<String>>(messages.size)
        // BL-22: the calls the assistant rows before made, by id, for the tool rows that answer them
        val calls = HashMap<String, StatedCall>()
        for (element in messages) {
            val stated = element as? JsonObject
            if (stated != null) rememberCalls(stated, calls)
            val row = runCatching { GatewayJson.decodeFromJsonElement(TranscriptMessage.serializer(), element) }
                .recoverCatching { failure ->
                    val stripped = (element as? JsonObject)
                        ?.takeIf { it.containsKey("labels") }
                        ?.let { JsonObject(it.toMutableMap().apply { remove("labels") }) }
                        ?: throw failure
                    GatewayJson.decodeFromJsonElement(TranscriptMessage.serializer(), stripped)
                }
                .getOrNull() // undecodable even stripped: the row is dropped, never the reply
            if (row != null) {
                rows.add(if (row.role == "tool" && stated != null) withItsCall(row, stated, calls) else row)
                // BL-11: whose message the row is, when it is a user's and Hermes says so
                rowIds += if (row.role == "user") (element as? JsonObject)?.let(::submissionIdsOf).orEmpty() else emptyList()
            }
        }
        val envelope = JsonObject(result.toMutableMap().apply { put("messages", JsonArray(emptyList())) })
        val decoded = lenient(SessionResumeResult.serializer(), envelope).copy(messages = rows)
        return ResumeAnswer(decoded, ResumeIds(pendingOf(result), rowIds))
    }

    /**
     * BL-22: a call an assistant row makes, as the raw wire states it. [args] is its `arguments`, read once, when they are
     * the text of a JSON object; else none. BL-66: read when a row asks for them, not when the call is remembered, and
     * kept: the row's target and, when the row is opened, its detail read the same object.
     */
    private class StatedCall(val name: String?, val arguments: String?) {
        val args: JsonObject? by lazy {
            arguments?.trim()?.takeIf { it.startsWith("{") }?.let { runCatching { GatewayJson.parseToJsonElement(it) }.getOrNull() as? JsonObject }
        }
    }

    /** BL-22: the calls of an assistant row's `tool_calls`, by id, for the tool rows that answer them. A row the decode drops still made them. */
    private fun rememberCalls(row: JsonObject, calls: MutableMap<String, StatedCall>) {
        val toolCalls = row["tool_calls"] as? JsonArray ?: return
        for (call in toolCalls) {
            val id = (call as? JsonObject)?.word("id") ?: continue
            val function = call["function"] as? JsonObject
            calls[id] = StatedCall(function?.word("name"), function?.word("arguments"))
        }
    }

    /** BL-22: a tool row with its call found: the row's own name and arguments where it has them (the older wire's display rows), else its call's, else its `tool_name`. */
    private fun withItsCall(row: TranscriptMessage, raw: JsonObject, calls: Map<String, StatedCall>): TranscriptMessage {
        val call = raw.word("tool_call_id")?.let(calls::get)
        val name = row.name?.takeIf { it.isNotBlank() } ?: call?.name ?: raw.word("tool_name")
        val args = row.args ?: call?.args
        return if (name == row.name && args === row.args) row else row.copy(name = name, args = args)
    }

    private fun JsonObject.word(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    /** BL-11: the `pending` of a resume's answer, each admission as it came; null when the answer lists none. */
    private fun pendingOf(result: JsonObject): List<PendingAdmission>? {
        val listed = result["pending"] as? JsonArray ?: return null
        return listed.mapNotNull { element ->
            val admission = element as? JsonObject ?: return@mapNotNull null
            fun word(key: String): String? = (admission[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            PendingAdmission(
                admissionId = word("admission_id"),
                status = word("status") ?: return@mapNotNull null,
                inputId = word("input_id"),
                text = word("text"),
                steering = (admission["steering"] as? JsonPrimitive)?.booleanOrNull == true,
            )
        }
    }

    /** BL-11: the submissions a user's row was sent under: `display_metadata.submission_id`, or `submission_ids` when several were joined into the row. */
    private fun submissionIdsOf(row: JsonObject): List<String> {
        val metadata = row["display_metadata"] as? JsonObject ?: return emptyList()
        val several = metadata["submission_ids"] as? JsonArray
        if (several != null) return several.mapNotNull { (it as? JsonPrimitive)?.takeIf { it.isString }?.content }
        return listOfNotNull((metadata["submission_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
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

    /** Read [lenient]ly (BL-41): a kind, an effect or a boundary of a later Hermes is left out; the card still comes up. */
    fun decodeApproval(request: GatewayFrame.ServerRequest): ApprovalRequestParams {
        check(request.frame.method == "approval") { "not an approval request" }
        return lenient(ApprovalRequestParams.serializer(), request.frame.params)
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
