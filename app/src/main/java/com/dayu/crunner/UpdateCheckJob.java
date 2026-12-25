package com.dayu.crunner;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

public final class UpdateCheckJob extends JobService {
    static final int JOB_ID = 7319;
    private static final long PERIOD_MS = 24L * 60L * 60L * 1000L;

    @Override public boolean onStartJob(JobParameters params) {
        final Context context = getApplicationContext();
        if (!context.getSharedPreferences("state", MODE_PRIVATE).getBoolean("auto_update", true)) return false;
        final int current = AppUpdater.currentVersionCode(context);
        AppUpdater.check((release, error) -> {
            try {
                if (error == null && release != null && release.code > current) {
                    AppUpdater.notifyUpdateAvailable(context, release);
                } else if (error == null && release != null && release.code <= AppUpdater.currentVersionCode(context)) {
                    AppUpdater.cancelAvailableNotification(context);
                }
            } finally {
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return true;
    }

    static void schedule(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, UpdateCheckJob.class))
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build();
        if (scheduler.getPendingJob(JOB_ID) == null) scheduler.schedule(job);
    }

    static void cancel(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler != null) scheduler.cancel(JOB_ID);
    }
}
