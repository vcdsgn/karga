package com.karga.android.audio

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * R5a regression suite for the phone crash (8 Oct 23:44, build 6038688):
 * `AudioRecordCapture$start$2` line 57 NPE — the read loop conditioned on
 * the `readJob!!` field that stop()/re-start null on another thread, and
 * nothing between the coroutine and the process had a handler.
 *
 * These tests fake [MicSession]/[MicOpener] (the android.media seam) and
 * hammer the lifecycle with real threads and blocking reads, because that
 * is exactly the interleaving the phone hit.
 */
class AudioRecordCaptureTest {

    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private lateinit var scope: CoroutineScope
    private val handler = CoroutineExceptionHandler { _, t -> uncaught.add(t) }

    @Before
    fun setUp() {
        // mirrors the runtime voice path: supervisor + a handler that must
        // stay empty — anything here would be a process crash on Android
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
    }

    @After
    fun tearDown() {
        scope.cancel()
        assertTrue("uncaught voice-path exceptions: $uncaught", uncaught.isEmpty())
    }

    /** A scripted mic session; read behavior comes from [readBehavior]. */
    private class FakeMic(
        private val readBehavior: (ShortArray) -> Int,
    ) : MicSession {
        val closed = AtomicBoolean(false)
        override fun read(buffer: ShortArray): Int = readBehavior(buffer)
        override fun close() {
            closed.set(true)
        }
    }

    private fun captureOf(
        opener: MicOpener,
        permission: () -> Boolean = { true },
    ): AudioRecordCapture = AudioRecordCapture(
        context = null,
        scope = scope,
        micOpener = opener,
        hasPermission = permission,
    )

    /** polls [condition] until true or [timeoutMs] elapses. */
    private fun awaitTrue(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Test
    fun `rapid start stop start x50 - no exception, every session closed`() {
        val opened = AtomicInteger()
        val sessions = CopyOnWriteArrayList<FakeMic>()
        val capture = captureOf(opener = {
            opened.incrementAndGet()
            FakeMic { buf ->
                // hot mic: frames flow constantly, like a live AudioRecord
                java.util.Arrays.fill(buf, 100)
                buf.size
                }.also { sessions.add(it) }
        })

        repeat(50) {
            capture.start()
            capture.stop()
        }

        assertTrue("all 50 sessions eventually closed", awaitTrue(5_000) { sessions.all { it.closed.get() } })
        assertEquals(50, opened.get())
        assertEquals(50, sessions.size)
    }

    @Test
    fun `stop during a late read - no NPE, session still released`() {
        val readGate = CountDownLatch(1)
        val mic = FakeMic { _ ->
            // a ~20 ms read that the stop must be able to interrupt by
            // cancelling (isActive is only checked BETWEEN reads)
            readGate.await(2, TimeUnit.SECONDS)
            320
        }
        val capture = captureOf(opener = { mic })

        capture.start()
        Thread.sleep(100) // the coroutine is now parked inside read()
        capture.stop() // this nulling was the line-57 NPE
        readGate.countDown()

        assertTrue("parked session released after the read returned", awaitTrue(5_000) { mic.closed.get() })
    }

    @Test
    fun `read error surfaces as an error, never a crash`() {
        val errors = CopyOnWriteArrayList<String>()
        val mic = FakeMic { _ -> -3 } // ERROR_INVALID_OPERATION — e.g. permission revoked mid-capture
        val capture = captureOf(opener = { mic })
        val subscribed = CountDownLatch(1)
        scope.launch {
            capture.errors
                .onSubscription { subscribed.countDown() }
                .collect { errors.add(it) }
        }
        // the flow has no replay — never race the emitter against the subscriber
        assertTrue(subscribed.await(5, TimeUnit.SECONDS))

        capture.start()
        assertTrue(
            "read error became a visible error",
            awaitTrue(5_000) { errors.any { it.contains("read error") } },
        )
        assertTrue("failed mic released", awaitTrue(5_000) { mic.closed.get() })
    }

    @Test
    fun `permission missing - start throws SecurityException, nothing opened`() {
        val opened = AtomicInteger()
        val capture = captureOf({ opened.incrementAndGet(); FakeMic { it.size } }, permission = { false })

        val thrown = org.junit.Assert.assertThrows(SecurityException::class.java) { capture.start() }
        assertTrue(thrown.message!!.contains("RECORD_AUDIO"))
        assertEquals("mic never opened", 0, opened.get())
    }

    @Test
    fun `opener failure - IllegalStateException, stop stays safe`() {
        val capture = captureOf(opener = { throw java.io.IOException("device busy") })

        val thrown = org.junit.Assert.assertThrows(IllegalStateException::class.java) { capture.start() }
        assertTrue(thrown.message!!.contains("AudioRecord failed to initialize"))
        capture.stop() // idempotent after a failed start
        capture.stop()
    }

    @Test
    fun `a throw inside the read loop reaches the handler, not the process`() {
        val errors = CopyOnWriteArrayList<String>()
        val mic = FakeMic { throw RuntimeException("boom in native read") }
        val capture = captureOf(opener = { mic })
        val subscribed = CountDownLatch(1)
        scope.launch {
            capture.errors
                .onSubscription { subscribed.countDown() }
                .collect { errors.add(it) }
        }
        assertTrue(subscribed.await(5, TimeUnit.SECONDS))

        capture.start()
        assertTrue(
            "handler routed the failure to errors",
            awaitTrue(5_000) { errors.any { it.contains("microphone failed") } },
        )
        assertTrue("broken mic released", awaitTrue(5_000) { mic.closed.get() })
    }
}
