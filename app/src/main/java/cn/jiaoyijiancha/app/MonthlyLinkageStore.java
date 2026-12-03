package cn.jiaoyijiancha.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import org.json.*;

/** The published monthly snapshot is replaced only after the whole new vintage passes its coverage checks. */
final class MonthlyLinkageStore {
    private static final int LIMIT = 12 * 1024 * 1024;
    private static JSONObject latest;
    private static boolean latestIsAsset;
    private static final Object UPDATE = new Object();

    static String month(long now) { return MonthlyLinkageDownload.date(now).substring(0, 7); }

    private static File current(Context context) { return new File(context.getFilesDir(), "monthly-linkage-v1.json"); }
    private static SharedPreferences prefs(Context context) { return context.getSharedPreferences("monthly-linkage", Context.MODE_PRIVATE); }

    static boolean accountedFor(Context context, String wanted) {
        SharedPreferences prefs = prefs(context);
        return wanted.equals(prefs.getString("month", ""))
                && prefs.getInt("metricVersion", 1) == MonthlyLinkageMath.METRIC_VERSION
                && (prefs.getBoolean("asset", false) || current(context).isFile());
    }

    static boolean currentMetrics(JSONObject data, String wanted) {
        return data != null && wanted.equals(data.optString("month"))
                && data.optInt("metricVersion", 1) == MonthlyLinkageMath.METRIC_VERSION;
    }

    static boolean preferSeed(JSONObject seed, JSONObject disk) {
        if (seed == null) return false;
        if (disk == null) return true;
        int months = seed.optString("month").compareTo(disk.optString("month"));
        return months > 0 || months == 0 && seed.optInt("metricVersion", 1) > disk.optInt("metricVersion", 1);
    }

    static boolean usable(JSONObject data, String limitMonth) {
        if (data == null || data.optInt("schema") != 1 || data.optInt("metricVersion", 1) < 1
                || data.optInt("metricVersion", 1) > MonthlyLinkageMath.METRIC_VERSION) return false;
        String period = data.optString("month"), end = data.optString("asOf"), cutoff = data.optString("cutoff");
        String start = data.optString("start"), membership = data.optString("membershipDate");
        if (!period.matches("[0-9]{4}-(0[1-9]|1[0-2])") || period.compareTo(limitMonth) > 0
                || !membership.startsWith(period + "-") || membership.compareTo(MonthlyLinkageDownload.date(System.currentTimeMillis())) > 0
                || !start.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || !end.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                || !membership.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return false;
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        day.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setLenient(false);
        try {
            if (!MonthlyLinkageMath.monthEndConfirmed(cutoff, end, data.optJSONObject("exchangeDays"))) return false;
            Calendar expected = MonthlyLinkageDownload.firstOfMonth(day.parse(period + "-01").getTime());
            expected.add(Calendar.DAY_OF_MONTH, -1);
            long last = day.parse(end).getTime(), first = day.parse(start).getTime(), lastCalendar = expected.getTimeInMillis();
            day.parse(membership);
            if (!cutoff.equals(MonthlyLinkageDownload.date(lastCalendar)) || last > lastCalendar
                    || last < lastCalendar - 12 * 86400000L || first > last || first < lastCalendar - 110 * 86400000L) return false;
        } catch (ParseException | JSONException invalid) { return false; }
        JSONObject coverage = data.optJSONObject("coverage"), stocks = data.optJSONObject("stocks"), sectors = data.optJSONObject("sectors");
        if (coverage == null || stocks == null || sectors == null) return false;
        int universe = coverage.optInt("universeStocks"), count = coverage.optInt("stocks"), industries = coverage.optInt("sectors");
        return universe >= 3000 && count >= .85 * universe && count == stocks.length() && count <= universe
                && coverage.optInt("lastDayStocks") >= .85 * universe && coverage.optInt("lastDayStocks") <= universe
                && industries >= (data.optInt("metricVersion", 1) >= 2 ? 100 : 30)
                && sectors.length() == coverage.optInt("universeSectors") && sectors.length() >= industries;
    }

    private static JSONObject read(InputStream stream, String wanted) throws IOException, JSONException {
        try (InputStream input = stream) {
            JSONObject data = new JSONObject(MonthlyLinkageDownload.read(input, LIMIT));
            return usable(data, wanted) ? data : null;
        }
    }

    /** Call from a worker. No network here, immutable after publication. */
    static synchronized JSONObject snapshot(Context context) {
        String wanted = month(System.currentTimeMillis());
        if (latest != null && latest.optString("month").compareTo(wanted) <= 0) return latest;
        latest = null;
        latestIsAsset = false;
        try { latest = read(new AtomicFile(current(context)).openRead(), wanted); }
        catch (IOException | JSONException absent) { /* A packaged vintage remains available offline. */ }
        if (!currentMetrics(latest, wanted)) {
            try {
                JSONObject seed = read(context.getAssets().open("linkage/monthly.json"), wanted);
                if (preferSeed(seed, latest)) { latest = seed; latestIsAsset = true; }
            } catch (IOException | JSONException absent) { /* Retry from public data in the scheduled job. */ }
        }
        if (!currentMetrics(latest, wanted) && accountedFor(context, wanted)) {
            prefs(context).edit().remove("month").apply();
            MonthlyLinkageJob.ensureScheduled(context);
        }
        return latest;
    }

    private static void mark(Context context, String period, boolean fromAsset) {
        prefs(context).edit().putString("month", period).putBoolean("asset", fromAsset)
                .putInt("metricVersion", MonthlyLinkageMath.METRIC_VERSION).apply();
    }

    private static synchronized void publish(Context context, JSONObject data, byte[] encoded) throws IOException {
        String wanted = month(System.currentTimeMillis());
        if (!wanted.equals(data.optString("month"))) throw new IOException("月份已切换");
        MonthlyLinkageDownload.checkActive();
        AtomicFile file = new AtomicFile(current(context));
        FileOutputStream out = file.startWrite();
        try {
            out.write(encoded);
            MonthlyLinkageDownload.checkActive();
            file.finishWrite(out);
        } catch (IOException | RuntimeException failed) { file.failWrite(out); throw failed; }
        latest = data;
        latestIsAsset = false;
        mark(context, wanted, false);
    }

    /** Only deletes files with this downloader's specific stage names. */
    private static void discard(File stage) {
        File[] files = stage.listFiles();
        if (files == null) return;
        for (File file : files) if (file.isFile() && file.getName().matches("(universe|bars-[0-9]+)\\.json(\\.tmp)?")) file.delete();
        stage.delete();
    }

    static void refresh(Context context) throws IOException, JSONException {
        synchronized (UPDATE) {
            MonthlyLinkageDownload.checkActive();
            long now = System.currentTimeMillis();
            String wanted = month(now);
            JSONObject previous = snapshot(context);
            if (currentMetrics(previous, wanted)) {
                mark(context, wanted, latestIsAsset);
                return;
            }
            File root = new File(context.getCacheDir(), "monthly-linkage-staging-v1");
            File stage = new File(root, wanted);
            File[] directories = root.listFiles();
            if (directories != null) for (File dir : directories) {
                if (dir.isDirectory() && dir.getName().matches("[0-9]{4}-[0-9]{2}") && !stage.equals(dir)) discard(dir);
            }
            JSONObject result;
            try { result = MonthlyLinkageDownload.acquire(stage, now, MonthlyLinkageDownload::get); }
            catch (JSONException invalidBatch) { discard(stage); throw invalidBatch; }
            if (!currentMetrics(result, wanted) || !usable(result, wanted)) {
                discard(stage);
                throw new IOException("公开数据覆盖不足，保留上次联动数据");
            }
            byte[] encoded = result.toString().getBytes(StandardCharsets.UTF_8);
            if (encoded.length > LIMIT) throw new IOException("联动快照过大");
            publish(context, result, encoded);
            discard(stage);
        }
    }
}
