package com.karga.android.stt

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The mic never waits on the network (2026-11-26: on a stalling tailnet, 19 s of audio took 133 s to reach the
 * server). [HttpSttEngine]'s feed used to write and flush the socket on the capture thread, so a stalled upload
 * stopped the capture pump. Here the server accepts the connection and never reads: the socket's buffers fill, and
 * feed must still return at once.
 */
class HttpSttStallTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    // a small receive window, so the upload backs up after a few hundred kB instead of the kernel's megabytes
    private val listener = ServerSocket().apply {
        receiveBufferSize = 4_096
        bind(java.net.InetSocketAddress("127.0.0.1", 0))
    }
    private val accepted = mutableListOf<Socket>()

    init {
        thread(isDaemon = true) {
            runCatching { while (true) accepted += listener.accept() } // accepted, never read
        }
    }

    @After
    fun tearDown() {
        runCatching { listener.close() }
        accepted.forEach { runCatching { it.close() } }
    }

    @Test
    fun `feeding a take into a stalled upload never blocks the caller`() {
        val engine = HttpSttEngine(
            baseUrl = "http://127.0.0.1:${listener.localPort}",
            token = "t",
            client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build(),
        )
        val session = engine.startTake("stall")
        val chunk = ByteArray(3_200) // 100 ms of 16 kHz mono PCM
        session.feed(chunk)
        // the upload is open and its body is being written before the take goes on
        val deadline = System.currentTimeMillis() + 5_000
        while (accepted.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("the upload never connected", accepted.isNotEmpty())
        Thread.sleep(300)
        val started = System.nanoTime()
        repeat(3_000) { session.feed(chunk) } // 5 minutes of audio, ~9.6 MB: far past the stalled socket's buffers
        val ms = (System.nanoTime() - started) / 1_000_000
        session.cancel()
        assertTrue("feeding 5 minutes of audio took $ms ms; the mic must not wait on the socket", ms < 2_000)
    }
}
