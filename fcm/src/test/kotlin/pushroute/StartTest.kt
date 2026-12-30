package pushroute

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.UserManager
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication

/** Where and when a process of the app starts: before the phone is unlocked for the first time, or one of several. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val users = app.getSystemService(Context.USER_SERVICE) as UserManager
    private val transport = RecordingTransport()
    private val folder = File(app.noBackupFilesDir, "pushroute")
    private val lines = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before fun clean() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.WARN)
        Push.setLogListener { _, line -> lines += line }
    }

    @After fun stop() {
        Push.shutdown()
        shadowOf(users).setUserUnlocked(true)
    }

    private fun start(options: PushOptions = PushOptions()) = Push.start(app, testConfig, transport, FakePlatform(), options)

    @Test fun `before the first unlock it waits, and goes on as the same device`() {
        start()
        eventually("the device registers") { "PUT device" in transport.calls && File(folder, "state.json").exists() }
        val id = Push.deviceId
        Push.shutdown()

        // The files of the app cannot be read until the person unlocks the phone.
        val away = File(folder.path + ".locked")
        assertTrue(folder.renameTo(away))
        shadowOf(users).setUserUnlocked(false)
        transport.calls.clear()
        start(PushOptions(opensLinks = false))
        Push.User.addTag("a", "1")
        Thread.sleep(500)
        assertEquals(emptyList<String>(), transport.calls.toList())
        assertFalse(folder.exists())

        assertTrue(away.renameTo(folder))
        shadowOf(users).setUserUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        shadowOf(Looper.getMainLooper()).idle()
        eventually("the tag goes up") { "PATCH device/tags" in transport.calls }
        assertEquals(id, Push.deviceId)
        eventually("the options are kept") { !Runtime.keptOpensLinks(app) }
    }

    @Test fun `an erase before the first unlock deletes the pictures once it is unlocked`() {
        val pictures = File(app.cacheDir, "pushroute-inapp").apply { mkdirs() }
        File(pictures, "one").writeText("a picture")
        // The files of the app cannot be reached until then.
        val away = File(pictures.path + ".locked")
        assertTrue(pictures.renameTo(away))
        shadowOf(users).setUserUnlocked(false)
        start()
        Push.eraseData()
        Thread.sleep(300)
        assertTrue(away.renameTo(pictures))
        shadowOf(users).setUserUnlocked(true)
        app.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        shadowOf(Looper.getMainLooper()).idle()
        eventually("they are gone") { pictures.listFiles().isNullOrEmpty() }
    }

    @Test fun `a second start the same day costs no call and no job, and none goes out on the thread of the start`() {
        val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val watched = object : pushroute.core.HttpTransport {
            override fun send(request: pushroute.core.HttpRequest) = transport.send(request).also { threads += Thread.currentThread() }
        }
        fun startAndSettle() {
            Push.start(app, testConfig, watched, FakePlatform())
            assertTrue(kotlinx.coroutines.runBlocking { Push.synced() })
            // Longer than what the first start takes to make its calls.
            Thread.sleep(500)
        }
        transport.answers["GET in-app"] = """{"campaigns":[]}"""
        startAndSettle()
        assertTrue("PUT device" in transport.calls)
        assertFalse(Thread.currentThread() in threads)
        val id = Push.deviceId
        Push.shutdown()

        transport.calls.clear()
        startAndSettle()
        assertEquals(id, Push.deviceId)
        assertEquals(emptyList<String>(), transport.calls.toList())
        val jobs = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
        assertEquals(0, jobs.allPendingJobs.size)
    }

    @Test fun `in another process of the app the log says that it should not start there`() {
        ShadowApplication.setProcessName(app.packageName + ":other")
        try {
            start()
        } finally {
            ShadowApplication.setProcessName(app.packageName)
        }
        assertEquals(1, lines.count { "process" in it })
    }

    @Test fun `in the process of the app it says nothing`() {
        start()
        assertEquals(emptyList<String>(), lines.filter { "process" in it })
    }
}
