package com.karga.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the build file must and must not do. The gateway contract reaches `generateContract` through HERMES_CONTRACT (the
 * environment, or local.properties) and nothing else (release plan, step 1.5). The side-by-side switch is opt-in and
 * renames debug builds and a release asked for unsigned, never a signed one (K62).
 */
class BuildFilePinsTest {

    private fun file(path: String): File {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, path).takeIf { it.exists() }?.let { return it }
            dir = dir.parentFile
        }
        error("cannot locate $path")
    }

    @Test
    fun `the Hermes contract path has no default under a home directory`() {
        val build = file("app/build.gradle.kts").readText()
        assertFalse("no home path hardcoded in the build file", build.contains("/home/"))
        assertFalse("no user-home default either", build.contains("user.home"))
        assertTrue("the contract comes from HERMES_CONTRACT", build.contains("System.getenv(\"HERMES_CONTRACT\")"))
        assertTrue(
            "or from the same key in local.properties",
            build.contains("local.properties") && build.contains("getProperty(\"HERMES_CONTRACT\")"),
        )
    }

    /**
     * K62: the side-by-side switch is opt-in. It renames debug builds, and a release build only when that is asked for
     * unsigned too, to be measured; one that Gradle signs keeps its application id whatever the command line says, and
     * nothing changes on a day when the switch is not given.
     */
    @Test
    fun `the side-by-side switch is opt-in and never renames a signed release`() {
        val build = file("app/build.gradle.kts").readText()
        assertTrue("read from a Gradle property", build.contains("findProperty(\"karga.sideBySide\")"))
        val start = build.indexOf("if (sideBySide) {")
        assertTrue("guarded by the switch", start >= 0)
        val end = build.indexOf("\n}\n", start) + 3
        val block = build.substring(start, end)
        assertTrue("the id changes inside the switch's block", block.contains("applicationId.set(\"com.karga.android.dev\")"))
        assertTrue(
            "a release is renamed only when it is asked for unsigned",
            block.contains("if (releaseUnsigned) listOf(\"debug\", \"release\") else listOf(\"debug\")") &&
                block.contains("if (variant.buildType in renamed) variant.applicationId.set("),
        )
        assertTrue("the base id is unchanged", build.contains("applicationId = \"com.karga.android\""))
        val code = build.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        assertEquals("the second id is set in exactly one line of code", 1, Regex("com\\.karga\\.android\\.dev").findAll(code).count())
    }

    @Test
    fun `the side-by-side name lives in its own resource folder, reached only through the switch`() {
        assertEquals(
            "the override names the dev build",
            "Karga Dev",
            file("app/src/sideBySide/res/values/strings.xml").readText().substringAfter("<string name=\"app_name\">").substringBefore("</string>"),
        )
        assertEquals(
            "the app itself keeps its name",
            "Karga",
            file("app/src/main/res/values/strings.xml").readText().substringAfter("<string name=\"app_name\">").substringBefore("</string>"),
        )
        val build = file("app/build.gradle.kts").readText()
        val mentions = Regex("src/sideBySide/res").findAll(build).count()
        assertEquals("the folder is added in exactly one place", 1, mentions)
    }

    /**
     * D4: the About row shows the build's git hash. There may be none to have: a source archive has no git folder, and
     * git may not be installed. The stamp is "unknown" then, and the build goes on. The workflow builds from a source
     * archive to see that it does.
     */
    @Test
    fun `the git version stamp is best-effort`() {
        val build = file("app/build.gradle.kts").readText()
        val stamp = Regex("""val gitSha = (.*\n)*?\s*buildConfigField\("String", "GIT_SHA""").find(build)?.value
            ?: error("the stamp is not defined")
        assertEquals("git is asked once, for the stamp", 1, Regex("""commandLine\("git", """).findAll(build).count())
        assertTrue("the exit value of git is not checked", stamp.contains("isIgnoreExitValue = true"))
        assertTrue("a git that cannot be started is survived", stamp.contains("runCatching"))
        assertTrue("the fallback is kept", stamp.contains("""ifEmpty { "unknown" }"""))
    }
}
