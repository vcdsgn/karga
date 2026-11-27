package com.karga.android.notify.inbox

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NoticeProjectionTest {
    private val scope = NoticeScope("fixture-server", "default")
    private val other = NoticeScope("fixture-server", "work")
    private val c1 = NoticeCursor("epoch-a", 1)
    private val c2 = NoticeCursor("epoch-a", 2)
    private val c5 = NoticeCursor("epoch-a", 5)
    private val approval = Notice("approval-1", NoticeKind.Attention, expiresAt = 1_000)
    private val done = Notice("done-1", NoticeKind.Completion)

    @Test
    fun `snapshot replaces pending state and ignores older cursors`() {
        val projection = NoticeProjection(scope).snapshot(scope, c2, listOf(approval))
        val stale = projection.snapshot(scope, c1, emptyList())
        assertEquals(projection, stale)
        assertEquals(mapOf("approval-1" to NoticeKind.Attention), projection.visible(now = 500))
    }

    @Test
    fun `replay bridges contiguous gaps and drops resolved notices`() {
        val base = NoticeProjection(scope).snapshot(scope, c2, listOf(approval))
        val updated = base.replay(scope, c2, c5, upserts = listOf(done), resolved = setOf("approval-1"))
        assertEquals(c5, updated?.cursor)
        assertEquals(mapOf("done-1" to NoticeKind.Completion), updated?.visible(now = 500))
    }

    @Test
    fun `non-contiguous replay requests snapshot recovery`() {
        val base = NoticeProjection(scope).snapshot(scope, c2, listOf(approval))
        assertNull(base.replay(scope, NoticeCursor("epoch-a", 3), c5, upserts = listOf(done), resolved = emptySet()))
    }

    @Test
    fun `expired and in-view notices are not shown`() {
        val projection = NoticeProjection(scope).snapshot(scope, c2, listOf(approval, done))
        assertEquals(mapOf("done-1" to NoticeKind.Completion), projection.visible(now = 1_000, inView = null))
        assertEquals(mapOf("approval-1" to NoticeKind.Attention), projection.visible(now = 500, inView = "done-1"))
    }

    @Test
    fun `reconciler upserts visible changes and cancels only the same scope`() {
        val projection = NoticeProjection(scope).snapshot(scope, c2, listOf(done))
        val posted = mapOf(
            NoticeKey(scope, "done-1") to NoticeKind.Attention,
            NoticeKey(scope, "gone-1") to NoticeKind.Completion,
            NoticeKey(other, "other-1") to NoticeKind.Completion,
        )
        val changes = projection.reconcile(posted, now = 500)
        assertEquals(mapOf(NoticeKey(scope, "done-1") to NoticeKind.Completion), changes.upsert)
        assertEquals(setOf(NoticeKey(scope, "gone-1")), changes.cancel)
    }

    @Test
    fun `sync recovers with a snapshot when replay has a gap`() = runTest {
        val feed = FakeFeed(
            snapshot = NoticeSnapshot(scope, c2, listOf(approval)),
            replay = null,
        )
        val sync = NoticeSync(scope, feed)
        assertEquals(c2, sync.sync().cursor)
        feed.snapshot = NoticeSnapshot(scope, c5, listOf(done))
        assertEquals(c5, sync.sync().cursor)
        assertEquals(2, feed.snapshotCalls)
    }

    private class FakeFeed(var snapshot: NoticeSnapshot, val replay: NoticeReplay?) : NoticeFeed {
        var snapshotCalls = 0
        override suspend fun snapshot(scope: NoticeScope): NoticeSnapshot = snapshot.also { snapshotCalls++ }
        override suspend fun replay(scope: NoticeScope, after: NoticeCursor): NoticeReplay? = replay
    }
}
