package cn.jiaoyijiancha.app;

import java.time.Instant;
import java.util.Calendar;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

final class ScreenerPayoffChecks {
    private static final String STOCK = "sh600036";
    private static final TimeZone CN = TimeZone.getTimeZone("Asia/Shanghai");
    private static final long NOW = Instant.parse("2026-11-30T06:10:22Z").toEpochMilli();

    private static void check(boolean condition, String label) { if (!condition) throw new AssertionError(label); }

    private static JSONArray bars() throws Exception {
        Calendar day = Calendar.getInstance(CN);
        day.setTimeInMillis(Instant.parse("2026-11-27T02:00:00Z").toEpochMilli());
        JSONArray rows = new JSONArray();
        for (int i = 19; i >= 0; i--) {
            String date = PhoneMarket.iso(day.getTimeInMillis()).substring(0, 10);
            rows.put(i, new JSONArray().put(date).put(10).put(10).put(i == 1 ? 12 : 11)
                    .put(i < 10 ? 3 : i == 17 ? 9 : 9.3).put(100));
            do { day.add(Calendar.DATE, -1); } while (!PhoneMarket.session(day));
        }
        return rows;
    }

    private static JSONObject feed(JSONArray rows) throws Exception {
        return new JSONObject().put("code", 0).put("data", new JSONObject().put(STOCK, new JSONObject().put("qfqday", rows)));
    }

    private static JSONObject run(JSONArray rows) throws Exception {
        return ScreenerPayoff.measure(feed(rows), STOCK, 10, 10, NOW, NOW);
    }

    private static void live() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        JSONObject quote = SectorMembers.read("https://push2.eastmoney.com/api/qt/clist/get?pn=1&po=1&np=1&fltt=2&pz=1&fid=f6&fs=i:1.600036&fields=f2,f12,f18,f124", deadline);
        JSONObject q = quote.getJSONObject("data").getJSONArray("diff").getJSONObject(0);
        JSONObject history = SectorMembers.read(ScreenerPayoff.url(STOCK), deadline);
        JSONObject output = ScreenerPayoff.measure(history, STOCK, q.getDouble("f2"), q.getDouble("f18"), q.getLong("f124") * 1000, System.currentTimeMillis());
        System.out.println("Public sample " + STOCK + " at " + PhoneMarket.iso(q.getLong("f124") * 1000) + ": " + output);
    }

    public static void main(String[] args) throws Exception {
        JSONObject exact = run(bars());
        check(exact.getBoolean("qualified") && exact.getDouble("target") == 12 && exact.getDouble("stop") == 9
                && exact.getDouble("reward") == 2 && exact.getDouble("risk") == 1 && exact.getDouble("ratio") == 2,
                "windows and exact gross two-to-one threshold");
        check(exact.getString("from").equals("2026-11-02") && exact.getString("asOf").equals("2026-11-27"), "dated evidence");
        check(exact.getJSONObject("quant").getDouble("bias20Pct") == 0, "a flat close is exactly on its 20-day average");
        JSONArray incomplete = bars().put(new JSONArray().put("2026-11-30").put(15).put(16).put(99).put(0.1).put(150));
        check(run(incomplete).getDouble("ratio") == 2, "ignore all incomplete session highs and lows");
        check(run(incomplete).getJSONObject("quant").getDouble("bias20Pct") == 0, "partial close cannot change the MA20 distance");
        JSONArray inside = bars();
        inside.getJSONArray(1).put(3, 11.999);
        check(run(inside).getBoolean("available") && !run(inside).getBoolean("qualified"), "1.999 never rounds into eligibility");
        JSONObject levels = new JSONObject().put("high20", 12).put("low5", 9);
        JSONObject plan = ScreenerPayoff.fromLevels(levels, 10, 10.8);
        check(plan.getDouble("target") == 10.8 && Math.abs(plan.getDouble("ratio") - 0.8) < 1e-10 && !plan.getBoolean("qualified"),
                "use more conservative target, below-one remains observation");
        check(ScreenerPayoff.fromLevels(levels, 10.5, 15).getDouble("ratio") == 1, "unconfirmed higher plan cannot inflate target");
        for (double price : new double[]{0, 9, 8.8, 12, 12.05}) {
            JSONObject invalid = ScreenerPayoff.fromLevels(levels, price, Double.NaN);
            check(!invalid.getBoolean("available") && !invalid.has("ratio"), "no invented target or risk for " + price);
        }
        JSONObject breakoutLevels = new JSONObject().put("high20", 12).put("high60", 15).put("low5", 11);
        JSONObject breakout60 = ScreenerPayoff.fromLevels(breakoutLevels, 12.2, Double.NaN);
        check(breakout60.getBoolean("qualified") && "60日高点".equals(breakout60.getString("targetSource"))
                && breakout60.getDouble("target") == 15, "verified 60-day resistance unlocks 20-day breakout");
        JSONObject capped = ScreenerPayoff.fromLevels(breakoutLevels, 12.2, 12.8);
        check(capped.getBoolean("available") && !capped.getBoolean("qualified") && capped.getDouble("target") == 12.8
                && "已有计划目标".equals(capped.getString("targetSource")) && Math.abs(capped.getDouble("ratio") - 0.5) < 1e-10,
                "plan between the 20-day and 60-day highs caps the breakout payoff");
        for (double reached : new double[]{12, 12.1, 12.2}) {
            JSONObject passed = ScreenerPayoff.fromLevels(breakoutLevels, 12.2, reached);
            check(!passed.getBoolean("available") && !passed.has("ratio") && passed.getDouble("target") == reached
                    && "已有计划目标".equals(passed.getString("targetSource")), "a reached plan cannot be replaced by the 60-day high");
        }
        check(ScreenerPayoff.fromLevels(breakoutLevels, 12.2, 16).getDouble("target") == 15,
                "a plan above the longer historical target cannot raise it");
        check(!ScreenerPayoff.fromLevels(levels, 10, 9.9).getBoolean("available"), "plan already passed");
        JSONArray shortHistory = bars(); shortHistory.remove(0);
        check(!run(shortHistory).getBoolean("available"), "nineteen completed sessions");
        JSONArray gap = bars(); gap.getJSONArray(0).put(0, "2026-10-30");
        check(!run(gap).getBoolean("available"), "missing old session despite enough count");
        check(!run(gap).has("quant"), "missing session cannot become zero distance");
        JSONArray malformed = bars(); malformed.put(19, "bad");
        check(!run(malformed).getBoolean("available"), "malformed final row is a local evidence gap");
        JSONArray zero = bars(); zero.getJSONArray(0).put(5, 0);
        check(!run(zero).getBoolean("available"), "zero volume day outside latest five");
        JSONArray badRange = bars(); badRange.getJSONArray(2).put(1, 50);
        check(!run(badRange).getBoolean("available"), "invalid OHLC");
        check(!ScreenerPayoff.measure(feed(bars()), STOCK, 10, 9.98, NOW, NOW).getBoolean("available"), "adjusted previous close mismatch");
        check(!ScreenerPayoff.measure(feed(bars()), "sz000001", 10, 10, NOW, NOW).getBoolean("available"), "matching source symbol");
        check(!ScreenerPayoff.measure(feed(bars()), STOCK, 10, 10, NOW - 180000, NOW).getBoolean("available"), "stale entry quote");
        JSONObject wrong = feed(bars());
        JSONObject series = wrong.getJSONObject("data").getJSONObject(STOCK);
        series.put("day", series.remove("qfqday"));
        check(!ScreenerPayoff.measure(wrong, STOCK, 10, 10, NOW, NOW).getBoolean("available"), "unadjusted equity bars not substituted");
        long closed = Instant.parse("2026-11-30T07:05:00Z").toEpochMilli();
        check(!ScreenerPayoff.measure(feed(incomplete), STOCK, 15, 10, closed, closed).getBoolean("available"), "current closing price must match completed bar");
        JSONObject atClose = ScreenerPayoff.measure(feed(incomplete), STOCK, 16, 10, closed, closed);
        check("held".equals(atClose.getString("breakout20")), "strict breakout versus prior twenty complete sessions");
        check(!run(incomplete).has("breakout20"),"unclosed breakout is not a close outcome");
        JSONArray retest = bars().put(new JSONArray().put("2026-11-30").put(10).put(12).put(13).put(9).put(150));
        check("failed".equals(ScreenerPayoff.measure(feed(retest),STOCK,12,10,closed,closed).getString("breakout20")),"close at prior high is a failed hold");
        retest.getJSONArray(20).put(3,12);
        check("none".equals(ScreenerPayoff.measure(feed(retest),STOCK,12,10,closed,closed).getString("breakout20")),"tying old high is not a crossing");
        retest.getJSONArray(0).put(5,0);
        check(!ScreenerPayoff.measure(feed(retest),STOCK,12,10,closed,closed).has("breakout20"),"invalid oldest reference candle");
        JSONArray longRows = new JSONArray();
        Calendar older = Calendar.getInstance(CN);
        older.setTimeInMillis(TrendContext.parse(bars().getJSONArray(0).getString(0),"yyyy-MM-dd"));
        for (int i=43;i>=0;i--) {
            do { older.add(Calendar.DATE,-1); } while (!PhoneMarket.session(older));
            longRows.put(i,new JSONArray().put(PhoneMarket.iso(older.getTimeInMillis()).substring(0,10)).put(10).put(10).put(15).put(9).put(10));
        }
        for (int i=0;i<incomplete.length();i++) longRows.put(incomplete.get(i));
        check(longRows.length()==65 && "held".equals(ScreenerPayoff.measure(feed(longRows),STOCK,16,10,closed,closed).getString("breakout20")),
                "full 65-bar screener response");
        JSONObject counts = new JSONObject().put("verified",0).put("crossed",0).put("held",0);
        for (String flag : new String[]{"","unknown","none","failed","held"}) StockDiscovery.countBreakout(counts,flag);
        check(counts.getInt("verified")==3 && counts.getInt("crossed")==2 && counts.getInt("held")==1,"denominators omit unknown bars");
        check(atClose.getString("asOf").equals("2026-11-30") && atClose.getDouble("target") == 99 && atClose.getDouble("stop") == 0.1,
                "include complete day only after closing-price confirmation");
        JSONObject limit = ScreenerPayoff.measure(feed(incomplete), STOCK, 10, 16, 10, 12, closed, closed);
        double distance = (16.0 / ((19 * 10.0 + 16) / 20) - 1) * 100;
        check(Math.abs(limit.getJSONObject("quant").getDouble("bias20Pct") - distance) < 1e-8,
                "MA20 distance uses the completed close and the unrounded mean, independent of the limit price");
        check(limit.getDouble("entry") == 10 && limit.getDouble("target") == 12, "anchor actual close independently of manual entry and plan");
        check(ScreenerPayoff.url("sh000001").isEmpty() && ScreenerPayoff.url("bj920001").contains("fqt=1"), "adjusted source selection");
        if (args.length > 0 && "--live".equals(args[0])) live();
        System.out.println("Screener gross payoff checks passed.");
    }
}
