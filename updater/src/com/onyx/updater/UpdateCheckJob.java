package com.onyx.updater;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Checks GitHub in the background (at boot and every 3 hours). */
public class UpdateCheckJob extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            Updates.backgroundCheck(this);
            jobFinished(params, false);
        }, "onyx-bg-check").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;   // the next periodic run will check again
    }
}
