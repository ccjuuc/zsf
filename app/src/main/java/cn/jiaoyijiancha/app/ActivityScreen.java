package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Daily closes versus that day's reference close, including exchange adjustments on ex-rights dates. */
final class ActivityScreen {
    private static final TimeZone CN = TimeZone.getTimeZone("Asia/Shanghai");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal DISPLAY_TOLERANCE = new BigDecimal("0.0051");
    private static final Pattern DECIMAL = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final String BREAKOUT_METHOD = "https://help.tdx.com.cn/gspt/docs/markdown/tdxgs-1d1olc9o6k8n8/tdxgs-1d1om6jqglcas.html";

    private ActivityScreen() {}

    private static String day(Calendar cal) {
        int month = cal.get(Calendar.MONTH) + 1, day = cal.get(Calendar.DATE);
        return cal.get(Calendar.YEAR) + (month < 10 ? "-0" : "-") + month + (day < 10 ? "-0" : "-") + day;
    }
    private static Calendar calendar(long now) {
        Calendar cal = Calendar.getInstance(CN);
        cal.setTimeInMillis(now);
        return cal;
    }
    private static Calendar monthStart(long now, int months) {
        Calendar cal = calendar(now);
        cal.add(Calendar.MONTH, -months);
        return cal;
    }

    static JSONObject history(String code, long now, long deadline) throws JSONException, InterruptedIOException {
        return history(code, now, deadline, false);
    }

    private static JSONObject history(String code, long now, long deadline, boolean currentOrder) throws JSONException, InterruptedIOException {
        String symbol;
        try { symbol = PhoneMarket.symbol(code == null ? "" : code); } catch (IOException invalid) { return new JSONObject(); }
        Calendar start = monthStart(now, 6);
        start.add(Calendar.DATE, -7);
        String end = PhoneMarket.lastCompletedDay(now).replace("-", "");
        String url = "https://q.stock.sohu.com/hisHq?code=cn_" + code + "&start=" + day(start).replace("-", "")
                + "&end=" + end + "&stat=0&order=A&rt=json";
        // The daily history route also accepts a whole-month window and can cover a gap on the first route.
        Calendar month = monthStart(now, 6);
        month.set(Calendar.DAY_OF_MONTH, 1);
        String alternate = "https://q.stock.sohu.com/hisHq?code=cn_" + code + "&start=" + day(month).replace("-", "")
                + "&end=" + day(calendar(now)).replace("-", "") + "&stat=0&order=A&period=d&rt=json";
        String secid = (symbol.startsWith("sh") ? "1." : "0.") + code;
        String longHistory = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=" + secid
                + "&klt=101&end=" + end + "&lmt=185&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f59,f60,f57&fqt=0";
        // Prefer the existing 185-bar feed for an order so both checks can use one response.
        String[] sources = currentOrder ? new String[]{longHistory, url, alternate} : new String[]{url, alternate, longHistory};
        JSONObject best = new JSONObject();
        int coverage = -1;
        for (String source : sources) {
            if (System.nanoTime() >= deadline) break;
            JSONObject raw = SectorMembers.read(source, deadline);
            JSONObject result = measure(raw, code, now);
            if (!"unknown".equals(result.getString("state"))) return raw;
            int sessions = result.getInt("sessions6");
            if (sessions > coverage) { best = raw; coverage = sessions; }
        }
        return best;
    }

    static JSONObject load(String code, long now) throws JSONException, InterruptedIOException {
        return load(code, now, System.nanoTime() + 5_000_000_000L);
    }

    static JSONObject load(String code, long now, long deadline) throws JSONException, InterruptedIOException {
        return load(code,now,deadline,null);
    }

    static JSONObject load(String code, long now, long deadline, AnchoredVwap.Feed feed) throws JSONException, InterruptedIOException {
        Series series=decode(history(code,now,deadline,true),code);
        if (feed!=null) {
            JSONObject daily=new JSONObject().put("code",code);
            for (Day day : series.days.values()) {
                daily.put(day.date,new JSONObject().put("reference",day.reference).put("low",day.low).put("high",day.high)
                        .put("close",day.close).put("lots",day.volume).put("amount",day.amountYuan));
            }
            feed.daily=daily;
        }
        return orderAssessment(series,code,now);
    }

    static JSONObject unknown(String code, long now) throws JSONException { return measure(null, code, now); }

    private static BigDecimal number(String text) {
        if (text == null || text.length() > 24 || !DECIMAL.matcher(text).matches()) return null;
        return new BigDecimal(text);
    }

    private static final class Day {
        final String date;
        final BigDecimal open, close, high, low, volume, change, reference, amountYuan;
        Day(String date, BigDecimal open, BigDecimal close, BigDecimal high, BigDecimal low,
            BigDecimal volume, BigDecimal change, BigDecimal amountYuan) {
            this.date = date; this.open = open; this.close = close; this.high = high; this.low = low;
            this.volume = volume; this.change = change; this.reference = close.subtract(change); this.amountYuan=amountYuan;
        }
        BigDecimal pct() { return change.multiply(HUNDRED).divide(reference, MathContext.DECIMAL128); }
        boolean exceeds(int threshold) { return change.multiply(HUNDRED).compareTo(reference.multiply(BigDecimal.valueOf(threshold))) > 0; }
        boolean strongerThan(Day other) { return other == null || change.multiply(other.reference).compareTo(other.change.multiply(reference)) > 0; }
    }

    private static final class Series {
        final Map<String,Day> days = new TreeMap<>();
        final String source;
        Series(String source) { this.source = source; }
    }

    private static Series decode(JSONObject raw, String code) {
        boolean sohu = raw != null && raw.optInt("status", -1) == 0 && ("cn_" + code).equals(raw.optString("code"));
        JSONObject data = raw == null || raw.optInt("rc", -1) != 0 ? null : raw.optJSONObject("data");
        boolean east = data != null && code.equals(data.optString("code"))
                && data.optInt("market", -1) == (code.startsWith("6") ? 1 : 0);
        Series out = new Series(sohu ? "搜狐证券历史行情" : east ? "东方财富不复权日K" : "");
        JSONArray rows = sohu ? raw.optJSONArray("hq") : east ? data.optJSONArray("klines") : null;
        if (rows == null || rows.length() > 220) return out;
        Set<String> dates = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = sohu ? rows.optJSONArray(i) : null;
            String[] csv = east ? rows.optString(i).split(",", -1) : null;
            if (sohu && (row == null || row.length() < 8) || east && csv.length != 8 && csv.length != 9) continue;
            String date = sohu ? row.optString(0) : csv[0];
            if (!DATE.matcher(date).matches()) continue;
            if (!dates.add(date)) { out.days.remove(date); continue; }
            BigDecimal open = number(sohu ? row.optString(1) : csv[1]), close = number(sohu ? row.optString(2) : csv[2]);
            BigDecimal high = number(sohu ? row.optString(6) : csv[3]), low = number(sohu ? row.optString(5) : csv[4]);
            BigDecimal vol = number(sohu ? row.optString(7) : csv[5]), change = number(sohu ? row.optString(3) : csv[7]);
            String printed = sohu ? row.optString(4) : csv[6];
            if (sohu && !printed.endsWith("%")) continue;
            BigDecimal displayed = number(sohu ? printed.substring(0, printed.length() - 1) : printed);
            if (open == null || close == null || high == null || low == null || vol == null || change == null || displayed == null
                    || vol.signum() <= 0 || low.signum() <= 0 || low.compareTo(open.min(close)) > 0 || high.compareTo(open.max(close)) < 0) continue;
            BigDecimal amount = number(sohu ? row.optString(8,"") : csv.length==9 ? csv[8] : "");
            if (sohu && amount!=null) amount=amount.movePointRight(4);  // Sohu reports ten-thousand yuan.
            Day bar = new Day(date, open, close, high, low, vol, change, amount);
            if (bar.reference.signum() <= 0 || bar.change.multiply(HUNDRED).subtract(displayed.multiply(bar.reference)).abs()
                    .compareTo(DISPLAY_TOLERANCE.multiply(bar.reference)) > 0) continue;
            out.days.put(date, bar);
        }
        return out;
    }

    private static void max(JSONObject out, String window, Day best) throws JSONException {
        if (best != null) out.put("max" + window + "Pct", best.pct().doubleValue()).put("max" + window + "Date", best.date);
    }

    static JSONObject measure(JSONObject raw, String code, long now) throws JSONException {
        code = code == null ? "" : code;
        return activity(decode(raw, code), code, now);
    }

    static JSONObject orderAssessment(JSONObject raw, String code, long now) throws JSONException {
        code = code == null ? "" : code;
        return orderAssessment(decode(raw,code),code,now);
    }

    private static JSONObject orderAssessment(Series series, String code, long now) throws JSONException {
        JSONObject out = activity(series, code, now);
        out.put("summary",out.getString("summary")+priorAmountSummary(out));
        return out.put("breakout150", breakout(series, out.getString("asOf"), now));
    }

    private static JSONObject activity(Series series, String code, long now) throws JSONException {
        Calendar cursor = monthStart(now, 6);
        String from6 = day(cursor), from2 = day(monthStart(now, 2)), asOf = PhoneMarket.lastCompletedDay(now);
        int expected6 = 0, expected2 = 0, n6 = 0, n2 = 0;
        Day max6 = null, max2 = null;
        for (String date = day(cursor); date.compareTo(asOf) <= 0; cursor.add(Calendar.DATE, 1), date = day(cursor)) {
            if (!PhoneMarket.session(cursor)) continue;
            boolean recent = date.compareTo(from2) >= 0;
            expected6++;
            if (recent) expected2++;
            Day row = series.days.get(date);
            if (row == null) continue;
            n6++;
            if (row.strongerThan(max6)) max6 = row;
            if (recent) { n2++; if (row.strongerThan(max2)) max2 = row; }
        }
        boolean pass = max6 != null && max6.exceeds(8) || max2 != null && max2.exceeds(5);
        boolean full = expected6 > 0 && expected2 > 0 && n6 == expected6 && n2 == expected2;
        String state = pass ? "pass" : full ? "block" : "unknown";
        String summary;
        if (pass) {
            boolean six = max6 != null && max6.exceeds(8);
            Day hit = six ? max6 : max2;
            String value = hit.pct().setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
            summary = hit.date + " 收盘较当日参考昨收上涨 " + value + "%，满足近" + (six ? "6个月单日超过8%" : "2个月单日超过5%") + "。";
        } else if (full) summary = "两段历史均未出现超过相应门槛的单日收盘涨幅，本次暂停买入或加仓。";
        else summary = "最近6个月核实 " + n6 + "/" + expected6 + " 个交易日、最近2个月 " + n2 + "/" + expected2
                    + " 个；现有记录尚未证实达标，本次买入待核实。";
        JSONObject out = new JSONObject().put("code", code).put("state", state).put("from6", from6).put("from2", from2).put("asOf", asOf)
                .put("sessions6", n6).put("sessions2", n2).put("expected6", expected6).put("expected2", expected2).put("summary", summary);
        if (!series.source.isEmpty()) out.put("source", series.source);
        max(out, "6", max6); max(out, "2", max2);
        return out.put("priorAmount",priorAmount(series,code,now));
    }

    static String priorAmountSummary(JSONObject activity) {
        JSONObject observation=activity==null?null:activity.optJSONObject("priorAmount");
        return observation==null ? "" : observation.optString("summary");
    }

    private static JSONObject priorAmount(Series series,String code,long signalAt) throws JSONException {
        Calendar cursor=calendar(signalAt);
        if (!code.matches("[0-9]{6}") || series.days.isEmpty() || !PhoneMarket.session(cursor)) return null;
        String signalDate=day(cursor), last="", recentFrom="", baselineThrough="", first="";
        BigDecimal recent=BigDecimal.ZERO,baseline=BigDecimal.ZERO;
        for (int i=0;i<20;i++) {
            do { cursor.add(Calendar.DATE,-1); } while (!PhoneMarket.session(cursor));
            String date=day(cursor);
            Day row=series.days.get(date);
            if (row==null || row.amountYuan==null || row.amountYuan.signum()<=0) return null;
            if (i<5) recent=recent.add(row.amountYuan); else baseline=baseline.add(row.amountYuan);
            if (i==0) last=date;
            if (i==4) recentFrom=date;
            if (i==5) baselineThrough=date;
            first=date;
        }
        BigDecimal ratio=recent.multiply(BigDecimal.valueOf(3)).divide(baseline,MathContext.DECIMAL128);
        return new JSONObject().put("code",code).put("signalDate",signalDate).put("asOf",last).put("recentFrom",recentFrom)
                .put("baselineFrom",first).put("baselineThrough",baselineThrough)
                .put("recentMeanYuan",recent.divide(BigDecimal.valueOf(5),2,RoundingMode.HALF_UP).doubleValue())
                .put("baselineMeanYuan",baseline.divide(BigDecimal.valueOf(15),2,RoundingMode.HALF_UP).doubleValue())
                .put("ratio",ratio.setScale(6,RoundingMode.HALF_UP).doubleValue())
                .put("summary","截至"+last+"，最近5日平均成交额为再前15日均额的"+ratio.setScale(2,RoundingMode.HALF_UP).toPlainString()+"倍。");
    }

    /** A common price basis for raw OHLC requires each reference close to equal the preceding close. */
    private static Day[] continuousDays(Series series, String asOf, int count) {
        if (series.days.isEmpty()) return null;
        Calendar cursor = calendar(TrendContext.parse(asOf, "yyyy-MM-dd"));
        Day[] rows = new Day[count];
        for (int i = rows.length - 1; i >= 0; i--) {
            rows[i] = series.days.get(day(cursor));
            if (rows[i] == null || (i + 1 < count && rows[i + 1].reference.compareTo(rows[i].close) != 0)) return null;
            do { cursor.add(Calendar.DATE, -1); } while (!PhoneMarket.session(cursor));
        }
        return rows;
    }

    static JSONObject continuousCloses(JSONObject raw, String code, String through, int count) throws JSONException {
        if (raw == null || count < 2 || count > 220 || !DATE.matcher(through).matches()) return null;
        Day[] rows = continuousDays(decode(raw, code), through, count);
        if (rows == null) return null;
        JSONObject closes = new JSONObject();
        for (Day row : rows) closes.put(row.date, row.close.doubleValue());
        return closes;
    }

    /** Raw OHLC and the published ex-rights reference, using the same validated feed as the activity gate. */
    static JSONObject evaluationBars(JSONObject raw, String code, String from, String through) throws JSONException {
        JSONObject bars = new JSONObject();
        for (Day d : decode(raw, code).days.values()) {
            if (d.date.compareTo(from) < 0 || d.date.compareTo(through) > 0) continue;
            bars.put(d.date, new JSONArray().put(d.open.doubleValue()).put(d.close.doubleValue())
                    .put(d.high.doubleValue()).put(d.low.doubleValue()).put(d.reference.doubleValue()));
        }
        return bars;
    }

    private static JSONObject breakout(Series series, String asOf, long now) throws JSONException {
        Calendar clock = calendar(now);
        // These feeds do not timestamp the completed candle. Apply the same settlement buffer as the daily cache.
        if (asOf.equals(day(clock)) && PhoneMarket.minutes(clock) < 930) return null;
        int period = 150;
        Day[] rows = continuousDays(series, asOf, period + 1);
        if (rows == null) return null;
        Day latest = rows[period];
        BigDecimal volume5 = BigDecimal.ZERO;
        for (int i = period - 5; i < period; i++) volume5 = volume5.add(rows[i].volume);
        BigDecimal meanVolume = volume5.divide(BigDecimal.valueOf(5));
        if (latest.volume.compareTo(meanVolume.multiply(BigDecimal.valueOf(2))) <= 0) return null;

        BigDecimal closes = BigDecimal.ZERO, high = rows[0].high, low = rows[0].low;
        for (int i = 0; i < period; i++) {
            Day prior = rows[i];
            // Today's 150-session high excludes the oldest candle of yesterday's 150-session range.
            if (i > 0 && prior.high.compareTo(latest.high) > 0) return null;
            closes = closes.add(prior.close);
            high = high.max(prior.high);
            low = low.min(prior.low);
        }
        BigDecimal scaled = BigDecimal.valueOf(100L * period);
        if (high.multiply(scaled).compareTo(closes.multiply(BigDecimal.valueOf(115))) >= 0
                || low.multiply(scaled).compareTo(closes.multiply(BigDecimal.valueOf(85))) <= 0) return null;
        BigDecimal ratio = latest.volume.divide(meanVolume, MathContext.DECIMAL128);
        return new JSONObject().put("asOf", asOf).put("priorFrom", rows[0].date)
                .put("priorMeanClose", closes.divide(BigDecimal.valueOf(period), MathContext.DECIMAL128).doubleValue())
                .put("priorHigh", high.doubleValue()).put("priorLow", low.doubleValue()).put("high", latest.high.doubleValue())
                .put("volumeRatio", ratio.doubleValue()).put("methodUrl", BREAKOUT_METHOD)
                .put("summary", asOf + " 日内最高价 " + latest.high.stripTrailingZeros().toPlainString()
                        + "，触及150日最高价。此前150日的高低点与同期收盘均价相距均小于15%。当日成交"
                        + latest.volume.stripTrailingZeros().toPlainString() + "手，超过此前五日均量"
                        + meanVolume.stripTrailingZeros().toPlainString() + "手的两倍。");
    }

    // The last daily close must additionally agree with the live quote reference for payoff levels.
    static JSONObject payoff(JSONObject raw, String symbol, double entry, double previous, long quoteMs, long now) throws JSONException {
        Series series = decode(raw, symbol.substring(2));
        Day[] rows = continuousDays(series, PhoneMarket.lastCompletedDay(now), 21);
        if (rows == null) return null;
        JSONArray bars = new JSONArray();
        for (int i = 1; i < rows.length; i++) {
            Day d = rows[i];
            bars.put(new JSONArray().put(d.date).put(d.open.toPlainString()).put(d.close.toPlainString())
                    .put(d.high.toPlainString()).put(d.low.toPlainString()).put(d.volume.toPlainString()));
        }
        if (!(previous > 0) || Double.isInfinite(previous) || rows[20].close.compareTo(BigDecimal.valueOf(previous)) != 0) return null;
        TrendContext.History verified = new TrendContext.History(bars, series.source + "（近20日参考昨收逐日一致）");
        JSONObject levels = ScreenerPayoff.levels(verified, entry, previous, quoteMs, now);
        if (levels == null) return null;
        JSONObject payoff = ScreenerPayoff.fromLevels(levels, entry, Double.NaN);
        payoff.put("code",symbol.substring(2));
        if (!PhoneMarket.iso(now).startsWith(PhoneMarket.lastCompletedDay(now)))
            payoff.put("fiveDayChangePct", (entry / rows[rows.length-5].close.doubleValue() - 1) * 100);
        return payoff;
    }
}
