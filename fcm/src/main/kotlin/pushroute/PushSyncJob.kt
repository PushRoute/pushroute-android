package pushroute

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Sends what waits once there is a connection, also after the system ended the app: a tag set, or
 * an erase asked for, on a train is on the server before the app is opened again. The system runs
 * it only while there is something to send and the app is not on the screen, where the SDK tries by
 * itself; with nothing waiting it is not there at all. No library: the JobScheduler of Android.
 */
public class PushSyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        // The system started the process for this: the app's `Application.onCreate` has run.
        Push.startFromManifest(this)
        if (!Push.isInitialized) return false
        scope.launch { jobFinished(params, !run()) }
        return true
    }

    /** The system stopped it, as when the connection went: it comes back later. */
    override fun onStopJob(params: JobParameters): Boolean = true

    internal companion object {
        /** In the manifest of the app, as meta-data: another id, for an app whose own jobs use this one. */
        const val META_JOB_ID = "pushroute.sync_job_id"
        /** "PUSH" in ASCII: far from the small numbers apps and WorkManager give their jobs. */
        const val JOB_ID = 0x50555348
        /** A part of the 10 minutes the system gives a job. */
        const val WAIT = 60_000L
        /** What was asked for a moment ago may still go up by itself. */
        const val DELAY = 30_000L

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** True when it is done: nothing waits that a connection could send. */
        suspend fun run(): Boolean = Push.synced(WAIT) || Push.state.value.pendingChanges == 0

        fun schedule(context: Context) {
            val jobs = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val id = id(context)
            if (jobs.allPendingJobs.any { it.id == id }) return
            val job = JobInfo.Builder(id, ComponentName(context, PushSyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(DELAY)
                .setBackoffCriteria(DELAY, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            try {
                jobs.schedule(job)
            } catch (error: RuntimeException) {
                // Too many jobs in the app, or a service removed from the manifest: the next start sends it.
                PushLog.warn("what waits could not be left to the system: ${error.javaClass.simpleName}")
            }
        }

        fun cancel(context: Context) {
            val jobs = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            jobs.cancel(id(context))
        }

        private fun id(context: Context): Int = try {
            context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData?.getInt(META_JOB_ID, JOB_ID) ?: JOB_ID
        } catch (_: PackageManager.NameNotFoundException) {
            JOB_ID
        }
    }
}
