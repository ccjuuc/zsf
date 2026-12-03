package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Gross per-share entry scenario with historical price references, independent of order size. */
final class ScreenerPayoff {
    private static final TimeZone CN = TimeZone.getTimeZone("Asia/Shanghai");
    private static final BigDecimal MIN_RATIO = BigDecimal.valueOf(2);
    private ScreenerPayoff() {}

    static String url(String symbol) {
        return url(symbol, 25);
    }

    static String url(String symbol, int bars) {
        if (symbol == null || symbol.length() != 8) return "";
        try {
            if (!symbol.equals(PhoneMarket.symbol(symbol.substring(2)))) return "";
        } catch (IOException invalid) { return ""; }
        int count = bars == 65 ? 65 : 25;
        if (symbol.startsWith("bj")) return "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=0." + symbol.substring(2)
                + "&klt=101&end=20500101&lmt=" + count + "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56&fqt=1";
        return "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=" + symbol + ",day,,," + count + ",qfq";
    }

    static JSONObject measure(JSONObject response, String symbol, double entry, double previousClose,
                              long quoteMs, long nowMs) throws JSONException {
        return measure(response, symbol, entry, entry, previousClose, Double.NaN, quoteMs, nowMs);
    }

    static JSONObject measure(JSONObject response, String symbol, double entry, double last, double previousClose,
                              double planTarget, long quoteMs, long nowMs) throws JSONException {
        TrendContext.History history = null;
        if (response != null && !url(symbol).isEmpty()) history = symbol.startsWith("bj")
                ? TrendContext.east(response, "0." + symbol.substring(2), "",65) : TrendContext.tencent(response, symbol, true,65);
        JSONObject out = fromLevels(levels(history, last, previousClose, quoteMs, nowMs), entry, planTarget);
        if (history != null) out.put("feedConfirmed", true).put("code",symbol.substring(2));
        return out;
    }

    private static boolean positive(double n) { return n > 0 && !Double.isInfinite(n); }

    private static void previousSession(Calendar day) {
        do { day.add(Calendar.DATE, -1); } while (!PhoneMarket.session(day));
    }

    static JSONObject levels(TrendContext.History h, double last, double previousClose, long quoteMs, long nowMs)
            throws JSONException {
        if (h == null || h.bars.length() < 20 || !positive(last) || !positive(previousClose)
                || !PhoneMarket.comparableSnapshot(quoteMs, nowMs, 180000)) return null;
        String today = PhoneMarket.iso(nowMs).substring(0, 10), expected = PhoneMarket.lastCompletedDay(nowMs);
        boolean closed = today.equals(expected);
        int end = h.bars.length() - 1;
        JSONArray lastRow = h.bars.optJSONArray(end);
        if (lastRow == null) return null;
        String tail = lastRow.optString(0);
        if (!closed && today.equals(tail)) end--; // The partial daily bar must never set a target.
        if (end < 19) return null;
        String prev = "";
        for (int i = 0; i < h.bars.length(); i++) {
            JSONArray row = h.bars.optJSONArray(i);
            String date = row == null ? "" : row.optString(0);
            if (date.compareTo(prev) <= 0 || date.compareTo(today) > 0) return null;
            prev = date;
        }
        Calendar day = Calendar.getInstance(CN);
        day.setTimeInMillis(TrendContext.parse(expected, "yyyy-MM-dd"));
        BigDecimal high20 = null, previousHigh = null, low5 = null, closeSum5 = BigDecimal.ZERO;
        String from = "";
        for (int offset = 0; offset < 20; offset++) {
            JSONArray row = h.bars.optJSONArray(end - offset);
            String date = PhoneMarket.iso(day.getTimeInMillis()).substring(0, 10);
            if (row == null || !date.equals(row.optString(0))) return null;
            BigDecimal open = TrendContext.number(row.optString(1)), close = TrendContext.number(row.optString(2));
            BigDecimal high = TrendContext.number(row.optString(3)), low = TrendContext.number(row.optString(4));
            BigDecimal volume = TrendContext.number(row.optString(5));
            if (open == null || close == null || high == null || low == null || volume == null
                    || volume.signum() <= 0 || low.signum() <= 0 || low.compareTo(open.min(close)) > 0
                    || high.compareTo(open.max(close)) < 0) return null;
            if (offset == (closed ? 1 : 0) && !TrendContext.samePrice(close, BigDecimal.valueOf(previousClose))) return null;
            if (closed && offset == 0 && !TrendContext.samePrice(close, BigDecimal.valueOf(last))) return null;
            high20 = high20 == null ? high : high20.max(high);
            if (offset > 0) previousHigh = previousHigh == null ? high : previousHigh.max(high);
            if (offset < 5) {
                low5 = low5 == null ? low : low5.min(low);
                closeSum5 = closeSum5.add(close);
            }
            from = date;
            previousSession(day);
        }
        BigDecimal high60 = high20;
        for (int idx = Math.max(0, end - 59); idx <= end - 20; idx++) {
            JSONArray row = h.bars.optJSONArray(idx);
            if (row == null) continue;
            BigDecimal open = TrendContext.number(row.optString(1)), close = TrendContext.number(row.optString(2));
            BigDecimal high = TrendContext.number(row.optString(3)), low = TrendContext.number(row.optString(4));
            BigDecimal volume = TrendContext.number(row.optString(5));
            if (open == null || close == null || high == null || low == null || volume == null
                    || volume.signum() <= 0 || low.signum() <= 0 || low.compareTo(open.min(close)) > 0
                    || high.compareTo(open.max(close)) < 0) continue;
            high60 = high60.max(high);
        }
        JSONObject out = new JSONObject().put("high20", high20.doubleValue()).put("low5", low5.doubleValue())
                .put("ma5",closeSum5.divide(BigDecimal.valueOf(5)).stripTrailingZeros().toPlainString())
                .put("from", from).put("asOf", expected).put("source", h.source);
        if (closed && end >= 20 && previousHigh != null) {
            JSONArray older = h.bars.optJSONArray(end-20);
            String priorDate = PhoneMarket.iso(day.getTimeInMillis()).substring(0,10);
            if (older != null && priorDate.equals(older.optString(0))) {
                BigDecimal o = TrendContext.number(older.optString(1)), c = TrendContext.number(older.optString(2));
                BigDecimal hi = TrendContext.number(older.optString(3)), lo = TrendContext.number(older.optString(4));
                BigDecimal vol = TrendContext.number(older.optString(5));
                if (o != null && c != null && hi != null && lo != null && vol != null && vol.signum()>0
                        && lo.signum()>0 && hi.compareTo(o.max(c))>=0 && lo.compareTo(o.min(c))<=0) {
                    BigDecimal resistance = previousHigh.max(hi);
                    boolean crossed = TrendContext.number(lastRow.optString(3)).compareTo(resistance)>0;
                    boolean held = TrendContext.number(lastRow.optString(2)).compareTo(resistance)>0;
                    out.put("breakout20", held ? "held" : crossed ? "failed" : "none");
                }
            }
        }
        if (high60.compareTo(high20) > 0) out.put("high60", high60.doubleValue());
        JSONObject quant = QuantFormulas.evaluate(h.bars, end);
        if (quant != null) out.put("quant", quant);
        return out;
    }

    private static JSONObject unavailable(JSONObject out, String reason) throws JSONException {
        return out.put("available", false).put("qualified", false).put("reason", reason).put("summary", "观察。" + reason);
    }

    static JSONObject fromLevels(JSONObject levels, double entry, double planTarget) throws JSONException {
        JSONObject out = new JSONObject();
        if (levels == null || !positive(levels.optDouble("high20")) || !positive(levels.optDouble("low5"))) {
            return unavailable(out, "连续20日的前复权量价或报价对照不足。");
        }
        out.put("from", levels.optString("from")).put("asOf", levels.optString("asOf")).put("source", levels.optString("source"));
        if (levels.has("ma5")) out.put("ma5",levels.get("ma5"));
        if (levels.has("breakout20")) out.put("breakout20",levels.get("breakout20"));
        if (levels.has("quant")) out.put("quant", levels.getJSONObject("quant"));
        if (!positive(entry)) return unavailable(out, "入场价待确认。");
        BigDecimal e = BigDecimal.valueOf(entry), t = BigDecimal.valueOf(levels.getDouble("high20"));
        BigDecimal s = BigDecimal.valueOf(levels.getDouble("low5"));
        String targetSource = "20日高点";
        if (e.compareTo(t) >= 0 && positive(levels.optDouble("high60"))) {
            BigDecimal h60 = BigDecimal.valueOf(levels.getDouble("high60"));
            if (h60.compareTo(e) > 0) {
                t = h60;
                targetSource = "60日高点";
            }
        }
        boolean planned = positive(planTarget) && BigDecimal.valueOf(planTarget).compareTo(t) < 0;
        if (planned) {
            t = BigDecimal.valueOf(planTarget);
            targetSource = "已有计划目标";
        }
        out.put("entry", entry).put("target", t.doubleValue()).put("stop", s.doubleValue()).put("targetSource", targetSource);
        if (e.compareTo(s) <= 0) return unavailable(out, "入场价已触及或跌破近5日低点，须重新确认失效位。");
        if (e.compareTo(t) >= 0) return unavailable(out, planned ? "入场价已达到或超过已有计划目标，计划内没有剩余上行空间。"
                : "入场价已达到或超过" + targetSource + "，尚无更高目标依据。");
        BigDecimal reward = t.subtract(e), risk = e.subtract(s);
        boolean qualifies = reward.compareTo(risk.multiply(MIN_RATIO)) >= 0;
        double ratio = reward.doubleValue() / risk.doubleValue();
        BigDecimal display = reward.divide(risk, 2, RoundingMode.HALF_UP);
        String ratioText = !qualifies && display.compareTo(MIN_RATIO) == 0 ? "略低于2" : display.toPlainString();
        String summary = String.format(Locale.ROOT, "入场%s元，%s%s元，5日低点%s元。每股潜在收益%s元、风险%s元，盈亏比%s∶1。%s",
                price(e), targetSource, price(t), price(s), price(reward), price(risk), ratioText,
                qualifies ? "达到2∶1复核门槛。" : "低于2∶1，观察。");
        return out.put("available", true).put("qualified", qualifies).put("reward", reward.doubleValue())
                .put("risk", risk.doubleValue()).put("ratio", ratio).put("summary", summary);
    }

    private static String price(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
}
