package com.karga.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X2-A (HQ4-01/03) — the release variant is the build V installs, and three of
 * its properties are invisible at runtime until they fail on his phone: the
 * fragment pin that lets `lintVitalRelease` pass, the R8 keeps that let the wire
 * models survive minification, and the fact that neither lint nor the key was
 * quietly traded away to make the build go green. The signing key itself is
 * checked by the `verifyReleaseSigning` gradle task (object identity, and the
 * keystore's existence); these are the parts a JVM test can see: the rule in
 * the build script's text. Its behaviour was checked with real builds (see the
 * commit that introduced it): stopped without a key, unsigned on request,
 * signed with the configured key, refused inside the checkout.
 *
 * Same shape as [com.karga.android.EdgeToEdgePinsTest]: a source/config-text guard, because there is no
 * other way to test it off-device.
 */
class ReleaseBuildGuardTest {

    private fun file(vararg relative: String): String {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            for (r in relative) {
                File(dir, r).takeIf { it.isFile }?.let { return it.readText() }
            }
            dir = dir.parentFile
        }
        error("cannot locate ${relative.first()} from ${System.getProperty("user.dir")}")
    }

    private val gradle: String get() = file("build.gradle.kts", "app/build.gradle.kts")
    private val pro: String get() = file("proguard-rules.pro", "app/proguard-rules.pro")
    private val catalog: String get() = file(
        "../gradle/libs.versions.toml",
        "gradle/libs.versions.toml",
    )

    /** the release {} block only — so a debug-side setting cannot satisfy these. */
    private fun releaseBlock(): String {
        val start = gradle.indexOf("release {").also {
            assertTrue("build.gradle.kts has no release build type", it >= 0)
        }
        var depth = 0
        var i = gradle.indexOf('{', start)
        while (i < gradle.length) {
            when (gradle[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return gradle.substring(start, i + 1)
                }
            }
            i++
        }
        error("unbalanced release block in build.gradle.kts")
    }

    @Test
    fun `release actually minifies and shrinks`() {
        val b = releaseBlock()
        assertTrue("release must set isMinifyEnabled = true", b.contains("isMinifyEnabled = true"))
        assertTrue("release must set isShrinkResources = true", b.contains("isShrinkResources = true"))
    }

    @Test
    fun `release never signs with the debug key`() {
        val b = releaseBlock()
        assertTrue(
            "release must not use the debug signing config: Play refuses it, and a phone that took it " +
                "could not install the real key's build over it",
            !b.contains("""getByName("debug")"""),
        )
        assertTrue(
            "release signs with the upload keystore when one is configured",
            b.contains("""signingConfigs.getByName("upload")"""),
        )
    }

    @Test
    fun `the release keystore comes from the environment or the user's gradle properties, never from the repository`() {
        val names = listOf(
            "KARGA_UPLOAD_KEYSTORE",
            "KARGA_UPLOAD_KEYSTORE_PASSWORD",
            "KARGA_UPLOAD_KEY_ALIAS",
            "KARGA_UPLOAD_KEY_PASSWORD",
        )
        for (name in names) {
            assertTrue("$name is one of the four names the build reads", gradle.contains("\"$name\""))
            assertTrue(
                "$name is not read as a project property: the repository's gradle.properties and -P are closed to it",
                !gradle.contains("findProperty(\"$name") && !gradle.contains("gradleProperty(\"$name"),
            )
        }
        assertTrue("the environment is read", gradle.contains("System.getenv(name)"))
        assertTrue(
            "the only file read for a signing value is the user's own ~/.gradle/gradle.properties",
            gradle.contains("gradle.gradleUserHomeDir.resolve(\"gradle.properties\")"),
        )
        assertTrue(
            "the repository's tracked gradle.properties is guarded against carrying the names",
            gradle.contains("rootProject.file(\"gradle.properties\")") && gradle.contains("a tracked file"),
        )
        assertTrue("a keystore inside the checkout is refused", gradle.contains("is inside the checkout"))
        assertTrue(
            "no keystore file is named in the build script",
            !gradle.contains(".jks") && !gradle.contains(".keystore"),
        )
    }

    @Test
    fun `a release build without a keystore stops, unless it was asked for unsigned`() {
        assertTrue("requireReleaseSigning exists", gradle.contains("tasks.register(\"requireReleaseSigning\")"))
        assertTrue(
            "it runs first in every release variant (preGithubReleaseBuild, prePlayReleaseBuild)",
            gradle.contains("""Regex("(pre|package|bundle)[A-Z][A-Za-z]*Release(Build)?")"""),
        )
        assertTrue(
            "the only way past it is the explicit -Pkarga.release.unsigned=true",
            gradle.contains("findProperty(\"karga.release.unsigned\")"),
        )
    }

    @Test
    fun `lintVitalRelease is not switched off to make the build pass`() {
        assertTrue(
            "lint { checkReleaseBuilds = false } would hide the real fix",
            !gradle.contains("checkReleaseBuilds"),
        )
        assertTrue("lintOptions/lint disable must not silence release lint", !gradle.contains("abortOnError = false"))
    }

    @Test
    fun `fragment is pinned above the activity-result floor`() {
        val ver = Regex("""fragmentKtx\s*=\s*"(\d+)\.(\d+)\.(\d+)"""").find(catalog)
        assertTrue("libs.versions.toml must pin fragmentKtx", ver != null)
        val (major, minor, _) = ver!!.destructured
        // InvalidFragmentVersionForActivityResult fires below 1.3.0
        assertTrue(
            "fragment-ktx must be >= 1.3.0, found ${ver.value}",
            major.toInt() > 1 || (major.toInt() == 1 && minor.toInt() >= 3),
        )
        assertTrue(
            "the app must declare the fragment dependency, not rely on a transitive one",
            gradle.contains("libs.androidx.fragment.ktx"),
        )
    }

    @Test
    fun `the R8 keeps the wire models need are all present`() {
        // Without the eddsa dontwarn the R8 build fails outright (HQ4-03).
        assertTrue(pro.contains("-dontwarn sun.security.x509.**"))
        assertTrue(pro.contains("class com.karga.android.**\$\$serializer"))
        assertTrue(pro.contains("class com.karga.android.** {"))
        assertTrue("app models need a serializer(...) keep", pro.contains("KSerializer serializer(...)"))
        assertTrue("Json/JsonElement need their own keeps", pro.contains("class kotlinx.serialization.json.**"))
        assertTrue("generic types vanish without Signature", Regex("""-keepattributes[^\n]*\bSignature\b""").containsMatchIn(pro))
    }
}
