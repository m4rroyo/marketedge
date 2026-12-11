package com.marketedge.app;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Hourly background run: grades closed paper bets and logs fresh scanner picks. */
public final class PaperJob extends JobService {
    private volatile Thread worker;

    @Override public boolean onStartJob(JobParameters params) {
        worker = new Thread(() -> {
            try {
                PaperRunner.backgroundRun(getApplicationContext());
            } finally {
                jobFinished(params, false);
            }
        }, "paper-job");
        worker.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        Thread running = worker;
        if (running != null) running.interrupt();
        return true;
    }
}
