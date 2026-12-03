package cn.jiaoyijiancha.app;

import android.app.job.*;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import java.util.Calendar;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Schedules the first available network window each Shanghai calendar month. */
public final class MonthlyLinkageJob extends JobService {
    private static final int JOB_BASE = 20740;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private JobParameters running;
    private Future<?> task;

    static void ensureScheduled(Context context) { schedule(context, true); }

    private static void schedule(Context context, boolean includeCurrent) {
        long now = System.currentTimeMillis();
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        Calendar first = MonthlyLinkageDownload.firstOfMonth(now);
        try {
            if (includeCurrent && !MonthlyLinkageStore.accountedFor(context, MonthlyLinkageStore.month(now))) {
                enqueue(context, scheduler, first, now);
            }
            first.add(Calendar.MONTH, 1);
            enqueue(context, scheduler, first, now);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException unavailable) {
            // Foreground entry retries registration if the system currently rejects jobs.
        }
    }

    private static void enqueue(Context context, JobScheduler scheduler, Calendar first, long now) {
        String month = MonthlyLinkageStore.month(first.getTimeInMillis());
        int id = JOB_BASE + first.get(Calendar.MONTH) % 2;
        for (JobInfo pending : scheduler.getAllPendingJobs())
            if (pending.getId() == id && month.equals(pending.getExtras().getString("month"))) return;
        PersistableBundle extras = new PersistableBundle();
        extras.putString("month", month);
        JobInfo job = new JobInfo.Builder(id, new ComponentName(context, MonthlyLinkageJob.class))
                .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(Math.max(0, first.getTimeInMillis() - now))
                .setBackoffCriteria(15 * 60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setExtras(extras).build();
        scheduler.schedule(job);
    }

    @Override public boolean onStartJob(JobParameters params) {
        String wanted = MonthlyLinkageStore.month(System.currentTimeMillis());
        if (!wanted.equals(params.getExtras().getString("month"))) {
            main.post(() -> ensureScheduled(this));
            return false;
        }
        schedule(this, false);
        running = params;
        task = worker.submit(() -> {
            boolean retry = false;
            try { MonthlyLinkageStore.refresh(this); }
            catch (Exception unavailable) { retry = true; }
            boolean reschedule = retry && wanted.equals(MonthlyLinkageStore.month(System.currentTimeMillis()));
            main.post(() -> {
                if (running == params) {
                    running = null;
                    task = null;
                    jobFinished(params, reschedule);
                }
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (params == running) stop();
        return MonthlyLinkageStore.month(System.currentTimeMillis()).equals(params.getExtras().getString("month"));
    }

    private void stop() {
        running = null;
        if (task != null) task.cancel(true);
        task = null;
    }

    @Override public void onDestroy() {
        stop();
        worker.shutdownNow();
        super.onDestroy();
    }
}
