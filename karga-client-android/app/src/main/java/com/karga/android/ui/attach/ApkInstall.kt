package com.karga.android.ui.attach

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * N15 (fix from the N11.5 review) — installing an APK the agent delivers
 * needs, on Android 8+, BOTH the manifest's REQUEST_INSTALL_PACKAGES
 * permission AND the user's per-app "install unknown apps" grant. Without
 * the grant the package installer silently refuses the ACTION_VIEW, which
 * is how N11.5 shipped. This routes to the system's grant screen first
 * when the grant is missing, then to the installer.
 */
object ApkInstall {
    /** True when this app may launch the package installer right now. */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /**
     * The grant screen for this app ("install unknown apps"), or null when
     * the platform predates the grant (pre-O installs directly).
     */
    fun grantIntent(context: Context): Intent? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            null
        } else {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            )
        }

    /**
     * Install a delivered APK file, or send V to the grant screen — never a
     * silent no-op. Returns false only when even the grant screen cannot be
     * opened (a viewer/launcher fault), which the caller shows visibly.
     *
     * N18-C: every outcome emits one [com.karga.android.domain.MediaLog]
     * line — install-launched, grant-screen or launch-failed. The canInstall
     * and grantIntent seams exist for the record test; production uses the
     * context-reading defaults.
     */
    fun launch(
        context: Context,
        apkUri: Uri,
        canInstall: (Context) -> Boolean = ::canInstall,
        grantIntent: (Context) -> Intent? = ::grantIntent,
    ): Boolean {
        val install =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(apkUri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val started = runCatching {
            if (canInstall(context)) {
                context.startActivity(install)
                com.karga.android.domain.MediaLog.outcome(
                    com.karga.android.domain.MediaLog.KIND_INSTALL, "install-launched",
                )
                true
            } else {
                val grant = grantIntent(context)
                if (grant == null) {
                    // no grant screen exists on this platform path — nothing
                    // was opened; false (never a silent no-op) + the failed line
                    false
                } else {
                    context.startActivity(grant)
                    com.karga.android.domain.MediaLog.outcome(
                        com.karga.android.domain.MediaLog.KIND_INSTALL, "grant-screen",
                    )
                    true
                }
            }
        }.getOrDefault(false)
        // N18-C: one line per install outcome — even the cannot-open fault
        if (!started) com.karga.android.domain.MediaLog.outcome(
            com.karga.android.domain.MediaLog.KIND_INSTALL, "launch-failed",
        )
        return started
    }
}
