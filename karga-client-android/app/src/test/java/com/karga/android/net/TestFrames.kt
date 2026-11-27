package com.karga.android.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Frame-building helpers shared by the A3 net tests. */
object TestFrames {

    /** The real captured gateway.ready frame (contract fixture), re-epoched. */
    fun gatewayReady(epoch: String): String = resource("gateway_ready.json")
        .replace("\"57f384cf9c3443c3a66300761f748e97\"", "\"$epoch\"")

    fun approvalRequest(): String = resource("approval_request.json")

    fun messageDelta(sessionId: String, seq: Long, text: String = "delta"): String = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"message.delta","session_id":"$sessionId","seq":$seq,"payload":{"text":"$text"}}}
    """.trimIndent()

    fun messageComplete(sessionId: String, seq: Long): String = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"message.complete","session_id":"$sessionId","seq":$seq,"payload":{"text":"done","status":"ok"}}}
    """.trimIndent()

    // ── R2-g2D: the tool + subagent event builders (the reducer path) ──

    fun messageStart(sessionId: String, seq: Long): String = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"message.start","session_id":"$sessionId","seq":$seq,"payload":{"stream":true}}}
    """.trimIndent()

    fun toolStart(sessionId: String, seq: Long, toolId: String, name: String, context: String? = null, argsText: String? = null): String = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"tool.start","session_id":"$sessionId","seq":$seq,
          "payload":{"tool_id":"$toolId","name":"$name","context":${jsonStr(context)},"args_text":${jsonStr(argsText)}}}}
    """.trimIndent()

    fun toolComplete(
        sessionId: String,
        seq: Long,
        toolId: String,
        name: String,
        durationS: Double,
        resultJson: String = "null",
    ): String = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"tool.complete","session_id":"$sessionId","seq":$seq,
          "payload":{"tool_id":"$toolId","name":"$name","duration_s":$durationS,"result":$resultJson}}}
    """.trimIndent()

    fun subagentEvent(
        sessionId: String,
        seq: Long,
        type: String,
        goal: String,
        taskIndex: Int,
        taskCount: Int,
        toolPreview: String? = null,
        durationSeconds: Double? = null,
    ): String = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"$type","session_id":"$sessionId","seq":$seq,
          "payload":{"goal":"$goal","task_index":$taskIndex,"task_count":$taskCount,
            "tool_preview":${jsonStr(toolPreview)},"duration_seconds":${durationSeconds ?: "null"}}}}
    """.trimIndent()

    private fun jsonStr(s: String?): String = if (s == null) "null" else "\"$s\""

    fun requestCancel(srqId: String, method: String = "approval", reason: String = "superseded"): String = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"request.cancel","session_id":"s-x","payload":{"id":"$srqId","method":"$method","reason":"$reason"}}}
    """.trimIndent()

    fun srqFrame(id: String, method: String, paramsJson: String): String =
        """{"jsonrpc":"2.0","id":"$id","method":"$method","params":$paramsJson}"""

    /** A response frame answering [sentWire]'s numeric id with [resultJson]. */
    fun respondTo(sentWire: String, resultJson: String): String {
        val id = Json.parseToJsonElement(sentWire).jsonObject.getValue("id").jsonPrimitive.content
        return """{"jsonrpc":"2.0","id":$id,"result":$resultJson}"""
    }

    fun respondErrorTo(sentWire: String, code: Int, message: String): String {
        val id = Json.parseToJsonElement(sentWire).jsonObject.getValue("id").jsonPrimitive.content
        return """{"jsonrpc":"2.0","id":$id,"error":{"code":$code,"message":"$message"}}"""
    }

    fun eventsSinceResult(
        epoch: String,
        latestSeq: Long,
        eventsJson: String = "[]",
        openRequestsJson: String = "[]",
        truncated: Boolean = false,
    ): String {
        val eventCount = Json.parseToJsonElement(eventsJson).jsonArray.size
        return """{"count":$eventCount,"epoch":"$epoch","events":$eventsJson,
         "latest_seq":$latestSeq,"open_requests":$openRequestsJson,"truncated":$truncated}"""
            .trimIndent().replace("\n", "")
    }

    private fun resource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("contract/$name")!!.readBytes().decodeToString()
}
