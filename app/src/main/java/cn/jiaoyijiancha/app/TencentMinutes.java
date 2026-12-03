package cn.jiaoyijiancha.app;

import java.io.InterruptedIOException;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Convert Tencent's per-day cumulative volume to per-minute volume before comparison. */
final class TencentMinutes {
    private static final String ENDPOINT = "https://web.ifzq.gtimg.cn/appstock/app/day/query?code=";
    private static final String SOURCE = "腾讯财经五日分时";
    private static final Pattern SYMBOL = Pattern.compile("(sz|sh)[0-9]{6}");
    private static final Pattern DAY = Pattern.compile("[0-9]{8}");
    private static final Pattern TIME = Pattern.compile("([01][0-9]|2[0-3])[0-5][0-9]");
    private static final Pattern SPACE = Pattern.compile("\\s+");

    private TencentMinutes() {}

    private static boolean matches(String symbol, String secid) {
        return symbol != null && SYMBOL.matcher(symbol).matches()
                && ((symbol.startsWith("sh") ? "1." : "0.") + symbol.substring(2)).equals(secid);
    }

    private static JSONObject missing(String name) throws JSONException {
        return new JSONObject().put("name", name).put("source", SOURCE).put("available", false)
                .put("reason", "腾讯五日分时缺少已核实的同标的、同时段成交量。");
    }

    static JSONObject fetch(String symbol, String secid, long deadlineNanos) throws InterruptedIOException {
        return matches(symbol, secid) ? SectorMembers.read(ENDPOINT + symbol, deadlineNanos) : new JSONObject();
    }

    static PriorRally.Tape prior(JSONObject reply, String symbol, String secid, String date) {
        if (!matches(symbol, secid) || reply.optInt("code", -1) != 0) return null;
        JSONObject data = reply.optJSONObject("data"), series = data == null ? null : data.optJSONObject(symbol);
        JSONObject quotes = series == null ? null : series.optJSONObject("qt");
        JSONArray q = quotes == null ? null : quotes.optJSONArray(symbol);
        JSONArray days = series == null ? null : series.optJSONArray("data");
        if (q == null || !symbol.substring(2).equals(q.optString(2)) || days == null || days.length() > 5) return null;
        String compact = date.replace("-", "");
        PriorRally.Tape out = null;
        for (int i = 0; i < days.length(); i++) {
            JSONObject session = days.optJSONObject(i);
            if (session == null || !compact.equals(session.optString("date"))) continue;
            JSONArray ticks = new JSONArray();
            if (out != null || !append(ticks, date, session.optJSONArray("data"), 900)) return null;
            out = PriorRally.tape(ticks, date, q.optString(1), session.optString("prec"));
            if (out == null) return null;
        }
        return out;
    }

    static JSONObject fromResponse(JSONObject reply, String symbol, String secid, String name, String date, int endMinute)
            throws JSONException {
        if (!matches(symbol, secid) || date == null || reply == null || reply.optInt("code", -1) != 0)
            return missing(name);
        JSONObject data = reply.optJSONObject("data");
        JSONObject series = data == null ? null : data.optJSONObject(symbol);
        JSONObject quotes = series == null ? null : series.optJSONObject("qt");
        JSONArray quote = quotes == null ? null : quotes.optJSONArray(symbol);
        JSONArray days = series == null ? null : series.optJSONArray("data");
        String code = symbol.substring(2);
        if (quote == null || !code.equals(quote.optString(2)) || days == null || days.length() > 5)
            return missing(name);
        SimpleDateFormat dates = new SimpleDateFormat("yyyyMMdd", Locale.ROOT);
        dates.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        dates.setLenient(false);
        String previousDay = "";
        JSONArray ticks = new JSONArray();
        for (int i = days.length() - 1; i >= 0; i--) { // Tencent returns the newest session first.
            JSONObject session = days.optJSONObject(i);
            if (session == null) return missing(name);
            String compactDay = session.optString("date");
            if (!DAY.matcher(compactDay).matches() || compactDay.compareTo(previousDay) <= 0
                    || dates.parse(compactDay, new ParsePosition(0)) == null) return missing(name);
            previousDay = compactDay;
            String day = compactDay.substring(0, 4) + "-" + compactDay.substring(4, 6) + "-" + compactDay.substring(6);
            if (day.compareTo(date) <= 0 && !append(ticks, day, session.optJSONArray("data"), endMinute))
                return missing(name);
        }
        JSONObject normalized = new JSONObject().put("code", code).put("market", symbol.startsWith("sh") ? 1 : 0)
                .put("name", quote.optString(1, name)).put("trends", ticks);
        JSONObject result = IntradayVolume.measure(new JSONObject().put("rc", 0).put("data", normalized),
                secid, name, date, endMinute);
        return result.put("source", SOURCE);
    }

    private static boolean append(JSONArray ticks, String day, JSONArray rows, int end) {
        if (rows == null || rows.length() > 300) return false;
        long lastTotal = 0;
        long lastReported = 0;
        int lastMinute = -1;
        for (int i = 0; i < rows.length(); i++) {
            String[] fields = SPACE.split(rows.optString(i).trim());
            if (fields.length < 3 || !TIME.matcher(fields[0]).matches()) return false;
            String hhmm = fields[0];
            int minute = Integer.parseInt(hhmm.substring(0, 2)) * 60 + Integer.parseInt(hhmm.substring(2));
            if (minute <= lastMinute) return false;
            lastMinute = minute;
            if (minute > end || minute > 900) break;
            if (minute < 570 || minute > 690 && minute < 780) continue;
            long total;
            try { total = Long.parseLong(fields[2]); }
            catch (NumberFormatException invalid) { return false; }
            if (total < lastReported) return false;
            lastReported = total;
            // 13:00 normally repeats 11:30. Any reopening trades accrue to the first 13:01 interval.
            if (minute == 780) continue;
            ticks.put(day + " " + hhmm.substring(0, 2) + ":" + hhmm.substring(2)
                    + "," + fields[1] + "," + (total - lastTotal));
            lastTotal = total;
        }
        return true;
    }
}
