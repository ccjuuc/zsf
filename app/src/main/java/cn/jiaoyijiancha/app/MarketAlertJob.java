package cn.jiaoyijiancha.app;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONObject;

public final class MarketAlertJob extends JobService {
    private ExecutorService worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Future<?> task;
    private volatile JobParameters running;

    @Override public boolean onStartJob(JobParameters params) {
        HistoricalQuoteCache.INSTANCE.storage(getCacheDir());
        if (!MarketAlertPolicy.duringTrading(System.currentTimeMillis())
                || !MarketAlerts.enabled(this) || !MarketAlerts.permitted(this)) return false;
        if (worker == null) worker = Executors.newSingleThreadExecutor();
        running = params;
        task = worker.submit(() -> {
            JSONObject result = null;
            try {
                result = MarketRadar.load(MonthlyLinkageStore.snapshot(this));
                if (result != null && running == params && !Thread.currentThread().isInterrupted()) {
                    MarketAlerts.remember(this, result);
                }
            } catch (Exception unavailable) {
                // A missing poll leaves the last verified signal in place until the next scheduled check.
            }
            final JSONObject snapshot = result;
            main.post(() -> {
                if (running != params) return;
                try {
                    if (snapshot != null) MarketAlerts.observe(this, snapshot, System.currentTimeMillis());
                } finally {
                    running = null;
                    task = null;
                    jobFinished(params, false);
                }
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        stopRun();
        return false;
    }

    private void stopRun() {
        running = null;
        if (task != null) task.cancel(true);
        task = null;
    }

    @Override public void onDestroy() {
        stopRun();
        if (worker != null) worker.shutdownNow();
        super.onDestroy();
    }
}
