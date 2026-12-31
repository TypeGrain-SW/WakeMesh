package dev.wakemesh.runtime.lan

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The system accepts the type of the service with the permissions of the manifest. The service runs in its own
 * process, so only its notification is visible here. LinkStepTest covers when it starts and stops.
 */
@RunWith(AndroidJUnit4::class)
class LinkServiceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))
    private val keeper = SystemLinkKeeper(context)

    @Before
    fun allow() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }

    @After
    fun stop() {
        context.stopService(Intent(context, LinkService::class.java))
    }

    private fun isShown() = notifications.activeNotifications.any { it.id == LinkService.NOTIFICATION_ID }

    private fun await(condition: () -> Boolean): Boolean {
        // The system may show the notification of a service 10 s later.
        repeat(150) { if (condition()) return true else Thread.sleep(100) }
        return false
    }

    @Test
    fun theServiceRunsInTheForegroundWhileThereArePeers() {
        keeper.keep(false)
        Thread.sleep(2_000)
        assertFalse(isShown())
        keeper.keep(true)
        assertTrue(await(::isShown))
        // This process does not see that the service runs, so this is a second start. It changes nothing.
        keeper.keep(true)
        Thread.sleep(500)
        assertTrue(isShown())
        stop()
        assertTrue(await { !isShown() })
    }
}
