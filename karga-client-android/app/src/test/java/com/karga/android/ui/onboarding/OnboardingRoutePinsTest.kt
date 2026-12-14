package com.karga.android.ui.onboarding

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The approved flows go from F01.06 (paired) straight to F01.07 (home): there is no loading screen between
 * them, and the chat's own connection notice (flow 26) covers the first connection. "Start chatting" then has
 * to connect in a scope that outlives this route, because the saved config flips the app gate to the chat at
 * once, which ends the route.
 *
 * The route cannot be driven to "paired" off-device (the join needs a server), so these pins read the source,
 * in the manner of [com.karga.android.EdgeToEdgePinsTest].
 */
class OnboardingRoutePinsTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val candidate = File(dir, path)
            if (candidate.exists()) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path from ${System.getProperty("user.dir")}")
    }

    private val route by lazy { moduleFile("src/main/java/com/karga/android/ui/onboarding/OnboardingRoute.kt").readText() }

    @Test
    fun `start chatting saves and connects in the runtime's scope, then calls back on the main thread`() {
        val start = route.indexOf("val startChatting")
        assertTrue("the Start chatting action exists", start >= 0)
        val end = route.indexOf("\n        }\n", start)
        val body = route.substring(start, end)
        assertTrue("the runtime's scope, which the gate cannot cancel", "runtime.backgroundScope.launch {" in body)
        val save = body.indexOf("runtime.configStore.save(")
        val connect = body.indexOf("runtime.applyConfig(")
        val done = body.indexOf("withContext(Dispatchers.Main.immediate) { onConnected() }")
        assertTrue("the server is saved", save >= 0)
        assertTrue("then connected", connect > save)
        assertTrue("the callback follows, on the main thread", done > connect)
        assertFalse("never this route's own scope", "scope.launch" in body)
    }

    @Test
    fun `the route waits for nothing between start chatting and the chat`() {
        assertFalse("no loading screen", "LoadingScreen" in route)
        assertFalse("no handshake wait", "HANDSHAKE_TIMEOUT" in route || "TransportStatus" in route)
        assertFalse("no polling", "delay(" in route)
    }

    @Test
    fun `the splash is the app gate's, shown once per process, and no longer a stage of this route`() {
        val activity = moduleFile("src/main/java/com/karga/android/MainActivity.kt").readText()
        assertTrue("the gate shows the splash", activity.contains("ui.onboarding.SplashScreen("))
        assertTrue("and remembers that it did, for the life of the process", activity.contains("private var splashShown = false"))
        assertFalse("not a stage of onboarding", "Stage.SPLASH" in route || "SplashScreen" in route)
        assertFalse("nor of its flow", "SPLASH" in moduleFile("src/main/java/com/karga/android/ui/onboarding/OnboardingFlow.kt").readText())
    }
}
