package cn.jiaoyijiancha.app;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Forward paper comparison. Freeze the names and entry tests before the measurement minute starts. */
final class ScreenshotOutcomes {
    private ScreenshotOutcomes() {}

    private static JSONObject state(String value, String reason) throws JSONException {
        return new JSONObject().put("state",value).put("reason",reason);
    }

    private static boolean positive(double x) { return x > 0 && x < 1e8; }

    static JSONObject freeze(JSONObject meta, JSONObject entry, JSONObject order, long now) throws JSONException {
        if (!meta.optBoolean("screenshotReview") || !"买入".equals(order.optString("side"))) return null;
        String stamp = PhoneMarket.iso(now), day = stamp.substring(0,10);
        long measure = ((now + 59999) / 60000 + 1) * 60000;
        long quote = TradeTiming.timestamp(meta.optString("marketAsOf"));
        boolean live = "盘中快照".equals(meta.optString("marketFreshness"))
                && PhoneMarket.comparableSnapshot(quote,now,180000);
        String endClock = stamp.substring(11,16).compareTo("12:00")<0 ? "11:30:00" : "14:57:00";
        long end = Math.min(quote+180000, TradeTiming.timestamp(day+"T"+endClock+"+08:00"));
        double limit = order.optDouble("price");
        JSONObject original;
        if (!live) original = state("watch","当时无可用的连续竞价行情");
        else if (!"限价".equals(order.optString("type")) || !positive(limit)) original = state("watch","原单限价未核实");
        else if (measure >= end) original = state("watch","有效期内不足一个后续完整分钟");
        else original = state("pending","待当日完整分时").put("min",0).put("max",limit);
        original.put("code",order.optString("code")).put("name",entry.optString("name"))
                .put("quoteAt",quote).put("quotePrice",meta.opt("marketPrice")).put("until",end);
        if (positive(limit)) original.put("orderPrice",limit);
        original.put("quantity",order.opt("quantity")).put("type",order.optString("type"));
        JSONObject intraday=meta.optJSONObject("intradayVolume");
        JSONObject stockVolume=intraday==null ? null : intraday.optJSONObject("stock");
        if (stockVolume!=null) original.put("volumeRatio",stockVolume.opt("slotVolumeRatio")).put("volumeAsOf",stockVolume.opt("asOf"));

        JSONObject pool = meta.optJSONObject("orderAlternatives");
        if (pool!=null && !order.optString("code").equals(pool.optString("targetCode"))) pool=null;
        JSONArray rows = pool == null ? null : pool.optJSONArray("rows");
        JSONObject first = rows == null ? null : rows.optJSONObject(0);
        JSONObject alternative = state("none","当时无首选备选");
        if (first != null && !first.optString("code").equals(order.optString("code"))) {
            double low = first.optDouble("minimum"), high = first.optDouble("maximum");
            long until = Math.min(pool.optLong("validUntilMs"),first.optLong("validUntilMs"));
            long altQuote = TradeTiming.timestamp(first.optString("asOf"));
            boolean eligible = live && entry.has("orderAlternatives") && "live".equals(pool.optString("status")) && first.optBoolean("entryEligible")
                    && positive(low) && positive(high) && low <= high
                    && PhoneMarket.comparableSnapshot(altQuote,now,180000) && measure < until && measure < end;
            alternative = eligible ? state("pending","待当日完整分时").put("min",low).put("max",high)
                    : state("watch","当时仅观察或入场条件已过期");
            alternative.put("code",first.optString("code")).put("name",first.optString("name")).put("sector",first.opt("sector"))
                    .put("quoteAt",altQuote).put("until",until).put("quotePrice",first.opt("entryPrice"))
                    .put("volumeRatio",first.opt("volumeRatio")).put("leaderEvidence",first.opt("leaderEvidence"))
                    .put("entryChecks",first.opt("entryChecks"));
        }
        JSONObject radar=meta.optJSONObject("marketRadar");
        return new JSONObject().put("v",1).put("reboundRuleVersion",radar==null ? null : radar.opt("reboundRuleVersion"))
                .put("day",day).put("frozenAt",stamp).put("sampleMs",measure)
                .put("advisedSkip",DecisionJournal.isAdvisedHold(entry)).put("original",original).put("alternative",alternative);
    }

    static JSONObject sample(JSONObject rule, long sampleMs, PriorRally.Tape tape) throws JSONException {
        String stamp = PhoneMarket.iso(sampleMs), day = stamp.substring(0,10);
        if (tape == null || !day.equals(tape.date)) return state("missing","当日完整分钟成交待补");
        int minute = Integer.parseInt(stamp.substring(11,13))*60+Integer.parseInt(stamp.substring(14,16));
        int slot = minute <= 690 ? minute-570 : minute-660;
        if (slot < 0 || slot >= tape.prices.length || !(minute>570 && minute<=690 || minute>780 && minute<897)
                || sampleMs >= rule.optLong("until")) return state("unverified","采样时点已过有效期");
        if (!tape.traded[slot]) return state("untriggered","固定采样分钟无成交");
        double px = tape.prices[slot].doubleValue(), max = rule.getDouble("max");
        if (px < rule.getDouble("min") || px > max) return state("untriggered","固定分钟成交价在原定区间外");
        if (Math.abs(px-max) < .000001) return state("unverified","触及限价，排队成交待核");
        // A price strictly below an already traded higher price cannot be the daily upper limit.
        // At/below the security's reference close an upward limit is also excluded.
        boolean unlocked = px <= tape.reference.doubleValue();
        for (int i=0;i<slot;i++) if (tape.traded[i] && tape.prices[i].doubleValue() > px) { unlocked = true; break; }
        if (!unlocked) return state("unverified","采样价为截至该刻最高，涨停成交待核");
        return state("priced","固定分钟有区间内成交").put("price",px)
                .put("dayClose",tape.prices[tape.prices.length-1].doubleValue()).put("reference",tape.reference.doubleValue());
    }

    /** Use actual index sessions. During the built-in 2026 calendar reject silent interior gaps. */
    static JSONObject mark(JSONObject price, JSONObject daily, JSONObject index, String day, String through, int horizon)
            throws JSONException {
        List<String> dates = new ArrayList<>();
        for (Iterator<String> it=index.keys(); it.hasNext();) {
            String next=it.next();
            if (next.compareTo(day)>0 && next.compareTo(through)<=0) dates.add(next);
        }
        Collections.sort(dates);
        if (index.optJSONArray(day)==null) return state("missing","入场日指数日线待核");
        Calendar cal=Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        cal.setTimeInMillis(TradeTiming.timestamp(day+"T12:00:00+08:00"));
        for (int i=0;i<horizon;i++) {
            do { cal.add(Calendar.DATE,1); } while (!PhoneMarket.session(cal));
            String expected=PhoneMarket.iso(cal.getTimeInMillis()).substring(0,10);
            if (dates.size()<=i) return expected.compareTo(through)>0 ? state("pending","持有期未到")
                    : state("missing","期间指数交易日待补");
            if (cal.get(Calendar.YEAR)==2026 && !dates.get(i).equals(expected)) return state("missing","指数交易日不连续");
        }
        JSONArray first = daily.optJSONArray(day);
        if (first == null || !near(first.optDouble(1),price.optDouble("dayClose"))
                || !near(first.optDouble(4),price.optDouble("reference"))) return state("missing","分时与日线收盘或昨收不一致");
        double previous=first.getDouble(1);
        for (String next : dates.subList(0,horizon)) {
            JSONArray bar=daily.optJSONArray(next);
            if (bar==null || !positive(bar.optDouble(1)) || !positive(bar.optDouble(4)))
                return state("missing","个股日线待补或停牌");
            if (!near(previous,bar.getDouble(4))) return state("unverified","期间有除权或昨收变更");
            previous=bar.getDouble(1);
        }
        return state("ok","收盘估值").put("through",dates.get(horizon-1)).put("pct",100*(previous/price.getDouble("price")-1));
    }

    private static boolean near(double a,double b) { return positive(a) && positive(b) && Math.abs(a-b)<.00001; }
}
