package com.karga.android.ui.karga.chat

import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.SttHealthProbe
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatPort
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient

/**
 * The Karga chat host, assembled from the app's speech controller, its stored speech settings (todo #82) and the chat
 * transport [port] (todo #110). A send that fails, for example with no connection, shows as interrupted with Retry.
 *
 * [client] is the client the speech probe and the dictation clean-up use, when the caller has one; [makeController] builds the chat controller over
 * [port]; the demo (K58) passes one that refuses every call and one that turns each change into its sheet.
 */
internal class KargaLiveChat(
    scope: CoroutineScope,
    voice: SttController,
    settings: () -> SttSettings,
    port: TypedChatPort,
    client: OkHttpClient? = null,
    makeController: (TypedChatPort) -> TypedChatController = { TypedChatController(it, scope) },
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
