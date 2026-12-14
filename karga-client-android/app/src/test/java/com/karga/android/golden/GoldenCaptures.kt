package com.karga.android.golden

import java.io.File

/**
 * Where screen captures go and when they may be written. Shared by the capture suites that render the approved
 * Karga states on the JVM (F46 frames, the brand), so one rule covers every capture.
 */
object GoldenCaptures {

    /**
     * The ONE record gate: captures write only when Gradle is given -Precord (karga.captures.record=true, which
     * turns on roborazzi.test.record). A plain test run records nothing, so testdata/design/impl stays as committed.
     */
    fun initRecordMode() {
        if (System.getProperty("karga.captures.record") == "true") {
            System.setProperty("roborazzi.test.record", "true")
        } else {
            System.clearProperty("roborazzi.test.record")
        }
    }

    /** A file in the repo, found by walking up from the test workdir to the repo root. */
    fun repoFile(path: String): File = File(repoRoot(), path)

    /** The repo root: the directory that holds AGENTS.md. */
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(6) {
            if (File(dir, "AGENTS.md").exists()) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate the repo root (AGENTS.md) from the test workdir")
    }

    /** Captures land in testdata/design/impl/<batch>/<state>.png. */
    fun implDir(batch: String): File = File(repoRoot(), "testdata/design/impl/$batch").apply { mkdirs() }
}

/**
 * A bare Application for the capture suites. The app's own KargaApplication builds the runtime (stores, the
 * transport), which a rendered frame does not need and must not start under Robolectric.
 */
class FrameHostApp : android.app.Application()
