package cn.jiaoyijiancha.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import java.util.Calendar;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** One public-data job per market close. Paid model calls are only made from the foreground. */
public final class PickPoolJob extends JobService {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private JobParameters running;
    private Future<?> task;

    static void ensureScheduled(Context c) { schedule(c,System.currentTimeMillis()); }

    private static void schedule(Context c,long now) {
        JobScheduler scheduler = c.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        Calendar target = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        target.setTimeInMillis(now);
        String lastDate = PhoneMarket.lastCompletedDay(now);
        long lastClose = TradeTiming.timestamp(lastDate+"T15:35:00+08:00");
        try {
            if (PickLedger.canRecord(lastDate,now)
                    && !lastDate.equals(c.getSharedPreferences("pick_job",MODE_PRIVATE).getString("done","")))
                enqueue(c,scheduler,lastClose,now);
            target.set(Calendar.HOUR_OF_DAY,15); target.set(Calendar.MINUTE,35);
            target.set(Calendar.SECOND,0); target.set(Calendar.MILLISECOND,0);
            if (target.getTimeInMillis()<=now) target.add(Calendar.DAY_OF_MONTH,1);
            while (!PhoneMarket.session(target)) target.add(Calendar.DAY_OF_MONTH,1);
            enqueue(c,scheduler,target.getTimeInMillis(),now);
        } catch (IllegalStateException | IllegalArgumentException | SecurityException unavailable) {
            // Android can defer registration until the user next opens the app.
        }
    }
    private static void enqueue(Context c, JobScheduler scheduler,long close,long now) {
        int id = 0x20000000 + (int)(close / 86400000L);
        for (JobInfo pending : scheduler.getAllPendingJobs()) if (pending.getId()==id) return;
        PersistableBundle extra = new PersistableBundle();
        extra.putString("date",PhoneMarket.iso(close).substring(0,10));
        scheduler.schedule(new JobInfo.Builder(id,new ComponentName(c,PickPoolJob.class))
                .setExtras(extra).setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(Math.max(0,close-now)).setBackoffCriteria(1800000L,JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
    }
    @Override public boolean onStartJob(JobParameters params) {
        // A deferred job can overlap today's registration. Keep one worker per service.
        if (running!=null) {
            main.post(() -> jobFinished(params,true));
            return true;
        }
        String date = params.getExtras().getString("date","");
        long now = System.currentTimeMillis();
        schedule(this,now+1000);
        HistoricalQuoteCache.INSTANCE.storage(getCacheDir());
        running = params;
        task = worker.submit(() -> {
            boolean ok = true;
            PickLedger ledger = new PickLedger(this);
            try {
                if (PickLedger.canRecord(date,System.currentTimeMillis())) PickPoolStore.refresh(this,ledger,System.currentTimeMillis());
            } catch (Exception unavailable) { ok = false; }
            try { if (!Thread.currentThread().isInterrupted()) ledger.settle(System.currentTimeMillis()); }
            catch (Exception unavailable) { ok = false; }
            try {
                if (!Thread.currentThread().isInterrupted()) ScreenshotOutcomeStore.refresh(DecisionJournal.open(this),System.currentTimeMillis());
            } catch (Exception unavailable) { ok = false; }
            boolean complete = ok;
            main.post(() -> {
                if (running!=params) return;
                running=null; task=null;
                boolean inWindow=PickLedger.canRecord(date,System.currentTimeMillis());
                if (complete && inWindow) getSharedPreferences("pick_job",MODE_PRIVATE).edit().putString("done",date).apply();
                jobFinished(params,!complete && inWindow);
            });
        });
        return true;
    }
    @Override public boolean onStopJob(JobParameters params) {
        if (running==params) {
            running=null;
            if (task!=null) task.cancel(true);
            task=null;
        }
        return PickLedger.canRecord(params.getExtras().getString("date",""),System.currentTimeMillis());
    }
    @Override public void onDestroy() {
        running=null;
        worker.shutdownNow();
        super.onDestroy();
    }
}
