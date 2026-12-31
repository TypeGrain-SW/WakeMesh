package dev.wakemesh.app.ui.common

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import java.time.ZoneId

data class ClockTick(val nowUtcMs: Long, val style: TimeStyle)

/** Follows the system minute tick. There is no polling, so an idle clock costs one redraw per minute. */
@Composable
fun rememberClockTick(): ClockTick {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    var tick by remember(context, locale) { mutableStateOf(readClock(context, locale)) }
    LifecycleStartEffect(context, locale) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                tick = readClock(context, locale)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        tick = readClock(context, locale)
        onStopOrDispose { context.unregisterReceiver(receiver) }
    }
    return tick
}

private fun readClock(context: Context, locale: java.util.Locale) = ClockTick(
    nowUtcMs = System.currentTimeMillis(),
    style = TimeStyle(ZoneId.systemDefault(), locale, DateFormat.is24HourFormat(context)),
)
