package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Measures every member of a comparison on the benchmark's own completed peak and trough dates. */
final class ReboundRecovery {
    private static final double EPS = 1e-8;
    private static final long THREE_MINUTES = 180_000L;
    private ReboundRecovery() {}

    static JSONObject missing(String reason) throws JSONException {
        return new JSONObject().put("available", false).put("reason", reason).put("summary", "同轮修复待核：" + reason);
    }

    private static boolean price(double v) {
        return v > 0 && v < 1e8;
    }
    private static double change(double current, double base) {
        return 100 * (current / base - 1);
    }

    // Chronological completed closes preceding the observation day, including when that observation is the official close.
    private static String[] preceding(long observation) {
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(observation);
        String[] dates = new String[21];
        for (int i = dates.length - 1; i >= 0; i--) {
            do {
                day.add(Calendar.DATE, -1);
            } while (!PhoneMarket.session(day));
            dates[i] = PhoneMarket.iso(day.getTimeInMillis()).substring(0, 10);
        }
        return dates;
    }

    private static boolean current(long at, long now) {
        if (at <= 0 || at > now) return false;
        if (PhoneMarket.comparableSnapshot(at, now, THREE_MINUTES) && now - at < THREE_MINUTES) return true;
        String time = PhoneMarket.iso(at);
        return time.substring(0, 10).equals(PhoneMarket.lastCompletedDay(now)) && time.substring(11, 19).equals("15:00:00");
    }

    private static boolean simultaneous(long a, long b, long now) {
        return current(a, now) && current(b, now) && Math.abs(a - b) < THREE_MINUTES
                && PhoneMarket.iso(a).substring(0, 10).equals(PhoneMarket.iso(b).substring(0, 10));
    }

    /**
     * Latest directional swing. A completed 1% recovery starts a new high-water mark for subsequent declines.
     * An observation that extends the latest decline cannot furnish today's unobserved closing trough.
     */
    private static int[] wave(double[] close, double spot) {
        int peak = 0, low = -1, lastPeak = -1, lastLow = -1;
        for (int i = 1; i < close.length; i++) {
            if (low < 0) {
                if (close[i] >= close[peak])
                    peak = i;
                else if (change(close[i], close[peak]) <= -3 + EPS)
                    low = i;
            } else if (close[i] <= close[low]) {
                low = i;
            } else if (change(close[i], close[low]) >= 1 - EPS) {
                lastPeak = peak;
                lastLow = low;
                peak = i;
                low = -1;
            }
        }
        if (low >= 0) {
            lastPeak = peak;
            lastLow = low;
        } else if (change(spot, close[peak]) <= -3 + EPS) {
            // A newer material fall has started today, so an earlier daily event is not its anchor.
            return null;
        }
        if (lastLow < 0 || close.length - 1 - lastLow > 10 || spot <= close[lastLow]) return null;
        return new int[] {lastPeak, lastLow};
    }

    static JSONObject board(String subjectCode, String marketCode, JSONObject subjectCloses, JSONObject marketCloses,
            double subjectNow, long subjectAt, double marketNow, long marketAt, long now) throws JSONException {
        if (marketCloses == null || !price(marketNow) || !price(subjectNow) || !simultaneous(subjectAt, marketAt, now))
            return missing("板块与大盘缺少同一时段的可比报价。");
        String[] dates = preceding(marketAt);
        double[] closes = new double[dates.length];
        for (int i = 0; i < dates.length; i++) {
            closes[i] = marketCloses.optDouble(dates[i]);
            if (!price(closes[i])) return missing("大盘最近21个已收盘交易日不连续。");
        }
        int[] event = wave(closes, marketNow);
        if (event == null) return missing("大盘近期尚无可由已收盘峰谷核实的同轮修复，盘中新低须另待确认。");
        String peak = dates[event[0]], low = dates[event[1]], through = dates[dates.length - 1];
        if (!complete(subjectCloses, dates, peak)) return missing("板块在大盘峰谷以来的收盘行情缺日。");
        return pair(subjectCode, marketCode, marketCode, peak, low, through,
                subjectCloses.getDouble(peak), subjectCloses.getDouble(low), subjectNow, subjectAt,
                leg(closes[event[0]], closes[event[1]], marketNow), marketAt);
    }

    private static boolean complete(JSONObject closes, String[] dates, String from) {
        if (closes == null) return false;
        boolean found = false;
        for (String date : dates) {
            if (date.equals(from)) found = true;
            if (found && !price(closes.optDouble(date))) return false;
        }
        return found;
    }

    /** Compare a stock with its actual industry using the same benchmark dates and the industry's actual observed prices. */
    static JSONObject paired(String subjectCode, JSONObject closes, double current, long at, JSONObject industryPair,
            long now) throws JSONException {
        if (!valid(industryPair)) return missing("同行业的同轮修复尚未核实。");
        long referenceAt = industryPair.getLong("asOfMs");
        if (!price(current) || !simultaneous(at, referenceAt, now)) return missing("个股与行业报价不同步。");
        String peak = industryPair.getString("peakDate"), low = industryPair.getString("troughDate"),
               through = industryPair.getString("priorThrough");
        String[] days = preceding(at);
        if (!days[days.length - 1].equals(through) || !complete(closes, days, peak))
            return missing("个股在同轮峰谷以来缺少连续可比收盘。");
        return pair(subjectCode, industryPair.getString("subjectCode"), industryPair.getString("marketCode"), peak, low,
                through, closes.getDouble(peak), closes.getDouble(low), current, at,
                industryPair.getJSONObject("subject"), referenceAt);
    }

    static JSONObject stock(JSONObject group, JSONObject stock, JSONObject raw, JSONObject adjustedDaily, long now)
            throws JSONException {
        JSONObject industry = group == null ? null : group.optJSONObject("recovery");
        if (stock == null || !valid(industry) || !group.optString("code").equals(industry.optString("subjectCode"))
                || !group.optString("code").equals(stock.optString("sectorCode")))
            return missing("个股对应行业的同轮证据尚未核实。");
        String code = stock.optString("code"), symbol;
        try {
            symbol = PhoneMarket.symbol(code);
        } catch (IOException unsupported) {
            return missing("证券代码待核。");
        }
        long at = TradeTiming.timestamp(stock.optString("asOf"));
        if (!simultaneous(at, industry.getLong("asOfMs"), now)) return missing("个股与行业报价不同步。");
        String[] dates = preceding(at);
        String through = dates[dates.length - 1], peak = industry.getString("peakDate");
        int count = 0;
        for (String date : dates)
            if (date.compareTo(peak) >= 0) count++;
        double previous = stock.optDouble("previousClose");
        JSONObject closes = raw == null ? null : ActivityScreen.continuousCloses(raw, code, through, count);
        if (!matchesPrevious(closes, through, previous)) {
            closes = null;
            if (adjustedDaily != null) {
                TrendContext.History h = symbol.startsWith("bj") ? TrendContext.east(adjustedDaily, "0." + code, "")
                                                                 : TrendContext.tencent(adjustedDaily, symbol, true);
                // Common cache records can strip quote metadata once validated. If present it must identify this share.
                if (h != null && !symbol.startsWith("bj")) {
                    JSONObject series = adjustedDaily.getJSONObject("data").getJSONObject(symbol);
                    JSONObject quotes = series.optJSONObject("qt");
                    if (quotes != null) {
                        JSONArray q = quotes.optJSONArray(symbol);
                        if (q == null || !code.equals(q.optString(2))) h = null;
                    }
                }
                double actual = stock.optDouble("entryPrice");
                if (ScreenerPayoff.levels(h, actual, previous, at, now) != null) {
                    closes = ReboundBoards.closes(h, at);
                }
            }
        }
        if (!matchesPrevious(closes, through, previous))
            return missing("缺少价格口径一致的连续日线，须核对停牌、除权或缺日。");
        return paired(code, closes, stock.optDouble("entryPrice"), at, industry, now);
    }

    private static boolean matchesPrevious(JSONObject closes, String through, double previous) {
        return closes != null && price(previous) && Math.abs(closes.optDouble(through) - previous) <= .005001;
    }

    private static JSONObject leg(double peak, double atLow, double current) throws JSONException {
        if (!(price(peak) && price(atLow) && price(current))) return null;
        double decline = -change(atLow, peak);
        if (decline < 1 - EPS) return null;
        return new JSONObject()
                .put("peak", peak)
                .put("atMarketLow", atLow)
                .put("current", current)
                .put("drawdownPct", decline)
                .put("recoveredPct", 100 * (current - atLow) / (peak - atLow))
                .put("reboundPct", change(current, atLow));
    }

    private static JSONObject pair(String subject, String reference, String market, String peak, String low, String through,
            double start, double anchor, double current, long at, JSONObject second, long otherAt) throws JSONException {
        JSONObject first = leg(start, anchor, current);
        if (first == null) {
            double move = change(anchor, start);
            return missing(String.format(Locale.ROOT, "%s→%s 大盘收盘峰谷期间，%s 同期涨跌 %+.2f%%，回落未达到1%%，回收比例不可比。",
                    peak, low, subject, move)).put("subjectCode", subject).put("referenceCode", reference).put("marketCode", market)
                    .put("peakDate", peak).put("troughDate", low).put("priorThrough", through).put("asOfMs", at)
                    .put("referenceAsOfMs", otherAt).put("subjectPeak", start).put("subjectAtMarketLow", anchor)
                    .put("formationChangePct", move);
        }
        if (second == null) return missing("参照在同轮期间的回收比例不可比。");
        double recovery = first.getDouble("recoveredPct") - second.getDouble("recoveredPct");
        double bounce = first.getDouble("reboundPct") - second.getDouble("reboundPct");
        String summary = String.format(Locale.ROOT,
                "%s→%s 大盘收盘峰谷，收回 %.1f%%（参照 %.1f%%），自低点日反弹 %+.2f%%（参照 %+.2f%%）。", peak, low,
                first.getDouble("recoveredPct"), second.getDouble("recoveredPct"), first.getDouble("reboundPct"),
                second.getDouble("reboundPct"));
        return new JSONObject()
                .put("available", true)
                .put("marketCode", market)
                .put("subjectCode", subject)
                .put("referenceCode", reference)
                .put("peakDate", peak)
                .put("troughDate", low)
                .put("priorThrough", through)
                .put("asOfMs", at)
                .put("referenceAsOfMs", otherAt)
                .put("subject", first)
                .put("reference", second)
                .put("recoveryGapPp", recovery)
                .put("reboundGapPp", bounce)
                .put("summary", summary);
    }

    private static boolean near(double expected, double actual) {
        return Math.abs(expected - actual) < 1e-7 * Math.max(1, Math.abs(expected));
    }

    private static boolean validLeg(JSONObject s) {
        if (s == null) return false;
        double peak = s.optDouble("peak"), low = s.optDouble("atMarketLow"), current = s.optDouble("current");
        return price(peak) && price(low) && price(current) && -change(low, peak) >= 1 - EPS
                && near(-change(low, peak), s.optDouble("drawdownPct"))
                && near(change(current, low), s.optDouble("reboundPct"))
                && near(100 * (current - low) / (peak - low), s.optDouble("recoveredPct"));
    }

    static boolean valid(JSONObject pair) {
        if (pair == null || !pair.optBoolean("available")) return false;
        String market = pair.optString("marketCode"), peak = pair.optString("peakDate"), low = pair.optString("troughDate"),
               through = pair.optString("priorThrough");
        long at = pair.optLong("asOfMs"), refAt = pair.optLong("referenceAsOfMs");
        if (at <= 0 || refAt <= 0 || Math.abs(at - refAt) >= THREE_MINUTES || peak.compareTo(low) >= 0
                || low.compareTo(through) > 0 || !market.matches("[0-9]{6}")
                || !pair.optString("referenceCode").matches("BK[0-9]{4,6}|[0-9]{6}")
                || !pair.optString("subjectCode").matches("BK[0-9]{4,6}|[0-9]{6}")
                || !PhoneMarket.iso(at).substring(0, 10).equals(PhoneMarket.iso(refAt).substring(0, 10)))
            return false;
        String[] dates = preceding(at);
        boolean hasPeak = false, hasLow = false;
        for (int i = 0; i < dates.length; i++) {
            if (dates[i].equals(peak)) hasPeak = true;
            if (i >= 10 && dates[i].equals(low)) hasLow = true;
        }
        JSONObject s = pair.optJSONObject("subject"), r = pair.optJSONObject("reference");
        return dates[20].equals(through) && hasPeak && hasLow && validLeg(s) && validLeg(r)
                && (!market.equals(pair.optString("referenceCode"))
                        || r.optDouble("drawdownPct") >= 3 - EPS && r.optDouble("reboundPct") > 0)
                && near(s.optDouble("reboundPct") - r.optDouble("reboundPct"), pair.optDouble("reboundGapPp"))
                && near(s.optDouble("recoveredPct") - r.optDouble("recoveredPct"), pair.optDouble("recoveryGapPp"));
    }

    private static int grade(JSONObject evidence) {
        if (!valid(evidence)) return -1;
        JSONObject s = evidence.optJSONObject("subject");
        if (s.optDouble("reboundPct") <= EPS) return 0;
        return 1 + (s.optDouble("recoveredPct") >= 50 - EPS ? 1 : 0) + (evidence.optDouble("reboundGapPp") > EPS ? 1 : 0);
    }

    /** Equal tiers intentionally fall through to the original breadth, timing and leadership signals. */
    static int compare(JSONObject a, JSONObject b) {
        return Integer.compare(grade(b), grade(a));
    }
}
