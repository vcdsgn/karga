package com.karga.android.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class HermesActionFlowTest {

    private class FakeApi(
        var start: () -> HermesActionStart,
        val statuses: ArrayDeque<() -> HermesActionStatus>,
    ) : HermesActionsApi {
        val calls = mutableListOf<String>()
        override suspend fun start(kind: HermesActionKind): HermesActionStart { calls += "start:${kind.actionName}"; return start() }
        override suspend fun status(kind: HermesActionKind, lines: Int): HermesActionStatus { calls += "status:${kind.actionName}"; return statuses.removeFirst()() }
    }

    private fun status(running: Boolean, exit: Int? = null, vararg lines: String) = { HermesActionStatus(running, exit, lines.toList()) }
    private val drop: () -> HermesActionStatus = { throw IOException("connection refused") }
    private fun ok(kind: HermesActionKind) = { HermesActionStart(true, kind.actionName) }

    private suspend fun run(api: FakeApi, kind: HermesActionKind, maxPolls: Int = 100): Pair<HermesActionFlow.Result, List<String>> {
        val notes = mutableListOf<String>()
        val r = HermesActionFlow(api, pause = {}, maxPolls = maxPolls).run(kind) { notes += it }
        return r to notes
    }

    @Test
    fun `update runs start then polls the update action until it stops, then reports done with the tail`() = runTest {
        val api = FakeApi({ HermesActionStart(true, "hermes-update") }, ArrayDeque(listOf(status(true), status(true), status(false, 0, "a", "", "Update complete"))))
        val (r, notes) = run(api, HermesActionKind.UPDATE)
        assertEquals(HermesActionFlow.Result.Done, r)
        assertEquals(listOf("start:hermes-update", "status:hermes-update", "status:hermes-update", "status:hermes-update"), api.calls)
        assertEquals(HermesActionStrings.UPDATE_STARTING, notes.first())
        assertEquals("done\na\nUpdate complete", notes.last())
        assertEquals(2, notes.size)
    }

    @Test
    fun `backend dropping mid-update is announced once, polling continues, and the reconnect resyncs to the result`() = runTest {
        val api = FakeApi(ok(HermesActionKind.UPDATE), ArrayDeque(listOf(status(true), drop, drop, drop, status(false, 0, "restarted"))))
        val (r, notes) = run(api, HermesActionKind.UPDATE)
        assertEquals(HermesActionFlow.Result.Done, r)
        assertEquals(listOf(HermesActionStrings.UPDATE_STARTING, HermesActionStrings.BACKEND_RESTARTING, "done\nrestarted"), notes)
    }

    @Test
    fun `a backend that never returns ends with the no-return note`() = runTest {
        val api = FakeApi(ok(HermesActionKind.UPDATE), ArrayDeque(List(3) { drop }))
        val (r, notes) = run(api, HermesActionKind.UPDATE, maxPolls = 3)
        assertEquals(HermesActionFlow.Result.NoReturn, r)
        assertEquals(HermesActionStrings.BACKEND_NO_RETURN, notes.last())
    }

    @Test
    fun `a refused update shows the backend's own message and never polls`() = runTest {
        val api = FakeApi({ HermesActionStart(false, "hermes-update", "Hermes updates are managed outside this dashboard") }, ArrayDeque())
        val (r, notes) = run(api, HermesActionKind.UPDATE)
        assertEquals(HermesActionFlow.Result.Refused, r)
        assertEquals(listOf("start:hermes-update"), api.calls)
        assertEquals(HermesActionStrings.updateStartFailed("Hermes updates are managed outside this dashboard"), notes.last())
    }

    @Test
    fun `a start that cannot reach the sidecar is a failed start`() = runTest {
        val api = FakeApi({ throw IOException("not paired") }, ArrayDeque())
        val (r, notes) = run(api, HermesActionKind.UPDATE)
        assertEquals(HermesActionFlow.Result.Refused, r)
        assertEquals("✗ Failed to start update: not paired", notes.last())
    }

    @Test
    fun `restart posts the gateway action, shows Hermes' restart line, and a nonzero exit is Gateway restart failed`() = runTest {
        val ok = FakeApi(ok(HermesActionKind.RESTART), ArrayDeque(listOf(status(true), status(false, 0))))
        val (r, notes) = run(ok, HermesActionKind.RESTART)
        assertEquals(HermesActionFlow.Result.Done, r)
        assertEquals(listOf("start:gateway-restart", "status:gateway-restart", "status:gateway-restart"), ok.calls)
        assertEquals(HermesActionStrings.RESTARTING, notes.first())
        assertEquals("done", notes.last())

        val bad = FakeApi(ok(HermesActionKind.RESTART), ArrayDeque(listOf(status(false, 1, "boom"))))
        val (r2, notes2) = run(bad, HermesActionKind.RESTART)
        assertEquals(HermesActionFlow.Result.Failed, r2)
        assertEquals("Gateway restart failed.\nboom", notes2.last())
    }

    @Test
    fun `no exit code once stopped counts as success like Desktop`() = runTest {
        val api = FakeApi(ok(HermesActionKind.UPDATE), ArrayDeque(listOf(status(false, null))))
        assertEquals(HermesActionFlow.Result.Done, run(api, HermesActionKind.UPDATE).first)
    }

    @Test
    fun `update and restart route to REST actions, other commands stay on the gateway`() {
        assertEquals(CommandRouting.Route.HermesAction(HermesActionKind.UPDATE), CommandRouting.route("/update"))
        assertEquals(CommandRouting.Route.HermesAction(HermesActionKind.RESTART), CommandRouting.route("/restart"))
        assertTrue(CommandRouting.route("/help") is CommandRouting.Route.Gateway)
    }
}
