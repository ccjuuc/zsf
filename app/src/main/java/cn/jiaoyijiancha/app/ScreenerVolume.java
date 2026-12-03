package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Relative volume of the latest fully published five-minute bar against the same clock slot. */
final class ScreenerVolume {
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static final long MINUTE = 60_000L;
    private ScreenerVolume() {}

    static String url(String symbol) {
        if (symbol == null || symbol.length() != 8) return "";
        try {
            if (!PhoneMarket.symbol(symbol.substring(2)).equals(symbol)) return "";
        } catch (IOException invalid) { return ""; }
        return symbol.startsWith("bj")
                ? "https://push2his.eastmoney.com/api/qt/stock/trends2/get?fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13"
                    + "&fields2=f51,f53,f56&ndays=5&secid=0." + symbol.substring(2)
                : "https://web.ifzq.gtimg.cn/appstock/app/day/query?code=" + symbol;
    }

    // A following minute must be present: the provider may still be updating the final row.
    private static int latestMinute(JSONObject response, String symbol, String date) {
        JSONObject data = response.optJSONObject("data");
        if (data == null) return -1;
        String clock;
        if (symbol.startsWith("bj")) {
            JSONArray ticks = data.optJSONArray("trends");
            if (ticks == null || ticks.length() == 0) return -1;
            String last = ticks.optString(ticks.length() - 1);
            if (last.length() < 17 || !last.startsWith(date + " ") || last.charAt(16) != ',') return -1;
            clock = last.substring(11, 16).replace(":", "");
        } else {
            JSONObject series = data.optJSONObject(symbol);
            JSONArray dates = series == null ? null : series.optJSONArray("data");
            JSONObject today = dates == null ? null : dates.optJSONObject(0);
            if (today == null || !date.replace("-", "").equals(today.optString("date"))) return -1;
            JSONArray ticks = today.optJSONArray("data");
            if (ticks == null || ticks.length() == 0) return -1;
            String last = ticks.optString(ticks.length() - 1).trim();
            if (last.length() < 5 || !Character.isWhitespace(last.charAt(4))) return -1;
            clock = last.substring(0, 4);
        }
        if (!clock.matches("([01][0-9]|2[0-3])[0-5][0-9]")) return -1;
        return Integer.parseInt(clock.substring(0, 2)) * 60 + Integer.parseInt(clock.substring(2));
    }

    private static boolean recentHistory(JSONArray dates, Calendar today) {
        if (dates == null || dates.length() < 3 || dates.length() > 4) return false;
        Calendar day = (Calendar) today.clone();
        Set<String> prior = new HashSet<>();
        while (prior.size() < 4) {
            day.add(Calendar.DATE, -1);
            if (PhoneMarket.session(day)) prior.add(PhoneMarket.iso(day.getTimeInMillis()).substring(0, 10));
        }
        for (int i = 0; i < dates.length(); i++) if (!prior.remove(dates.optString(i))) return false;
        return true;
    }

    static JSONObject measure(JSONObject response, String symbol, long quoteMs, long nowMs) throws JSONException {
        if (response == null || url(symbol).isEmpty() || !PhoneMarket.comparableSnapshot(quoteMs, nowMs, 3 * MINUTE)) return null;
        Calendar now = Calendar.getInstance(SHANGHAI);
        now.setTimeInMillis(nowMs);
        int minute = PhoneMarket.minutes(now);
        PhoneMarket.Phase phase = PhoneMarket.phase(minute);
        if (phase != PhoneMarket.Phase.MORNING && phase != PhoneMarket.Phase.AFTERNOON) return null;
        int end = (minute - 1) / 5 * 5;
        int open = phase == PhoneMarket.Phase.MORNING ? 570 : 780;
        if (end < open + 5) return null;
        long minuteStart = nowMs - now.get(Calendar.SECOND) * 1000L - now.get(Calendar.MILLISECOND);
        long barEndMs = minuteStart - (minute - end) * MINUTE;
        if (quoteMs < barEndMs) return null;
        String date = PhoneMarket.iso(nowMs).substring(0, 10);
        int last = latestMinute(response, symbol, date);
        // Tencent labels the forming row with its minute end (13:19:47 can already show 13:20).
        // Only older, closed rows through 'end' are measured.
        boolean beijing = symbol.startsWith("bj");
        if (last <= end || last > minute + (beijing ? 0 : 1) || minute - last >= 3) return null;
        String secid = (symbol.startsWith("sh") ? "1." : "0.") + symbol.substring(2);
        JSONObject row = beijing ? IntradayVolume.measure(response, secid, "", date, end)
                : TencentMinutes.fromResponse(response, symbol, secid, "", date, end);
        if (!row.optBoolean("available") || !recentHistory(row.optJSONArray("referenceDates"), now)) return null;
        int count = row.getInt("referenceSessions");
        double ratio = count * row.getDouble("slotVolume") / row.getDouble("slotReferenceTotal");
        if (!(ratio >= 0) || Double.isInfinite(ratio)) return null;
        int close = phase == PhoneMarket.Phase.MORNING ? 690 : 897;
        long expiry = Math.min(quoteMs + 3 * MINUTE, minuteStart + (Math.min(end + 6, close) - minute) * MINUTE);
        return new JSONObject().put("ratio", ratio).put("days", count).put("barEnd", PhoneMarket.iso(barEndMs))
                .put("validUntilMs", expiry).put("source", beijing ? "东方财富五日分时" : "腾讯财经五日分时");
    }
}
