package dev.wakemesh.app

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import dev.wakemesh.runtime.core.ReadinessIssue

/** System pages where the user solves a problem. Vendors may remove a page, so there is a fallback. */
internal object SystemSettings {
    fun open(context: Context, issue: ReadinessIssue) = start(context, pageOf(context, issue))

    fun openApplication(context: Context) = start(context, details(context))

    fun openScreenLock(context: Context) = start(context, Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD))

    private fun pageOf(context: Context, issue: ReadinessIssue): Intent = when (issue) {
        ReadinessIssue.EXACT_ALARMS_OFF ->
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri(context))

        ReadinessIssue.NOTIFICATIONS_OFF ->
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

        ReadinessIssue.FULL_SCREEN_OFF -> when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, packageUri(context))
            else -> details(context)
        }

        ReadinessIssue.OVER_APPS_OFF -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri(context))

        ReadinessIssue.ALARMS_MUTED -> Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS)

        ReadinessIssue.STORAGE_FAILED -> details(context)
    }

    private fun start(context: Context, page: Intent) {
        try {
            context.startActivity(page)
        } catch (_: ActivityNotFoundException) {
            context.startActivity(details(context))
        }
    }

    private fun details(context: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context))

    private fun packageUri(context: Context) = Uri.fromParts("package", context.packageName, null)
}
