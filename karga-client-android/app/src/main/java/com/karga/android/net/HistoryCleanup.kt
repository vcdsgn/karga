package com.karga.android.net

/**
 * E1 one-time migration (V approved the purge, 2 Oct 2026: "Since we are in
 * the testing phase you can purge everything. It's not live yet."):
 * on the first launch of this build, clear the LOCAL chat-history cache —
 * every `history.*` entry (including the 31 old runtime-keyed ones) and the
 * last-session pointer.
 *
 * KEPT untouched: pairing + device key + STT config + settings — they live in
 * their own stores (ConnectionConfigStore, the Keystore/files, the STT fields of
 * the config store), which this migration never opens.
 *
 * Why it is safe to lose the rows: B1 made the SERVER transcript the source
 * of truth — the cache is a cold-open paint; every resume re-seeds from the
 * backend. Logging counts only, never message text.
 */
object HistoryCleanup {

    /**
     * Run the purge once. True = it ran this call; False = already done (the
     * flag lives beside the history entries it guards).
     *
     * V1: [images] (null = none in this build) — the sent-image folder dies
     * with the history rows it belongs to; the bytes are history too.
     * N15: [files] — the sent-file store dies with them for the same reason.
     */
    suspend fun runOnce(
        history: ChatHistoryStore,
        sessionStore: SessionStore,
        images: SentImageStore? = null,
        files: SentFileStore? = null,
        log: (String) -> Unit = {},
    ): Boolean {
        if (history.historyCleanupDone()) return false
        val keys = history.sessionKeys()
        val legacy = keys.count { HistoryKeys.isLegacyRuntimeKey(HistoryKeys.forSession(it)) }
        val removed = history.clearAllHistory()
        val imageFiles = images?.clearAll() ?: 0
        val sentFiles = files?.clearAll() ?: 0
        sessionStore.clear() // the last-session pointer; pairing/key/STT/settings live elsewhere and stay
        history.markHistoryCleanupDone()
        log("E1 history cleanup: removed=$removed history keys (legacy runtime-keyed=$legacy); image folders=$imageFiles; sent files=$sentFiles; last-session pointer cleared")
        return true
    }
}
