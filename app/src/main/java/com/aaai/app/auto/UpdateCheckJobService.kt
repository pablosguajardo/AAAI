package com.aaai.app.auto

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Periodic background check for app updates (runs even when AAAI is closed).
 *
 * Needs NO extra permission: JobScheduler only needs the service to be declared with
 * BIND_JOB_SERVICE (a binding guard, not a permission the user grants). The job is NOT persisted
 * across reboots (that would require RECEIVE_BOOT_COMPLETED), so it is re-scheduled every time
 * AAAI is opened, see [schedule].
 *
 * The work is delegated to [AutoUpdateNotifier.checkAndNotify], which only notifies when the
 * set of pending updates changes.
 */
class UpdateCheckJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        Log.d(TAG, "onStartJob")
        running = scope.launch {
            try {
                AutoUpdateNotifier(applicationContext).checkAndNotify(background = true)
            } catch (e: Exception) {
                Log.e(TAG, "Background update check failed: ${e.message}", e)
            } finally {
                jobFinished(params, false)
            }
        }
        return true // work continues on a background coroutine
    }

    override fun onStopJob(params: JobParameters): Boolean {
        Log.d(TAG, "onStopJob (system stopped the job)")
        running?.cancel()
        return false // the periodic schedule already brings it back
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "com.aaai.app-UpdateCheckJob"
        private const val OLD_JOB_ID = 3003                      // previous job (required network), cancelled on schedule()
        private const val OLDEST_JOB_ID = 3002                   // previous 1 h job
        private const val OLDEST_JOB_ID_2 = 3001                 // previous 6 h job
        private const val JOB_ID = 3004
        // 15 min is the minimum period Android allows for periodic jobs. Each run first checks whether
        // Android Auto is connected and ends immediately if not, so it costs almost nothing.
        private const val INTERVAL_MS = 15 * 60 * 1_000L        // every 15 min
        private const val FLEX_MS = 5 * 60 * 1_000L             // minimum flex Android accepts

        /**
         * Schedules the periodic check unless it is already pending (so opening the app does not
         * keep postponing it). Safe to call as often as needed.
         */
        fun schedule(context: Context) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                scheduler.cancel(OLD_JOB_ID)
                scheduler.cancel(OLDEST_JOB_ID)
                scheduler.cancel(OLDEST_JOB_ID_2)
                if (scheduler.getPendingJob(JOB_ID) != null) return
                val info = JobInfo.Builder(JOB_ID, ComponentName(context, UpdateCheckJobService::class.java))
                    // No network constraint on purpose: the run first checks Android Auto and only then uses
                    // the network (falling back to the cache), so a network constraint could only stop it from running.
                    .setPeriodic(INTERVAL_MS, FLEX_MS)
                    .build()
                val result = scheduler.schedule(info)
                Log.d(TAG, "schedule result=${if (result == JobScheduler.RESULT_SUCCESS) "OK" else "FAILED"}")
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule update check: ${e.message}")
            }
        }
    }
}
