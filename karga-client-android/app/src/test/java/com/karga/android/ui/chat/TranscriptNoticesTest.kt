package com.karga.android.ui.chat

import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A `user` row is not always V: Hermes stores its own notes under that role and labels them. These pin which rows
 * are his and which are a quiet line (issue #5), with the row shapes taken from a long-lived install.
 */
class TranscriptNoticesTest {

    private fun row(text: String?, kind: String? = null) = TranscriptMessage(role = "user", text = text, displayKind = kind)
    private fun reply(text: String) = TranscriptMessage(role = "assistant", text = text)

    @Test
    fun `the labels are recognised whatever the text says`() {
        val text = "Background process proc_c80a477c948b completed normally (exit code 0)."
        for (kind in listOf("internal_notification", "process_complete", "async_delegation_complete", "model_switch", "skill_invocation", "auto_continue")) {
            assertEquals(kind, text, noticeText(text, kind))
        }
    }

    @Test
    fun `a failed-turn row is not a notice`() {
        // Hermes writes `failed_turn` on the assistant row that closes a failed turn, never on a user row; it is
        // read by transcriptTurns as the turn's end (karga-dev #13), not as a quiet line
        assertNull(noticeText("Your request was not processed.", "failed_turn"))
    }

    @Test
    fun `his own messages are not notices`() {
        assertNull(noticeText("summarise the notes", null))
        assertNull(noticeText("sure goahead", "steer"))
        assertNull(noticeText("a row under a label this app has not seen", "some_new_label"))
    }

    @Test
    fun `rows stored before labels existed are known by how they open`() {
        val openers = listOf(
            "[IMPORTANT: Background process proc_df3bdd884c49 exited (exit code 1).",
            "[IMPORTANT: 4 background processes completed for this session.",
            "[IMPORTANT: The user has invoked the \"reddit-reading\" skill, indicating they want you to follow its instructions.",
            "[System: The active model for this chat has changed to glm-5.3 via provider zai.]",
            "[System note: Your previous turn was interrupted before you could process the last tool result.]",
            "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below.",
            "[Continuing toward your standing goal]",
            "[STILL IN PROGRESS — this is the active request, restated after the compaction boundary.]",
            "[Your active task list was preserved across context compression]",
            "[Background process proc_1 heartbeat]",
            "[Cronjob \"nightly\" fired]",
            "[ASYNC DELEGATION BATCH COMPLETE — deleg_036bbf2b]",
        )
        for (text in openers) {
            assertEquals(text, text, noticeText(text, null))
        }
    }

    @Test
    fun `a compaction summary is a notice even where Hermes labelled it a steer`() {
        val text = "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted into the summary below."
        assertEquals(text, noticeText(text, "steer"))
    }

    @Test
    fun `the quiet line is Hermes' own first line without its bracket`() {
        assertEquals(
            QuietNotice("Background process proc_c80a477c948b completed normally (exit code 0).", "Command: sleep 35"),
            quietNotice("[IMPORTANT: Background process proc_c80a477c948b completed normally (exit code 0).\nCommand: sleep 35"),
        )
        assertEquals(
            QuietNotice("The active model for this chat has changed to glm-5.3 via provider zai.", null),
            quietNotice("[System: The active model for this chat has changed to glm-5.3 via provider zai.]"),
        )
        assertEquals(
            QuietNotice("Context compaction", "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted."),
            quietNotice("[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted."),
        )
    }

    @Test
    fun `a review summary with one paragraph shows whole, with more it opens`() {
        assertEquals(QuietNotice("💾 Self-improvement review: noted the UPS battery threshold.", null), quietNotice("💾 Self-improvement review: noted the UPS battery threshold."))
        val two = quietNotice("First line of the review.\n\nThe rest of it, in its own paragraph.")
        assertEquals("First line of the review.", two.headline)
        assertEquals("The rest of it, in its own paragraph.", two.detail)
    }

    @Test
    fun `a machine row is a quiet line under the turn it followed, never a prompt`() {
        val notice = "[IMPORTANT: Background process proc_ca93b1a83862 completed normally (exit code 0).\nCommand: karga-ci-watch"
        val turns = transcriptTurns(
            listOf(
                row("keep CI green"),
                reply("CI run 46234371247 is green."),
                row(notice, "process_complete"),
            ),
        )
        assertEquals(1, turns.size)
        assertEquals("keep CI green", turns.single().prompt)
        assertEquals("CI run 46234371247 is green.", turns.single().reply)
        assertEquals(listOf(notice), turns.single().notices)
    }

    @Test
    fun `a reply the agent gives a notice carries on in the same turn`() {
        val turns = transcriptTurns(
            listOf(
                row("start the watcher"),
                reply("Watching run 8."),
                row("[IMPORTANT: Background process proc_ca93b1a83862 completed normally (exit code 0).", "process_complete"),
                reply("Run 8 finished green."),
                row("thanks"),
            ),
        )
        assertEquals(listOf("start the watcher", "thanks"), turns.map { it.prompt })
        assertEquals("Watching run 8.\n\nRun 8 finished green.", turns[0].reply)
        assertEquals(1, turns[0].notices.size)
        assertEquals(emptyList<String>(), turns[1].notices)
    }

    @Test
    fun `a steer is his bubble and a notice before the first message is kept for it`() {
        val turns = transcriptTurns(
            listOf(
                row("[System note: The previous turn was interrupted.]", null),
                row("pick it back up"),
                row("and use the other file", "steer"),
                reply("Done."),
            ),
        )
        assertEquals(listOf("pick it back up", "and use the other file"), turns.map { it.prompt })
        assertEquals(listOf("[System note: The previous turn was interrupted.]"), turns[0].notices)
        assertEquals("Done.", turns[1].reply)
    }

    @Test
    fun `a chat only a scheduled job wrote in shows the job's note, the tools and the reply, with no prompt`() {
        val job = "[Cronjob \"nightly\" output — scheduled job, not the user.]\n\nJOB-42"
        val turns = transcriptTurns(
            listOf(
                row(job, "internal_notification"), reply("Looking."),
                TranscriptMessage(role = "tool", name = "terminal", toolCallId = "c1", content = JsonPrimitive("ok")),
                reply("It ran: JOB-42."), row("thanks"), reply("Any time."),
            ),
        )
        assertEquals(listOf("", "thanks"), turns.map { it.prompt })
        assertEquals("Looking.\n\nIt ran: JOB-42.", turns[0].reply)
        assertEquals(listOf(job), turns[0].notices)
        assertEquals(listOf("c1"), turns[0].tools.map { it.id })
        assertEquals("the person's own turn has nothing of the job's", emptyList<String>(), turns[1].notices)
    }

    @Test
    fun `a job's note nobody has answered yet is shown too`() {
        val turns = transcriptTurns(listOf(row("[Cronjob \"nightly\" output — scheduled job, not the user.]\n\nJOB-42", "internal_notification")))
        assertEquals(1, turns.single().notices.size)
        assertEquals("", turns.single().prompt)
    }

    @Test
    fun `tool rows and blank text change nothing`() {
        val turns = transcriptTurns(
            listOf(
                TranscriptMessage(role = "tool", text = "df -h", toolCallId = "call_1"),
                row("", null),
                row("hello"),
                row(null, "process_complete"),
            ),
        )
        assertEquals(listOf(TypedChatTurn(prompt = "hello", status = TypedChatTurn.Status.Complete)), turns)
    }

    @Test
    fun `a failed-turn row ends its turn as failed with the reason from its metadata`() {
        // karga-dev #13: the row Hermes writes to close a turn that ended without a reply is a boundary, not the
        // model's answer; its display_metadata keeps the error for a client that reads the chat later
        val failed = TranscriptMessage(
            role = "assistant",
            text = "Your request was not processed. Send it again if you still want me to carry it out.",
            displayKind = "failed_turn",
            displayMetadata = buildJsonObject {
                put("error", JsonPrimitive("The model provider is rate-limiting requests (openai). Your message was not answered."))
            },
        )
        val turns = transcriptTurns(listOf(row("check the backups"), failed, row("and the logs"), reply("Logs are clean.")))
        assertEquals(listOf("check the backups", "and the logs"), turns.map { it.prompt })
        val first = turns[0]
        assertEquals(TypedChatTurn.Status.Failed, first.status)
        assertEquals("", first.reply)
        assertEquals("The model provider is rate-limiting requests (openai). Your message was not answered.", first.failure)
        assertEquals(TypedChatTurn.Status.Complete, turns[1].status)
    }

    @Test
    fun `the turn's reply row is the id of its last assistant row with text, commentary rows before it included`() {
        // BL-21: Branch from here copies the transcript up to a row, so a turn keeps the server's row of its reply
        val turns = transcriptTurns(
            listOf(
                row("check the backups").copy(rowId = 1),
                reply("Let me look.").copy(rowId = 2),
                TranscriptMessage(role = "tool", text = "df -h", toolCallId = "call_1", rowId = 3),
                reply("The disk is fine.").copy(rowId = 4),
                row("and the logs").copy(rowId = 5),
                reply("Logs are clean.").copy(rowId = 6),
            ),
        )
        assertEquals(listOf(4L, 6L), turns.map { it.replyRow })
        assertEquals("Let me look.\n\nThe disk is fine.", turns[0].reply)
    }

    @Test
    fun `a failed-turn row does not become the turn's reply row`() {
        val boundary = TranscriptMessage(role = "assistant", text = "This turn did not complete.", displayKind = "failed_turn", rowId = 8)
        val turns = transcriptTurns(listOf(row("go").copy(rowId = 5), reply("Half done.").copy(rowId = 6), boundary))
        assertEquals(TypedChatTurn.Status.Failed, turns.single().status)
        assertEquals("the last row the model wrote, not the boundary", 6L, turns.single().replyRow)
    }

    @Test
    fun `a last assistant row without an id leaves the turn no row to branch at`() {
        // never at the wrong place: a row whose id is unknown is not the one before it
        val turns = transcriptTurns(listOf(row("go").copy(rowId = 1), reply("First part.").copy(rowId = 2), reply("Second part.")))
        assertEquals(null, turns.single().replyRow)
        assertEquals(listOf<Long?>(null), transcriptTurns(listOf(row("go"), reply("Hi"))).map { it.replyRow })
    }

    @Test
    fun `a failed-turn row without metadata keeps Hermes' own line as the reason`() {
        val turns = transcriptTurns(listOf(row("go"), reply("Half done."), TranscriptMessage(role = "assistant", text = "This turn did not complete. Some actions may already have run; verify their effects before resending.", displayKind = "failed_turn")))
        val turn = turns.single()
        assertEquals(TypedChatTurn.Status.Failed, turn.status)
        // text the agent did write before the failure stays; the boundary is not appended to it
        assertEquals("Half done.", turn.reply)
        assertEquals("This turn did not complete. Some actions may already have run; verify their effects before resending.", turn.failure)
    }

    @Test
    fun `a completion row is recognised by its label, whatever else it carries`() {
        // the row also carries Hermes' own headline in display_metadata; the app needs only the label and the text
        val message = row("Background Process Finished: sleep 20", "process_complete").copy(
            displayMetadata = buildJsonObject { put("display_text", JsonPrimitive("Background Process Finished: sleep 20")) },
        )
        assertEquals("Background Process Finished: sleep 20", noticeText(message.text.orEmpty(), message.displayKind))
    }

    @Test
    fun `a message sent with pictures shows its words and its pills, not the server's paths`() {
        // F19.05 (issue #4): the row Hermes keeps for a sent picture names a path on the server; the pill is the picture
        val asked = mutableListOf<Long?>()
        val turns = transcriptTurns(
            listOf(
                TranscriptMessage(
                    role = "user", rowId = 145011L,
                    text = "Describe the picture.\n\n[Image attached at: /home/user/.hermes/native-inputs/0a1b/IMG_0004.jpg]\n[screenshot]",
                ),
                reply("A kettle."),
            ),
        ) { rowId, refs ->
            asked += rowId
            refs.map { KargaAttachment(it.name ?: "Photo", "", KargaAttachKind.Image, KargaAttachState.Ready, byteArrayOf(1)) }
        }
        assertEquals(listOf(145011L), asked)
        assertEquals("Describe the picture.", turns.single().prompt)
        assertEquals(listOf("IMG_0004.jpg"), turns.single().attachments.map { it.name })
        assertEquals("A kettle.", turns.single().reply)
    }

    @Test
    fun `a message with no pictures asks for none`() {
        val asked = mutableListOf<Long?>()
        transcriptTurns(listOf(TranscriptMessage(role = "user", rowId = 7L, text = "hello"))) { rowId, _ -> asked += rowId; emptyList<KargaAttachment>() }
        assertEquals(emptyList<Long?>(), asked)
    }

    @Test
    fun `a row without its projected text is read from its content`() {
        // the shape a chat made outside the phone arrived in on a live server: `content` only, no `text`
        val rows = listOf(
            TranscriptMessage(role = "user", content = JsonPrimitive("Reply with the single word pong")),
            TranscriptMessage(role = "assistant", content = JsonPrimitive("pong")),
        )
        val turns = transcriptTurns(rows)
        assertEquals(1, turns.size)
        assertEquals("Reply with the single word pong", turns[0].prompt)
        assertEquals("pong", turns[0].reply)
    }

    @Test
    fun `content parts give their text, the projected text wins, and other parts are left out`() {
        val parts = kotlinx.serialization.json.Json.parseToJsonElement(
            """[{"type":"text","text":"look"},{"type":"image_url","image_url":{"url":"x"}},{"type":"output_text","text":"here"}]""",
        )
        assertEquals("look\nhere", rowText(TranscriptMessage(role = "user", content = parts)))
        assertEquals("shown", rowText(TranscriptMessage(role = "user", text = "shown", content = JsonPrimitive("raw"))))
        assertNull(rowText(TranscriptMessage(role = "user")))
    }

    @Test
    fun `BL-71, a compaction's summary is a note, whichever name Hermes wrote it under`() {
        val summary = "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted."
        for (row in listOf(row(summary), reply(summary), row(summary, "hidden"))) {
            val turn = transcriptTurns(listOf(row, reply("All done."))).single()
            assertEquals("$row", listOf(summary), turn.notices)
            assertEquals("All done.", turn.reply)
            assertEquals("", turn.prompt)
        }
    }

    @Test
    fun `BL-71, a row for the model alone is not shown`() {
        val turns = transcriptTurns(listOf(row("Hi"), reply("Hello"), row("scaffolding", "hidden")))
        assertEquals(listOf("Hi"), turns.map { it.prompt })
        assertEquals(emptyList<String>(), turns.single().notices)
    }
}
