package pushroute

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.app.job.JobParameters
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** The calls of an app, and of the system, that nothing else goes through. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PublicCallsTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val transport = RecordingTransport()
    private val flags = app.applicationInfo.flags

    @Before fun clean() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        // A question that another test left open.
        Permissions.answered(false)
    }

    @After fun stop() {
        Push.shutdown()
        app.applicationInfo.flags = flags
    }

    private fun started() {
        Push.start(app, testConfig, transport, FakePlatform())
        assertTrue(runBlocking { Push.synced() })
    }

    private fun reason(): TestDeviceCodeException.Reason = runBlocking {
        try { Push.testDeviceCode(); throw AssertionError("a code was given") } catch (refused: TestDeviceCodeException) { refused.reason }
    }

    @Test fun `a code for a test device is only for a build of the developer`() {
        assertEquals(TestDeviceCodeException.Reason.NOT_REGISTERED, reason())
        transport.answers["POST device/test-code"] = """{"code":"ABCDEFGHJK","expiresAt":1800000600}"""
        started()
        app.applicationInfo.flags = flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        assertEquals(TestDeviceCodeException.Reason.NOT_A_DEVELOPMENT_BUILD, reason())
        assertFalse("POST device/test-code" in transport.calls)
        app.applicationInfo.flags = flags or ApplicationInfo.FLAG_DEBUGGABLE
        assertEquals("ABCDE-FGHJK", runBlocking { Push.testDeviceCode() }.formatted)
    }

    @Test fun `the question about notifications can be awaited`() {
        started()
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(manager).setNotificationsEnabled(false)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val answer = CoroutineScope(Dispatchers.Unconfined).async { Push.Notifications.requestPermission(activity) }
        assertEquals(PermissionActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        assertFalse(answer.isCompleted)
        val question = Robolectric.buildActivity(PermissionActivity::class.java).create()
        shadowOf(manager).setNotificationsEnabled(true)
        question.get().onRequestPermissionsResult(1, arrayOf(), intArrayOf())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(runBlocking { answer.await() })
    }

    @Test fun `the job of the system sends what waits, and comes back when it is stopped`() {
        val job = Robolectric.buildService(PushSyncJob::class.java).create().get()
        val params = ReflectionHelpers.callConstructor(JobParameters::class.java)
        assertFalse("an app that was never set up has nothing to send", job.onStartJob(params))

        started()
        transport.offline = true
        Push.User.joinGroup("g")
        transport.offline = false
        assertTrue("it is still working", job.onStartJob(params))
        eventually("the group goes up and the job ends") { "PUT device/groups/g" in transport.calls && shadowOf(job).isJobFinished }
        assertFalse("everything was sent", shadowOf(job).isRescheduleNeeded)
        assertTrue(job.onStopJob(params))
    }
}
