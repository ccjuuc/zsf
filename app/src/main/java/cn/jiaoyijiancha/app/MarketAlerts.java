package cn.jiaoyijiancha.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.core.app.NotificationManagerCompat;
import org.json.JSONException;
import org.json.JSONObject;

final class MarketAlerts {
    static final String OPEN_MARKET = "cn.jiaoyijiancha.app.OPEN_MARKET_RADAR";
    static final String CHANNEL = "market_changes";
    private static final int JOB = 20715;
    private static final int NOTICE = 20716;

    private MarketAlerts() {}

    private static SharedPreferences alerts(Context context) {
        return context.getSharedPreferences("market_alerts", Context.MODE_PRIVATE);
    }

    private static SharedPreferences cache(Context context) {
        return context.getSharedPreferences("market_snapshot", Context.MODE_PRIVATE);
    }

    static String cached(Context context) {
        return cache(context).getString("snapshot", "null");
    }

    // A late network response may finish after a newer one. Keep the most recent dated evidence.
    static synchronized void remember(Context context, JSONObject snapshot) {
        long stamp = MarketAlertPolicy.quoteTime(snapshot);
        SharedPreferences cache = cache(context);
        if (stamp <= 0 || "unavailable".equals(snapshot.optString("state")) || stamp < cache.getLong("stamp", 0)) return;
        AnchoredVwap.observe(context, snapshot, System.currentTimeMillis());
        cache.edit().putLong("stamp", stamp).putString("snapshot", snapshot.toString()).apply();
    }

    static boolean needsPermission(Context context) {
        return Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
    }

    static boolean permitted(Context context) {
        if (needsPermission(context) || !NotificationManagerCompat.from(context).areNotificationsEnabled()) return false;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = context.getSystemService(NotificationManager.class).getNotificationChannel(CHANNEL);
            if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
        }
        return true;
    }

    static void createChannel(Context context) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "市场信号变化", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription("交易时段的大盘风险与反弹观察提醒");
            context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    static boolean enabled(Context context) {
        return alerts(context).getBoolean("enabled", false);
    }

    private static boolean scheduled(JobScheduler scheduler) {
        for (JobInfo job : scheduler.getAllPendingJobs()) if (job.getId() == JOB) return true;
        return false;
    }

    static String settings(Context context) {
        JSONObject result = new JSONObject();
        try {
            result.put("enabled", enabled(context)).put("permitted", permitted(context))
                    .put("permissionRequired", needsPermission(context))
                    .put("scheduled", scheduled(context.getSystemService(JobScheduler.class)));
        } catch (JSONException ignored) { }
        return result.toString();
    }

    static boolean setEnabled(Context context, boolean enable) {
        if (enable && !permitted(context)) return false;
        alerts(context).edit().putBoolean("enabled", enable).apply();
        if (reconcile(context) || !enable) return true;
        alerts(context).edit().putBoolean("enabled", false).apply();
        return false;
    }

    static boolean reconcile(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (!enabled(context) || !permitted(context)) {
            if (scheduled(scheduler)) scheduler.cancel(JOB);
            context.getSystemService(NotificationManager.class).cancel(NOTICE);
            return false;
        }
        if (scheduled(scheduler)) return true;
        JobInfo job = new JobInfo.Builder(JOB, new ComponentName(context, MarketAlertJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).setPeriodic(15 * 60_000L).build();
        try { return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS; }
        catch (IllegalArgumentException | IllegalStateException | SecurityException unavailable) { return false; }
    }

    // The job service calls this on its main thread, after checking Android has not stopped this run.
    static void observe(Context context, JSONObject snapshot, long now) {
        if (!enabled(context) || !permitted(context)) return;
        SharedPreferences prefs = alerts(context);
        long stamp = MarketAlertPolicy.quoteTime(snapshot);
        long previousStamp = prefs.getLong("observedAt", 0);
        String next = MarketAlertPolicy.observedState(snapshot, stamp, previousStamp, now);
        if (next.isEmpty()) return;
        String previous = prefs.getString("state", "");
        next = MarketAlertPolicy.notificationState(next, snapshot, previous, stamp, previousStamp);
        if ("watch".equals(next)) {
            context.getSystemService(NotificationManager.class).cancel(NOTICE);
        } else if (MarketAlertPolicy.shouldNotify(next, previous, stamp, previousStamp)) {
            Intent target = new Intent(context, MainActivity.class).setAction(OPEN_MARKET)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent open = PendingIntent.getActivity(context, NOTICE, target,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(context, CHANNEL) : new Notification.Builder(context);
            String title = "risk".equals(next) ? "大盘走弱 · 复核减仓" : "大盘反弹 · 观察候选";
            String detail = MarketAlertPolicy.notificationText(snapshot);
            if (Build.VERSION.SDK_INT >= 26) builder.setTimeoutAfter(Math.max(1, MarketAlertPolicy.expiresAt(snapshot, stamp) - now));
            builder.setSmallIcon(R.drawable.ic_market_alert).setContentTitle(title).setContentText(detail)
                    .setStyle(new Notification.BigTextStyle().bigText(detail)).setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setWhen(stamp).setShowWhen(true).setContentIntent(open).setAutoCancel(true);
            try { context.getSystemService(NotificationManager.class).notify(NOTICE, builder.build()); }
            catch (SecurityException permissionChanged) { return; }
        }
        prefs.edit().putLong("observedAt", stamp).putString("state", next).apply();
    }
}
