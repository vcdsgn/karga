import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// K44: the app carries no Firebase project. Firebase starts only from the client settings the paired server
// sends (AndroidFirebaseBootstrap); nothing is read from a local file at build time.

// Release signing (release plan, item 1.8 and Step 3). A release build is signed with a keystore that is never in
// this repository. Its path and passwords are read from exactly two places: the environment, then
// ~/.gradle/gradle.properties. Not from any file under the repository, and not from the command line, where a
// password would sit in a shell history. Four names, all four or none:
//
//   KARGA_UPLOAD_KEYSTORE            the keystore file, an absolute path outside the checkout (under ~/.config/karga/, mode 600)
//   KARGA_UPLOAD_KEYSTORE_PASSWORD
//   KARGA_UPLOAD_KEY_ALIAS
//   KARGA_UPLOAD_KEY_PASSWORD
//
// The keystore is the upload key: Play App Signing holds the app signing key. A GitHub APK is built unsigned
// (-Pkarga.release.unsigned=true) and signed afterwards with the app signing key, so both carry one signature.
// Without the key and without that opt-out a release build stops before it produces anything. Never the debug
// key: Play refuses it, and a phone that took it could not install the real key's build over it.

/** The four names, in the order [releaseKeystore] reads them. */
val signingNames = listOf(
    "KARGA_UPLOAD_KEYSTORE",
    "KARGA_UPLOAD_KEYSTORE_PASSWORD",
    "KARGA_UPLOAD_KEY_ALIAS",
    "KARGA_UPLOAD_KEY_PASSWORD",
)

/** One signing value: the environment first, then ~/.gradle/gradle.properties. Blank counts as unset. */
fun signingValue(name: String): String? {
    System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val userProperties = gradle.gradleUserHomeDir.resolve("gradle.properties")
    if (!userProperties.isFile) return null
    return Properties().apply { userProperties.inputStream().use { load(it) } }
        .getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
}

class ReleaseKeystore(val file: File, val storePassword: String, val alias: String, val keyPassword: String)

/** The upload keystore as configured, or null when none of the four values is. Half configured is an error. */
val releaseKeystore: ReleaseKeystore? = run {
    val values = signingNames.map(::signingValue)
    if (values.all { it == null }) return@run null
    val missing = signingNames.filterIndexed { i, _ -> values[i] == null }
    require(missing.isEmpty()) {
        "Release signing is half configured: ${missing.joinToString(", ")} ${if (missing.size == 1) "is" else "are"} unset. " +
            "Give all four values, in the environment or ~/.gradle/gradle.properties, or none."
    }
    // An absolute path: "~" is not expanded here (Gradle does not expand it either). A relative one lands inside
    // the checkout and is refused below.
    ReleaseKeystore(file(values[0]!!), values[1]!!, values[2]!!, values[3]!!)
}

/** The directory git treats as the root of this checkout (the nearest ancestor with a .git); else this project. */
val repositoryRoot: File =
    generateSequence(rootDir) { it.parentFile }.firstOrNull { File(it, ".git").exists() } ?: rootDir

// "Never from the repository" is enforced, not only asked for: the values are not read from here, and their
// appearing in the project's own tracked gradle.properties stops every build before one can be committed by habit.
run {
    val projectProperties = rootProject.file("gradle.properties")
    val lines = if (projectProperties.isFile) projectProperties.readLines() else emptyList()
    val present = signingNames.filter { name -> lines.any { it.trim().startsWith("$name =") || it.trim().startsWith("$name=") } }
    require(present.isEmpty()) {
        "${present.joinToString(", ")} ${if (present.size == 1) "is" else "are"} set in ${projectProperties.name}, a tracked file. " +
            "Signing values belong in ~/.gradle/gradle.properties or the environment, never in the repository. " +
            "Remove ${if (present.size == 1) "that line" else "those lines"} before the next commit."
    }
}

// The keystore itself stays outside the checkout as well.
releaseKeystore?.let {
    val canonical = runCatching { it.file.canonicalPath }.getOrDefault(it.file.absolutePath)
    val root = runCatching { repositoryRoot.canonicalPath }.getOrDefault(repositoryRoot.absolutePath)
    require(!(canonical == root || canonical.startsWith(root + File.separator))) {
        "The release keystore ${it.file} is inside the checkout ($root). Keep it outside, e.g. under ~/.config/karga/ with mode 600."
    }
}

/** True when a release build was asked for unsigned: -Pkarga.release.unsigned=true. It is not a secret, so the command line will do for it. */
val releaseUnsigned = (findProperty("karga.release.unsigned") as String?)?.trim()?.equals("true", ignoreCase = true) == true

/** True when a build should sit beside the installed Karga: -Pkarga.sideBySide=true (K62). Off on a normal day, so the gate never sees it. */
val sideBySide = (findProperty("karga.sideBySide") as String?)?.trim()?.equals("true", ignoreCase = true) == true

android {
    namespace = "com.karga.android"
    // compileSdk tracks the newest SDK the toolchain expects (deps demand 37);
    // targetSdk stays 36 per the A1 brief — they move independently.
    compileSdk = 37

    defaultConfig {
        // Play identity is independent of the Kotlin namespace above.
        applicationId = "com.karga.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 21
        versionName = "0.1.19"

        // D4 (About row): the build's git sha — "0.1.0 (c72b2a0)". Best-effort:
        // outside a work tree (a source archive), or without git, it is
        // "unknown". A failed git call must not stop the build.
        val gitSha = runCatching {
            providers.exec {
                commandLine("git", "rev-parse", "--short", "HEAD")
                isIgnoreExitValue = true
            }.standardOutput.asText.get().trim()
        }.getOrDefault("").ifEmpty { "unknown" }
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
    }

    signingConfigs {
        // Only when all four values are configured (see the signing notes above this block); nothing here has a default.
        releaseKeystore?.let {
            create("upload") {
                storeFile = it.file
                storePassword = it.storePassword
                keyAlias = it.alias
                keyPassword = it.keyPassword
            }
        }
    }

    buildTypes {
        release {
            // X2-A (HQ4-02/03): the build V installs. R8 + resource shrink take
            // it from 17.6 MB / 15 dex to ~4 MB / 1 dex, and only a
            // non-debuggable package is one ART will background-AOT and take a
            // baseline profile on (HQ4-04 comes later).
            isMinifyEnabled = true
            isShrinkResources = true
            // The upload keystore when one is configured, unless the build was asked for unsigned: then the
            // artifact is unsigned whatever is configured, for apksigner to sign with the app signing key.
            // With no keystore and no such request, requireReleaseSigning stops the build first.
            // Never the debug key again (release plan, blocker 4): Play refuses it, and a phone that took it
            // could not install the real key's build over it. The move off the debug key is one reinstall and
            // a re-pair on the phones that have it, done once.
            if (releaseKeystore != null && !releaseUnsigned) signingConfig = signingConfigs.getByName("upload")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    // K57: two builds from one source. `github` is the app as it was: it installs the APKs Hermes delivers.
    // `play` carries no install permission, and a delivered APK is saved like any other file. Same package
    // and signing, so a phone moves between them without uninstalling. Development, the gate and the install
    // steps use github; `test assembleDebug` builds and tests both.
    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            buildConfigField("String", "DISTRIBUTION", "\"github\"")
            buildConfigField("boolean", "INSTALL_DELIVERED_APKS", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("String", "DISTRIBUTION", "\"play\"")
            buildConfigField("boolean", "INSTALL_DELIVERED_APKS", "false")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Kotlin toolchain is built into AGP 9 — jvmTarget follows compileOptions.

    testOptions {
        unitTests {
            // EveryControlDoesSomethingTest composes the whole route once per scene, some sixty of them: Gradle's
            // default of 512 MB for a test process is not enough beside the other classes
            all { it.maxHeapSize = "1536m" }
            // Roborazzi/Robolectric need resources + assets (fonts, drawables)
            // to render the Compose states on the JVM.
            isIncludeAndroidResources = true
        }
    }
}

// K62: a work-in-progress build next to the real app. Only on request, so the gate and a normal day are unchanged:
// the debug builds, and a release build that is asked for unsigned, get their own application id and name, so one
// installs beside the signed Karga and pairs as a second device. The renamed release is for measuring what users get on
// a phone that has the real app; a release that Gradle signs is never renamed. Class names stay where they are (launch it as com.karga.android.dev/com.karga.android.MainActivity);
// the authorities are built from the application id, so they cannot clash; signing is the debug key, as for any
// debug build.
if (sideBySide) {
    val renamed = if (releaseUnsigned) listOf("debug", "release") else listOf("debug")
    renamed.forEach { android.sourceSets.getByName(it).res.srcDir("src/sideBySide/res") }
    androidComponents {
        onVariants { variant -> if (variant.buildType in renamed) variant.applicationId.set("com.karga.android.dev") }
    }
}

// X2-A (HQ4-02) stands, with a new rule (release plan, blocker 4): a release build with the wrong signer is
// worse than no release build. Wrong is now the debug key — Play refuses it, and a phone that took it could not
// install the real key's build over it. This rides with `test` and `check`, so the gate reads the rule on every
// run; object identity, not a text match, so re-wiring the config cannot slip past it.
val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    description =
        "Checks the release signing rule: never the debug key; a configured keystore exists outside the repository."
    val state = providers.provider {
        val release = android.buildTypes.getByName("release")
        val debug = android.signingConfigs.getByName("debug")
        val actual = release.signingConfig
        require(actual !== debug) {
            "release is signed with the debug key. Play refuses it, and a phone that took it could not install " +
                "the real key's build over it. Sign with the upload keystore (KARGA_UPLOAD_KEYSTORE and its three " +
                "values, see the signing notes in this file), or build unsigned and sign with apksigner."
        }
        releaseKeystore?.let { require(it.file.isFile) { "the release keystore ${it.file} does not exist" } }
        if (releaseUnsigned) {
            "release builds are UNSIGNED on request (-Pkarga.release.unsigned=true), whatever keystore is " +
                "configured: sign the artifact before it leaves this machine"
        } else if (actual == null) {
            "release has no keystore: a release build stops before packaging unless " +
                "-Pkarga.release.unsigned=true (then apksigner signs the APK)"
        } else {
            "release signs with ${actual.storeFile} (alias ${actual.keyAlias})"
        }
    }
    doLast { logger.lifecycle("verifyReleaseSigning: ${state.get()}") }
}
// The suite is the gate the PM runs, so the guard rides with it as well as with check.
tasks.matching { it.name == "test" || it.name == "check" }.configureEach { dependsOn(verifyReleaseSigning) }

val requireReleaseSigning = tasks.register("requireReleaseSigning") {
    description = "Stops a release build that has no keystore, unless -Pkarga.release.unsigned=true was given."
    val signed = providers.provider { releaseKeystore != null }
    val unsigned = providers.provider { releaseUnsigned }
    doLast {
        require(signed.get() || unsigned.get()) {
            "no release keystore. Set KARGA_UPLOAD_KEYSTORE, KARGA_UPLOAD_KEYSTORE_PASSWORD, KARGA_UPLOAD_KEY_ALIAS and " +
                "KARGA_UPLOAD_KEY_PASSWORD in ~/.gradle/gradle.properties or the environment (release plan, Step 3), or " +
                "build unsigned with -Pkarga.release.unsigned=true and sign the APK with apksigner."
        }
        if (unsigned.get()) {
            logger.lifecycle(
                "requireReleaseSigning: UNSIGNED release on request (-Pkarga.release.unsigned=true); " +
                    "sign it before it leaves this machine",
            )
        }
    }
}
// The first task of every release variant (preGithubReleaseBuild, prePlayReleaseBuild): an unconfigured release
// fails in seconds, before anything is compiled. Matching on the name keeps both flavours under the rule.
tasks.matching { Regex("(pre|package|bundle)[A-Z][A-Za-z]*Release(Build)?").matches(it.name) }
    .configureEach { dependsOn(requireReleaseSigning) }

// A GitHub APK that Gradle signed carries the upload key's signature. Play delivers the app signing key's, so
// such an APK on a GitHub Release would not match Play's build: nobody could move between them without an
// uninstall. The maintainer builds it unsigned and signs it with the app signing key (README). Others, who sign
// everything with one key of their own, are doing right by themselves, so this warns and does not stop.
tasks.matching { it.name == "packageGithubRelease" }.configureEach {
    val signedByGradle = providers.provider { releaseKeystore != null && !releaseUnsigned }
    doLast {
        if (signedByGradle.get()) {
            logger.warn(
                "app-github-release.apk is signed with the upload key (${releaseKeystore?.file}). A GitHub Release must " +
                    "carry the app signing key's signature, or a Play install and a GitHub install cannot replace one " +
                    "another: build with -Pkarga.release.unsigned=true, then sign it with apksigner (README).",
            )
        }
    }
}

// PM (D10 flake ×3): capture recording is opt-in — `./gradlew test -Precord`.
// Plain runs (the full gate) write NOTHING to testdata/design/impl: Roborazzi's
// record flag stays off, so no capture files are touched and no run can race
// on them. Recording runs serialize to a single fork for the same reason.
val captureRecording = providers.gradleProperty("record").isPresent
tasks.withType<Test>().configureEach {
    systemProperty("karga.captures.record", captureRecording.toString())
    if (captureRecording) maxParallelForks = 1
    // The pin tests read these three as text (ReleaseBuildGuardTest, BuildFilePinsTest). Gradle does not see a
    // change to them as a change to a test task, so without this a pin could report its previous result after
    // an edit to one of them (seen: the debug-key pin stayed green over a build that put the debug key back).
    // Sources, manifests and resources need no line here: they reach the test task through compilation.
    inputs.file(layout.projectDirectory.file("build.gradle.kts"))
    inputs.file(layout.projectDirectory.file("proguard-rules.pro"))
    inputs.file(rootProject.file("gradle/libs.versions.toml"))
    // The signing rule is read before any test runs, so a release that went back to the debug key is reported
    // in seconds, not after a minute of green tests.
    mustRunAfter(verifyReleaseSigning)
}

dependencies {
    // Compose — Foundation only. No Material (brief 6j: brutalist-minimal, custom tokens).
    // ui-tooling is deliberately absent: it transitively pulls material3.
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)

    // Unidirectional state (MVI-ish).
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    // X2-A (HQ4-01): explicit fragment >= 1.3.0 for activity-result registry, so
    // lintVitalRelease stops failing on InvalidFragmentVersionForActivityResult.
    implementation(libs.androidx.fragment.ktx)

    // Wire: WebSocket + JSON (tui_gateway JSON-RPC — A3 transport layer).
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    // A3: per-session seq watermarks + replay_epoch persistence across restarts.
    implementation(libs.androidx.datastore.preferences)

    // A11: last-resort Ed25519 keygen when the platform KPG is broken on an
    // OEM provider set. Pure Java, ZERO transitive deps; see README security note.
    implementation(libs.ed25519.java)

    // N14 (R4c, AGENTS.md rule 5 exception): the FCM doorbell — ONE Google
    // library, content-free data messages only. No analytics, no BoM, no
    // google-services Gradle plugin (manual FirebaseOptions init).
    implementation(libs.firebase.messaging)

    // N14 (R4c §5 D fallback): periodic ~15 min wake when push is unavailable.
    implementation(libs.androidx.work.runtime.ktx)

    // A13: scan-to-pair. zxing-embedded chosen over CameraX+ML Kit: no Google
    // Play Services dependency, single-intent integration (ScanContract), tiny
    // surface; pulls only zxing core.
    implementation(libs.zxing.embedded)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver) // A6b: STT contract tests (testOnly)

    // Roborazzi renders the approved Karga states on the JVM at 412dp. A `-Precord` run writes
    // testdata/design/impl/F46/<frame>.png, to compare with the Figma frames; a plain run writes nothing. No device.
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(platform(libs.androidx.compose.bom))
}

// A2: regenerate contract models from Hermes's own OpenRPC contract.
// Source of truth lives outside this repo and is READ-ONLY; generated models
// are checked in so schema drift shows up as reviewable diffs.
abstract class ContractGenTask : DefaultTask() {
    @get:Inject abstract val execOps: ExecOperations

    @get:InputFile abstract val script: RegularFileProperty
    @get:Optional
    @get:InputFile abstract val openrpc: RegularFileProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @get:InputFiles
    val pinnedCuts: ConfigurableFileCollection = project.objects.fileCollection()

    @TaskAction
    fun run() {
        val contract = openrpc.getOrNull()?.asFile
            ?: throw GradleException(
                "generateContract needs Hermes's gateway contract, and the build assumes no location under a home " +
                    "directory. Set HERMES_CONTRACT=/path/to/hermes-agent/apps/shared/src/gateway-contract.openrpc.json, " +
                    "or put that same line in local.properties.",
            )
        val older = pinnedCuts.files.filter { it.isFile }.sorted().flatMap { listOf("--older", it.absolutePath) }
        execOps.exec {
            commandLine(
                "python3",
                script.get().asFile.absolutePath,
                contract.absolutePath,
                "--out",
                outputDir.get().asFile.absolutePath,
                *older.toTypedArray(),
            )
        }
    }
}

/**
 * Where Hermes's gateway contract is: the HERMES_CONTRACT environment variable, else that key in this project's
 * local.properties (git-ignored). There is deliberately no default: nothing in the build may assume a path under
 * somebody's home directory.
 */
fun hermesContract(): File? {
    val fromEnv = System.getenv("HERMES_CONTRACT")?.trim().orEmpty()
    if (fromEnv.isNotEmpty()) return rootProject.file(fromEnv)
    val local = rootProject.file("local.properties")
    if (!local.isFile) return null
    val properties = Properties().apply { local.inputStream().use { load(it) } }
    val fromFile = properties.getProperty("HERMES_CONTRACT")?.trim().orEmpty()
    return if (fromFile.isNotEmpty()) rootProject.file(fromFile) else null
}

tasks.register<ContractGenTask>("generateContract") {
    group = "karga"
    description = "Regenerate kotlinx.serialization contract models from the gateway OpenRPC contract (HERMES_CONTRACT)."
    script = rootProject.file("tools/gen_contract.py")
    hermesContract()?.let { openrpc = it }
    // BL-41: the older supported Hermes, as tools/hermes_contract.py cut them; a field they leave out is nullable
    pinnedCuts.from(rootProject.file("../testdata/contracts/hermes-declared").let { folder ->
        if (folder.isDirectory) folder.walkTopDown().filter { it.name.startsWith("hermes-") && it.extension == "json" }.toList() else emptyList()
    })
    outputDir = project.layout.projectDirectory.dir("src/main/kotlin/com/karga/android/contract/generated")
}
