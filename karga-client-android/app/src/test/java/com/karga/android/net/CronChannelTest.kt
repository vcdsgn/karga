package com.karga.android.net

import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.SessionListRow
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.domain.ChatMessage
import com.karga.android.domain.MessageRole
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E1 — the cron channel (canonical `Bot Chat`): adopt-or-mint, event routing,
 * `/new` invariants, unread/banner state, the one-time history purge.
 *
 * Controller tests run against a fake [CronGateway]; the wire shapes are
 * proven in [CronChannelWireTest] through the real client.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CronChannelTest {

    // ── fakes ───────────────────────────────────────────────────────────

    private class FakeGateway(
        var rowsByTitle: List<SessionListRow> = emptyList(),
        var resumeError: RpcException? = null,
    ) : CronGateway {
        val creates = mutableListOf<String>()
        val resumes = mutableListOf<String>()
        var createCounter = 0

        override suspend fun listByTitle(title: String): List<SessionListRow> = rowsByTitle

        override suspend fun resumeStored(storedSessionId: String, profile: String): CronBind {
            resumes += storedSessionId // counted even when it refuses — the call happened
            resumeError?.let { throw it }
            return CronBind(
                runtimeSessionId = "rt-" + storedSessionId,
                storedSessionId = storedSessionId,
                seed = seedFor(storedSessionId),
            )
        }

        override suspend fun createTitled(title: String, profile: String): CronBind {
            creates += title
            val stored = "20261002_100000_cron%02d".format(++createCounter)
            return CronBind(runtimeSessionId = "rt-$stored", storedSessionId = stored, seed = emptyList())
        }

        /** A transcript with one delivered cron turn (R-b shape). */
        fun seedFor(storedSessionId: String): List<TranscriptMessage> = listOf(
            TranscriptMessage(role = "user", text = "[Cronjob \"nightly-backup\" output — scheduled job, not the user. Review it, act on anything that needs action, and summarize for the chat.]\n\nbackup ok"),
            TranscriptMessage(role = "assistant", text = "Nightly backup completed without errors."),
        ).also { seedCache[storedSessionId] = it }

        val seedCache = mutableMapOf<String, List<TranscriptMessage>>()
    }

    private class RecordingPoster : (CronDeliveryNotice) -> Unit {
        val posted = mutableListOf<CronDeliveryNotice>()
        override fun invoke(notice: CronDeliveryNotice) {
            posted += notice
        }
    }

    private fun row(id: String, resolvedId: String? = null, title: String = CRON_CHANNEL_TITLE) =
        SessionListRow(
            id = id,
            title = title,
            preview = "",
            messageCount = 3,
            resolvedId = resolvedId,
            source = "desktop",
            startedAt = 0.0,
        )

    // ── adopt-vs-mint (the brief's test list, item 1) ───────────────────

    @Test
    fun `bindPlan found adopts resolved_id tip`() {
        val plan = CronChannelPolicy.bindPlan(listOf(row("20260901_101808_4a41bd", resolvedId = "20261001_090000_tip")))
        assertTrue(plan is CronChannelPolicy.BindPlan.Adopt)
        assertEquals("20261001_090000_tip", (plan as CronChannelPolicy.BindPlan.Adopt).storedSessionId)
    }

    @Test
    fun `bindPlan found without lineage adopts the row id`() {
        val plan = CronChannelPolicy.bindPlan(listOf(row("20260901_101808_4a41bd")))
        assertEquals("20260901_101808_4a41bd", (plan as CronChannelPolicy.BindPlan.Adopt).storedSessionId)
    }

    @Test
    fun `bindPlan absent mints`() {
        assertTrue(CronChannelPolicy.bindPlan(emptyList()) is CronChannelPolicy.BindPlan.Mint)
    }

    @Test
    fun `bindPlan never mints beside an existing titled row`() {
        // the exact regression the guard exists for: a row EXISTS → adopt, whatever else is in the list
        val plan = CronChannelPolicy.bindPlan(listOf(row("bot-chat-row")))
        assertTrue(plan is CronChannelPolicy.BindPlan.Adopt)
    }

    @Test
    fun `mintGuard prefers the titled row when the create lost the race`() {
        // we minted `fresh-untitled`, but a concurrent titled row appeared → adopt IT, never two titled rows
        val plan = CronChannelPolicy.mintGuard("fresh-untitled", listOf(row("titled-winner")))
        assertEquals("titled-winner", (plan as CronChannelPolicy.BindPlan.Adopt).storedSessionId)
    }

    @Test
    fun `mintGuard keeps our row when the title took`() {
        val plan = CronChannelPolicy.mintGuard("ours", listOf(row("ours")))
        assertTrue(plan is CronChannelPolicy.BindPlan.Mint)
    }

    // ── controller bind ─────────────────────────────────────────────────

    @Test
    fun `ensureBound adopts the registry row and never creates`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("20260901_101808_4a41bd", resolvedId = "tip-1")))
        val controller = controller(this, gw)
        controller.ensureBoundForTest()
        assertEquals("tip-1", controller.cronStoredId.value)
        assertEquals("rt-tip-1", controller.cronRuntimeId.value)
        assertTrue(gw.creates.isEmpty())
        assertEquals(listOf("tip-1"), gw.resumes)
        assertNull(controller.fence.value)
    }

    @Test
    fun `ensureBound mints hidden and titled when absent`() = runTest {
        val gw = FakeGateway(rowsByTitle = emptyList())
        val controller = controller(this, gw)
        controller.ensureBoundForTest()
        assertEquals(listOf(CRON_CHANNEL_TITLE), gw.creates)
        assertNotNull(controller.cronStoredId.value)
        assertTrue(controller.cronStoredId.value!!.startsWith("20261002_100000_cron"))
    }

    @Test
    fun `an ownership refusal surfaces as a visible fence, never silent`() = runTest {
        val gw = FakeGateway(
            rowsByTitle = listOf(row("bot-chat")),
            resumeError = RpcException(4090, "Session bot-chat already has a live owner"),
        )
        val controller = controller(this, gw)
        controller.ensureBoundForTest()
        assertNotNull("the fence must be visible", controller.fence.value)
        assertTrue(controller.fence.value!!.contains("held by another surface"))
        assertEquals(1, gw.resumes.size) // no spin: it waits for the next Online transition
    }

    @Test
    fun `a transient bind failure retries then gives up to the next reconnect`() = runTest {
        var failures = 0
        val gw = object : CronGateway {
            override suspend fun listByTitle(title: String) = emptyList<SessionListRow>()
            override suspend fun resumeStored(storedSessionId: String, profile: String): CronBind =
                throw IllegalStateException("nope")

            override suspend fun createTitled(title: String, profile: String): CronBind =
                throw IllegalStateException("socket reset").also { failures++ }
        }
        val controller = controller(this, gw)
        controller.ensureBoundForTest()
        assertEquals(controller.maxBindAttemptsForTest(), failures)
        assertNull(controller.cronStoredId.value)
    }

    // ── delivered turns (R-b) ───────────────────────────────────────────

    @Test
    fun `jobLabel reads the job name from the transcript row Hermes writes`() {
        assertEquals(
            "nightly-backup",
            CronChannelPolicy.jobLabel("[Cronjob \"nightly-backup\" output — scheduled job, not the user.]\n\nok"),
        )
        assertNull(CronChannelPolicy.jobLabel("just a user message"))
        assertFalse(CronChannelPolicy.isCronDeliveryRow("[System: something]"))
    }

    @Test
    fun `the bind seed primes lastDelivery with label and preview`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val controller = controller(this, gw)
        controller.ensureBoundForTest()
        val last = controller.lastDelivery.value
        assertNotNull(last)
        assertEquals("nightly-backup", last!!.label)
        assertEquals("Nightly backup completed without errors.", last.preview)
    }

    // ── event routing (the brief's test list, item 2) ───────────────────

    @Test
    fun `delivery while another chat is open in foreground - stored, unread, banner, no system notification`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val poster = RecordingPoster()
        val history = InMemoryChatHistoryStore()
        val controller = controller(this, gw, history, poster, foreground = true)
        controller.ensureBoundForTest()
        controller.onVisibleSessionChanged("some-other-chat")

        controller.onDeliveryText(text = "The report is ready.", seq = 12)
        runCurrent()

        assertEquals(1, controller.unread.value)
        val banner = controller.banner.value
        assertNotNull(banner)
        assertTrue(banner!!.preview.startsWith("The report is ready"))
        assertTrue("no system notification in foreground", poster.posted.isEmpty())
        // stored under the CRON session's own B1 key
        val rows = history.load("bot-chat")
        assertEquals(1, rows.size)
        assertEquals(MessageRole.ASSISTANT, rows[0].role)
        assertEquals("cron-12", rows[0].id)
    }

    @Test
    fun `delivery while backgrounded - stored, unread, banner AND system notification`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val poster = RecordingPoster()
        val history = InMemoryChatHistoryStore()
        val controller = controller(this, gw, history, poster, foreground = false)
        controller.ensureBoundForTest()
        controller.onVisibleSessionChanged("some-other-chat")

        controller.onDeliveryText(text = "The report is ready.", seq = 13)

        assertEquals(1, controller.unread.value)
        assertNotNull(controller.banner.value)
        assertEquals(1, poster.posted.size)
        assertEquals("cron:bot-chat:13", poster.posted[0].key)
    }

    @Test
    fun `a blank delivery is no delivery - nothing stored, no unread, no banner, no notification`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val poster = RecordingPoster()
        val history = InMemoryChatHistoryStore()
        val controller = controller(this, gw, history, poster, foreground = false)
        controller.ensureBoundForTest()
        controller.onVisibleSessionChanged("some-other-chat")

        controller.onDeliveryText(text = "   ", seq = 15)
        runCurrent()

        assertEquals(0, controller.unread.value)
        assertNull(controller.banner.value)
        assertTrue(poster.posted.isEmpty())
        assertTrue(history.sessionKeys().isEmpty())
    }

    @Test
    fun `delivery while VIEWING the cron channel - appended only, no unread, no banner, no notification`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val poster = RecordingPoster()
        val history = InMemoryChatHistoryStore()
        val controller = controller(this, gw, history, poster, foreground = true)
        controller.ensureBoundForTest()
        controller.onVisibleSessionChanged("bot-chat")

        controller.onDeliveryText(text = "appended by the visible thread", seq = 14)

        assertEquals(0, controller.unread.value)
        assertNull(controller.banner.value)
        assertTrue(poster.posted.isEmpty())
        assertTrue("the visible thread (ViewModel) persists it, not the controller", history.sessionKeys().isEmpty())
    }

    @Test
    fun `opening the cron channel clears unread and banner`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val controller = controller(this, gw, foreground = false)
        controller.ensureBoundForTest()
        controller.onVisibleSessionChanged("other")
        controller.onDeliveryText(text = "one", seq = 1)
        controller.onDeliveryText(text = "two", seq = 2)
        assertEquals(2, controller.unread.value)

        controller.onVisibleSessionChanged("bot-chat")
        assertEquals(0, controller.unread.value)
        assertNull(controller.banner.value)
    }

    @Test
    fun `replayed frames dedupe by seq in the store`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val history = InMemoryChatHistoryStore()
        val controller = controller(this, gw, history, foreground = false)
        controller.ensureBoundForTest()
        controller.onVisibleSessionChanged("other")
        controller.onDeliveryText(text = "one", seq = 21)
        controller.onDeliveryText(text = "one", seq = 21) // replayed duplicate
        runCurrent()
        assertEquals(1, history.load("bot-chat").size)
    }

    @Test
    fun `requestOpen emits the cron stored id`() = runTest {
        val gw = FakeGateway(rowsByTitle = listOf(row("bot-chat")))
        val controller = controller(this, gw)
        val opened = mutableListOf<String>()
        backgroundScope.launch { controller.openRequests.collect { opened += it } }
        runCurrent() // the collector must subscribe before the emission
        controller.ensureBoundForTest()
        controller.requestOpen()
        runCurrent() // the queued collector takes the emission
        assertEquals(listOf("bot-chat"), opened)
    }

    // ── /new (the brief's test list, item 3) ────────────────────────────

    @Test
    fun `new from the cron channel starts a fresh REGULAR chat without carrying cron rows`() {
        val directive = CronChannelPolicy.onNewChat(currentStoredId = "bot-chat", cronStoredId = "bot-chat")
        assertTrue(directive is CronChannelPolicy.NewChatDirective.StartFreshRegular)
        assertFalse("cron rows never follow /new", (directive as CronChannelPolicy.NewChatDirective.StartFreshRegular).carryRowsOver)
    }

    @Test
    fun `new from a regular chat keeps the landed new-chat behavior`() {
        val directive = CronChannelPolicy.onNewChat(currentStoredId = "20261001_a", cronStoredId = "bot-chat")
        assertTrue((directive as CronChannelPolicy.NewChatDirective.StartFreshRegular).carryRowsOver)
    }

    @Test
    fun `new without a cron channel bound keeps the landed behavior`() {
        assertTrue((CronChannelPolicy.onNewChat("any", null) as CronChannelPolicy.NewChatDirective.StartFreshRegular).carryRowsOver)
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private fun controller(
        scope: TestScope,
        gateway: CronGateway,
        history: ChatHistoryStore = InMemoryChatHistoryStore(),
        poster: RecordingPoster? = null,
        foreground: Boolean = true,
    ) = CronChannelController(
        scope = scope.backgroundScope,
        gateway = { gateway },
        history = history,
        profile = { "default" },
        poster = poster,
        appInForeground = { foreground },
        now = { scope.testScheduler.currentTime },
    )
}

/** Direct drives for JVM tests (the wire path is covered in [CronChannelWireTest]). */
internal suspend fun CronChannelController.ensureBoundForTest() = bindOnceForTest()
