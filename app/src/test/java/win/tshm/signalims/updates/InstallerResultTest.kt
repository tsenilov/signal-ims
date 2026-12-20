package win.tshm.signalims.updates

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

// Simulate PackageInstaller callbacks in a sandbox. No network or APK installation.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class InstallerResultTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val notices get() = app.getSystemService(NotificationManager::class.java)
    private val action = Intent("test.CONFIRM")
    private fun start() {
        Updater.init(app)
        app.getSharedPreferences("updates-v1", Context.MODE_PRIVATE).edit().putInt("session", 119).commit()
    }
    private fun request(id: Int = 119) =
        Updater.result(app, id, PackageInstaller.STATUS_PENDING_USER_ACTION, action)
    private fun finish() = Updater.result(app, 119, PackageInstaller.STATUS_FAILURE_ABORTED, null)

    @Test fun onlyForegroundReceivesMatchingConfirmation() {
        start()
        shadowOf(notices).setNotificationsEnabled(true)
        val seen = mutableListOf<Intent>()
        val detach = Updater.attach { seen.add(it) }
        try {
            request(118)
            assertTrue(seen.isEmpty())
            request()
            assertEquals(listOf(action), seen)
            assertFalse(notices.activeNotifications.any { it.id == 406 })
            finish()
            request()
            assertEquals(1, seen.size)
            assertNull(Updater.state.value.session)
        } finally { detach() }
    }

    @Test fun disabledNotificationsDeferOnlyUntilFirstResume() {
        start()
        shadowOf(notices).setNotificationsEnabled(false)
        request()
        val seen = mutableListOf<Intent>()
        repeat(2) { Updater.attach { seen.add(it) }.invoke() }
        assertEquals(listOf(action), seen)
        finish()
    }

    @Test fun backgroundNotificationDoesNotRelaunchOnResume() {
        start()
        shadowOf(notices).setNotificationsEnabled(true)
        request()
        assertEquals(1, notices.activeNotifications.count { it.id == 406 })
        Updater.attach { fail("Already routed to a notification"); false }.invoke()
        finish()
        assertFalse(notices.activeNotifications.any { it.id == 406 })
    }

    @Test fun staleIdAfterProcessRestartCannotBlockOrRepeatAnInstall() {
        val prefs = app.getSharedPreferences("updates-v1", Context.MODE_PRIVATE)
        // Robolectric clears app storage between tests but may reuse Kotlin
        // objects. Recreate cold initialization even after other callback tests.
        Updater::class.java.getDeclaredField("initialized").apply {
            isAccessible = true
            setBoolean(Updater, false)
        }
        assertTrue(prefs.edit().putInt("session", 750).commit())
        Updater.init(app)
        assertEquals(750, Updater.state.value.session)
        kotlinx.coroutines.runBlocking { Updater.reconcile(app) }
        assertNull(Updater.state.value.session)
        assertFalse(prefs.contains("session"))
        assertTrue(app.packageManager.packageInstaller.mySessions.isEmpty())
    }

    @Test fun staleCancellationCannotAffectReplacementSession() {
        start()
        request()
        kotlinx.coroutines.runBlocking { Updater.reconcile(app, cancelId = 118) }
        assertEquals(119, Updater.state.value.session)
        finish()
    }
}
