package cn.jiaoyijiancha.app;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

final class ScreenerVolumeChecks {
    private static final String SH = "sh601228", BJ = "bj920001";
    private static final String[] DAYS = {"20261130", "20261127", "20261126", "20261125", "20261124"};
    private static final long MIDNIGHT = Instant.parse("2026-11-29T16:00:00Z").toEpochMilli();

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static long at(int minute) { return MIDNIGHT + minute * 60000L + 20000; }

    private static JSONObject feed(boolean beijing, int latest, int sessions, boolean gap) throws Exception {
        JSONArray days = new JSONArray(), trends = new JSONArray();
        String symbol = beijing ? BJ : SH;
        for (int d = sessions - 1; d >= 0; d--) {
            String date = DAYS[d].substring(0, 4) + "-" + DAYS[d].substring(4, 6) + "-" + DAYS[d].substring(6);
            JSONArray ticks = new JSONArray();
            int volume = 0;
            for (int m = 570; m <= (d == 0 ? latest : 900); m++) {
                if (m > 690 && m <= 780 || gap && d == 0 && m == latest - 2) continue;
                int v = d == 0 ? 17 : 13;
                volume += v;
                String hhmm = String.format(Locale.ROOT, "%02d:%02d", m / 60, m % 60);
                ticks.put(hhmm.replace(":", "") + " 3.10 " + volume);
                trends.put(date + " " + hhmm + ",3.10," + v);
            }
            days.put(d, new JSONObject().put("date", DAYS[d]).put("data", ticks));
        }
        if (beijing) return new JSONObject().put("rc", 0).put("data",
                new JSONObject().put("market", 0).put("code", symbol.substring(2)).put("trends", trends));
        JSONArray quote = new JSONArray().put("51").put("样本").put(symbol.substring(2));
        return new JSONObject().put("code", 0).put("data", new JSONObject().put(symbol,
                new JSONObject().put("data", days).put("qt", new JSONObject().put(symbol, quote))));
    }

    private static void live() throws Exception {
        JSONObject data = SectorMembers.read(ScreenerVolume.url(SH), System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
        JSONObject series = data.getJSONObject("data").getJSONObject(SH);
        String quote = series.getJSONObject("qt").getJSONArray(SH).getString(30);
        SimpleDateFormat cn = new SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT);
        cn.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        JSONObject result = ScreenerVolume.measure(data, SH, cn.parse(quote).getTime(), System.currentTimeMillis());
        System.out.println("Public feed " + SH + ", quote " + quote + ", live result " + result);
    }

    public static void main(String[] args) throws Exception {
        int minute = 796; // 13:16, bar ending 13:15 has a subsequent minute.
        long now = at(minute);
        JSONObject response = feed(false, minute, 5, false);
        JSONObject row = ScreenerVolume.measure(response, SH, now, now);
        check(row != null && row.getInt("days") == 4, "four prior sessions");
        check(Math.abs(row.getDouble("ratio") - 17.0 / 13) < 1e-12, "use exact ratio before rounding");
        check(row.getString("barEnd").endsWith("13:15:00+08:00") && row.getLong("validUntilMs") == now + 180000,
                "known bar and quote lifetime");
        check(ScreenerVolume.measure(feed(true, minute, 4, false), BJ, now, now).getInt("days") == 3, "Beijing volume and three references");
        check(ScreenerVolume.measure(feed(false, minute, 3, false), SH, now, now) == null, "insufficient historical sessions");
        check(ScreenerVolume.measure(feed(false, minute, 5, true), SH, now, now) == null, "missing minute");
        check(ScreenerVolume.measure(feed(false, minute - 1, 5, false), SH, now, now) == null, "latest row may be partial");
        check(ScreenerVolume.measure(feed(false, minute + 1, 5, false), SH, now, now).getDouble("ratio") == row.getDouble("ratio"), "Tencent forming bar does not enter ratio");
        check(ScreenerVolume.measure(feed(false, minute + 2, 5, false), SH, now, now) == null, "future minute");
        check(ScreenerVolume.measure(response, SH, now - 180000, now) == null, "stale member quote");
        check(ScreenerVolume.measure(response, SH, now + 1000, now) == null, "future member quote");
        check(ScreenerVolume.measure(response, SH, at(574), at(574)) == null, "first incomplete morning bar");
        check(ScreenerVolume.measure(response, SH, at(690), at(715)) == null, "lunch cannot act");
        check(ScreenerVolume.measure(response, SH, at(783), at(783)) == null, "first incomplete afternoon bar");
        check(ScreenerVolume.measure(response, SH, at(899), at(899)) == null, "closing auction");
        check(ScreenerVolume.measure(response, SH, now - 86400000L, now - 86400000L) == null, "weekend");
        check(ScreenerVolume.measure(response, "sz000001", now, now) == null, "symbol mismatch");
        response.getJSONObject("data").getJSONObject(SH).getJSONArray("data").getJSONObject(4).put("date", "20261123");
        check(ScreenerVolume.measure(response, SH, now, now) == null, "old sessions after suspension are not recent reference");
        int beforeLunch = 689;
        JSONObject nearLunch = ScreenerVolume.measure(feed(false, beforeLunch, 5, false), SH, at(beforeLunch), at(beforeLunch));
        check(nearLunch.getLong("validUntilMs") == at(690) - 20000, "expires at morning session end");
        check(ScreenerVolume.url("sh000001").isEmpty() && ScreenerVolume.url("sh601228").contains("day/query")
                && ScreenerVolume.url(BJ).contains("0.920001"), "supported market mapping");
        if (args.length > 0 && "--live".equals(args[0])) live();
        System.out.println("Screener same-time volume checks passed.");
    }
}
