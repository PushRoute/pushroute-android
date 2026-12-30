package pushroute

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.os.Bundle
import kotlinx.coroutines.runBlocking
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

/** What waits is left to the system while the app is away, and only then. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncJobTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
    private val transport = RecordingTransport()

    @Before fun clean() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        scheduler.cancelAll()
    }

    @After fun stop() {
        Push.shutdown()
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo!!.metaData = null
    }

    private fun job(): JobInfo? = scheduler.allPendingJobs.firstOrNull()

    private fun started() {
        Push.start(app, testConfig, transport, FakePlatform())
        eventually("the device registers") { "PUT device" in transport.calls && Push.state.value.pendingChanges == 0 }
    }

    @Test fun `with the app away and no connection, the system gets a job that waits for one`() {
        started()
        transport.offline = true
        Push.User.joinGroup("g")
        eventually("a job is there") { job() != null }
        val job = job()!!
        assertEquals(PushSyncJob.JOB_ID, job.id)
        assertEquals(PushSyncJob::class.java.name, job.service.className)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, job.networkType)
        // Nothing to keep across a restart of the phone: it needs no permission for that.
        assertFalse(job.isPersisted)

        // The system runs it once there is a connection; once it has sent everything, it goes.
        transport.offline = false
        assertTrue(runBlocking { PushSyncJob.run() })
        assertTrue("PUT device/groups/g" in transport.calls)
        eventually("the job goes") { job() == null }
    }

    @Test fun `on the screen the SDK tries by itself, and leaves the system alone`() {
        started()
        Push.runtime!!.started = 1
        transport.offline = true
        Push.User.joinGroup("g")
        eventually("it waits") { Push.state.value.pendingChanges > 0 }
        Thread.sleep(200)
        assertEquals(null, job())
    }

    @Test fun `a job left by the last run goes once nothing waits`() {
        scheduler.schedule(JobInfo.Builder(PushSyncJob.JOB_ID, android.content.ComponentName(app, PushSyncJob::class.java)).setMinimumLatency(1).build())
        started()
        eventually("the job goes") { job() == null }
    }

    @Test fun `an app whose own jobs use the id gives another in the manifest`() {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo!!.metaData = Bundle().apply { putInt(PushSyncJob.META_JOB_ID, 77) }
        started()
        transport.offline = true
        Push.User.joinGroup("g")
        eventually("a job is there") { job() != null }
        assertEquals(77, job()!!.id)
    }

    @Test fun `nothing to send is done, even when the server is not reached`() {
        started()
        transport.offline = true
        assertTrue(runBlocking { PushSyncJob.run() })
    }
}
