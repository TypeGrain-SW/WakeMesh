package dev.wakemesh.runtime.audio

import android.app.NotificationManager

/**
 * True while "Do not disturb" mutes alarms: total silence, or a priority mode in which the user has not
 * allowed them. The silent mode and the usual priority mode let alarms through. Since targetSdk 35 an
 * application cannot lift this mode, so it can only be shown.
 */
internal fun NotificationManager.mutesAlarms(): Boolean = when (currentInterruptionFilter) {
    NotificationManager.INTERRUPTION_FILTER_NONE -> true
    NotificationManager.INTERRUPTION_FILTER_PRIORITY ->
        consolidatedNotificationPolicy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS == 0
    else -> false
}
