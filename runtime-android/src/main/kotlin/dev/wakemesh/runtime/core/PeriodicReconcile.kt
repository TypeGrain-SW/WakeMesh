package dev.wakemesh.runtime.core

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Safety net that does not use AlarmManager: when exact alarms are revoked, the system stops the
 * application and deletes its timers, but the job stays and shows the loss of readiness.
 */
class ReconcileJobService : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val process = coreProcess() ?: return false
        work = process.scope.launch {
            process.core.reconcilePeriodically()
            jobFinished(params, false)
        }
        return true
    }

    /** The step already in the queue is finished anyway; the next period repeats the check. */
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return false
    }

    companion object {
        const val JOB_ID = 1
        const val PERIOD_MS = 3 * 60 * 60_000L

        /** Keeps a pending job, because scheduling it again would restart its period. */
        fun schedule(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            if (jobs.getPendingJob(JOB_ID)?.intervalMillis == PERIOD_MS) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, ReconcileJobService::class.java))
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .build()
            jobs.schedule(job)
        }
    }
}
