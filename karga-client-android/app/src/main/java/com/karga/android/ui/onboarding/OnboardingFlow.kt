package com.karga.android.ui.onboarding

/**
 * Pure onboarding stage machine (A19) — JVM-testable routing:
 *
 *                           Connection ──SCAN──▶ Camera ──scanned──▶ Confirm ──PAIR──▶ Pairing
 *                          │          │                              ▲          │     │
 *                          │          └──PASTE──▶ Paste ──valid──────┘          │     └─paired─▶ Paired ──START──▶ done
 *                          │                       ▲  └─malformed: stays        │
 *                          │                       └──refused (used/expired)───┘
 *                          └── (no manual host and port path: the design has none)
 *
 * The machine starts at CONNECTION, or at [initial] when the demo's sheet sent the user straight to the camera or the
 * paste screen (K58): the F00.01 splash that once came first is the app gate's now, shown on every cold start (K47).
 *
 * The machine ends at PAIRED. "Start chatting" is the route's: it saves the server and connects, and the
 * caller's gate shows the chat (F01.07) at once; the chat's own connection notice (flow 26) covers the time
 * until the first connection is up. The design has no loading screen between the two.
 */
class OnboardingFlow(initial: Stage = Stage.CONNECTION) {

    /**
     * REFUSED: a join the server refused with a notice (F04.06–F04.09). EXPIRED: a scanned code the server
     * reports expired (F03.02). Both are reached from PAIRING only.
     */
    enum class Stage { CONNECTION, CAMERA, PASTE, CONFIRM, PAIRING, UNREACHABLE, REFUSED, EXPIRED, PAIRED }

    var stage: Stage = initial
        private set

    fun chooseScan(): Stage {
        check(stage == Stage.CONNECTION)
        stage = Stage.CAMERA
        return stage
    }

    /** "Paste a pairing link" from the welcome or the scanner (F02.02). */
    fun choosePaste(): Stage {
        check(stage == Stage.CONNECTION || stage == Stage.CAMERA)
        stage = Stage.PASTE
        return stage
    }

    /** A pasted link parsed as a complete `karga-pair://` offer: confirm the server (F01.04). */
    fun pasteAccepted(): Stage {
        check(stage == Stage.PASTE)
        stage = Stage.CONFIRM
        return stage
    }

    /** The server refused a pasted link as used or expired (F02.06): back to the paste screen with that error. */
    fun pairingRefusedFromPaste(): Stage {
        check(stage == Stage.PAIRING)
        stage = Stage.PASTE
        return stage
    }

    /** The server refused the join with a notice (F04.06–F04.09). */
    fun pairingRefusedNotice(): Stage {
        check(stage == Stage.PAIRING)
        stage = Stage.REFUSED
        return stage
    }

    /** The server reports a scanned code expired (F03.02). */
    fun pairingExpired(): Stage {
        check(stage == Stage.PAIRING)
        stage = Stage.EXPIRED
        return stage
    }

    /**
     * Try again on a refusal notice goes back to where the code came from: the paste screen with the link
     * still in it, or the scanner for a scanned code. The refused offer is not kept.
     */
    fun refusedTryAgain(fromPaste: Boolean): Stage {
        check(stage == Stage.REFUSED)
        stage = if (fromPaste) Stage.PASTE else Stage.CAMERA
        return stage
    }

    /** Scan again on F03.02: back to the scanner. */
    fun expiredScanAgain(): Stage {
        check(stage == Stage.EXPIRED)
        stage = Stage.CAMERA
        return stage
    }

    /** Paste a link instead on F03.02: the paste screen. */
    fun expiredPaste(): Stage {
        check(stage == Stage.EXPIRED)
        stage = Stage.PASTE
        return stage
    }

    fun backToConnection(): Stage {
        check(stage == Stage.CAMERA || stage == Stage.CONFIRM || stage == Stage.PASTE)
        stage = Stage.CONNECTION
        return stage
    }

    /** A valid `karga-pair://` code was scanned: confirm the server before pairing (F01.04). */
    fun scanned(): Stage {
        check(stage == Stage.CAMERA)
        stage = Stage.CONFIRM
        return stage
    }

    /** The user chose "Pair with …" on the confirm screen (F01.05 starts). */
    fun startPairing(): Stage {
        check(stage == Stage.CONFIRM)
        stage = Stage.PAIRING
        return stage
    }

    /** The server refused or the request failed: back to confirm with a fixed message. */
    fun pairingRefused(): Stage {
        check(stage == Stage.PAIRING)
        stage = Stage.CONFIRM
        return stage
    }

    /** The server could not be reached (F04.03): the progress screen stays under the notice sheet. */
    fun pairingUnreachable(): Stage {
        check(stage == Stage.PAIRING)
        stage = Stage.UNREACHABLE
        return stage
    }

    /** "Try again" on the unreachable notice: the join is repeated. */
    fun tryAgain(): Stage {
        check(stage == Stage.UNREACHABLE)
        stage = Stage.PAIRING
        return stage
    }

    /** The server admitted this phone (F01.06). The last stage: "Start chatting" is the route's. */
    fun pairingSucceeded(): Stage {
        check(stage == Stage.PAIRING)
        stage = Stage.PAIRED
        return stage
    }
}
