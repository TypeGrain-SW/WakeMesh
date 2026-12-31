package dev.wakemesh.adbkeeper;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

/** Waits for a network, because without one the system refuses wireless debugging and resets the setting. */
public final class KeeperJob extends JobService {
    private static final String TAG = "AdbKeeper";
    private static final String SETTING = "adb_wifi_enabled";
    private static final int JOB_ID = 1;
    private static final long CHECK_MS = 3_000;
    private static final long RETRY_MS = 10_000;

    private final Handler handler = new Handler(Looper.getMainLooper());

    static void schedule(Context context) {
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, KeeperJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(RETRY_MS, JobInfo.BACKOFF_POLICY_LINEAR)
                .setExpedited(true)
                .build();
        context.getSystemService(JobScheduler.class).schedule(job);
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (isOn()) return false;
        try {
            Settings.Global.putInt(getContentResolver(), SETTING, 1);
        } catch (SecurityException e) {
            Log.e(TAG, "WRITE_SECURE_SETTINGS is not granted", e);
            return false;
        }
        handler.postDelayed(() -> {
            Log.i(TAG, "wireless debugging on: " + isOn());
            jobFinished(params, !isOn());
        }, CHECK_MS);
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        handler.removeCallbacksAndMessages(null);
        return true;
    }

    private boolean isOn() {
        return Settings.Global.getInt(getContentResolver(), SETTING, 0) == 1;
    }
}
