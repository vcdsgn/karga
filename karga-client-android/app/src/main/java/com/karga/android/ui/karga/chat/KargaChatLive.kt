package com.karga.android.ui.karga.chat

import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.SttHealthProbe
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatPort
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient

/**
 * The chat's one scope (BL-06): the controller, the dictation host and the port run on the main thread, so a read, a
 * decision and a write of the chat's state are never interleaved with another's, whoever calls: typing, Send and Stop
 * come from the main thread, and the port's events are collected there too. A child of the runtime's [parent], so it
 * ends with it.
 */
internal fun chatScope(parent: CoroutineScope): CoroutineScope =
    CoroutineScope(SupervisorJob(parent.coroutineContext[Job]) + Dispatchers.Main.immediate)

/**
 * Whether the calling thread is the chat's own, as a debug build of the app checks it: the chat's state changes on
 * the main thread. A release build checks nothing.
 */
internal fun chatOnMainThread(): () -> Boolean =
    if (com.karga.android.BuildConfig.DEBUG) ({ android.os.Looper.myLooper() == android.os.Looper.getMainLooper() }) else ({ true })

/**
 * The Karga chat host, assembled from the app's speech controller, its stored speech settings (todo #82) and the chat
 * transport [port] (todo #110). A send that fails, for example with no connection, shows as interrupted with Retry.
 *
 * [client] is the client the speech probe and the dictation clean-up use, when the caller has one; [makeController] builds the chat controller over
 * [port]; the demo (K58) passes one that refuses every call and one that turns each change into its sheet.
 *
 * [scope] is the chat's one scope, the main thread's ([chatScope]): the controller and the dictation host run on it, so
 * every change of the chat's state is made from one thread. [onOwnThread] is the rule's check, as the controller takes it.
 */
internal class KargaLiveChat(
    scope: CoroutineScope,
    voice: SttController,
    settings: () -> SttSettings,
    port: TypedChatPort,
    client: OkHttpClient? = null,
    onOwnThread: () -> Boolean = { true },
    makeController: (TypedChatPort) -> TypedChatController = { TypedChatController(it, scope, onOwnThread = onOwnThread) },
    /** Suspends until this phone holds speech settings; the launch speech check waits for it (karga-dev #19). */
    settingsArrived: suspend () -> Unit = {},
) {

    private val http = client ?: OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    val chat = makeController(port).also { controller ->
        // K07: every transcript is cleaned up by the paired server's Hermes model; the raw words stay one tap away
        val cleanup = com.karga.android.stt.DictationCleanupHttp(settings)
        controller.refiner = { text -> cleanup.refine(text) }
        controller.refineEnabled = { settings().cleanup }
    }

    val host = KargaDictationHost(SttDictationSource(voice), chat, SttHealthProbe(settings, http, settingsArrived), scope)
}
