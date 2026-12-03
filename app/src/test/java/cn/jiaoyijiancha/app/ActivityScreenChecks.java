package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Calendar;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

final class ActivityScreenChecks {
    private static final String CODE = "601228", SYMBOL = "sh" + CODE;
    private static final long NOW = TradeTiming.timestamp("2026-11-30T10:00:30+08:00");

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static JSONArray row(String day, String reference, String change) {
        BigDecimal base = new BigDecimal(reference), delta = new BigDecimal(change), close = base.add(delta);
        String pct = delta.multiply(BigDecimal.valueOf(100)).divide(base, 2, RoundingMode.HALF_UP).toPlainString() + "%";
        return new JSONArray(Arrays.asList(day, base.toPlainString(), close.toPlainString(), change, pct,
                base.min(close).subtract(new BigDecimal("0.01")).toPlainString(),
                base.max(close).add(new BigDecimal("0.01")).toPlainString(), "5000"));
    }
    private static JSONObject tape(JSONArray rows) throws Exception {
        return new JSONObject().put("status", 0).put("code", "cn_" + CODE).put("hq", rows);
    }
    private static JSONObject read(JSONArray rows) throws Exception { return ActivityScreen.measure(tape(rows), CODE, NOW); }
    private static JSONArray window() throws Exception {
        return window("2026-05-25");
    }
    private static JSONArray window(String start) throws Exception {
        JSONArray rows = new JSONArray();
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        c.setTimeInMillis(TradeTiming.timestamp(start + "T12:00:00+08:00"));
        while (c.getTimeInMillis() < NOW) {
            if (PhoneMarket.session(c)) rows.put(row(PhoneMarket.iso(c.getTimeInMillis()).substring(0,10), "100", "0"));
            c.add(Calendar.DATE, 1);
        }
        return rows;
    }
    private static int idx(JSONArray rows, String day) throws Exception {
        for (int i=0; i<rows.length(); i++) if (day.equals(rows.getJSONArray(i).getString(0))) return i;
        throw new AssertionError(day);
    }

    private static void breakoutChecks() throws Exception {
        JSONArray rows = window("2026-03-01");
        while (rows.length() > 151) rows.remove(0);
        JSONArray oldest = rows.getJSONArray(0), second = rows.getJSONArray(1), latest = rows.getJSONArray(150);
        oldest.put(6, "110"); // The oldest high belongs only to yesterday's 150-session consolidation.
        second.put(6, "105");
        latest.put(6, "105").put(7, "10001");
        JSONObject result = ActivityScreen.orderAssessment(tape(rows), CODE, NOW);
        JSONObject hit = result.getJSONObject("breakout150");
        check(result.getString("state").equals("block") && hit.getString("asOf").equals("2026-11-27")
                && hit.getDouble("priorMeanClose") == 100 && hit.getDouble("priorHigh") == 110
                && hit.getDouble("high") == 105 && hit.getDouble("volumeRatio") == 2.0002,
                "a tie at the rolling high qualifies as an observation without changing the buy gate");
        check(!read(rows).has("breakout150"), "the radar's activity assessment keeps its original scope");
        latest.put(7, "10000");
        check(!ActivityScreen.orderAssessment(tape(rows),CODE,NOW).has("breakout150"), "volume equal to two times is excluded");
        latest.put(7, "10001");
        oldest.put(6, "115");
        check(!ActivityScreen.orderAssessment(tape(rows),CODE,NOW).has("breakout150"), "upper deviation equal to 15% is excluded");
        oldest.put(6, "110").put(5, "85");
        check(!ActivityScreen.orderAssessment(tape(rows),CODE,NOW).has("breakout150"), "lower deviation equal to 15% is excluded");
        oldest.put(5, "99.99"); second.put(6, "106");
        check(!ActivityScreen.orderAssessment(tape(rows),CODE,NOW).has("breakout150"), "must reach the most recent 150-session high");
        second.put(6, "105");
        check(!ActivityScreen.orderAssessment(tape(rows), CODE, TradeTiming.timestamp("2026-11-27T15:05:00+08:00"))
                .has("breakout150"), "a newly closing daily bar without final timestamp is not confirmation");
        JSONArray incomplete = row("2026-11-30", "100", "10").put(7, "60000");
        rows.put(incomplete);
        latest.put(7, "10000");
        check(!ActivityScreen.orderAssessment(tape(rows),CODE,NOW).has("breakout150"), "today's unfinished volume and high cannot trigger");
        latest.put(7, "10001");
        rows.put(50,row(rows.getJSONArray(50).getString(0),"98","0"));
        check(!ActivityScreen.orderAssessment(tape(rows),CODE,NOW).has("breakout150"), "raw ex-right gap cannot create a breakout");
        rows.remove(50);
        check(!ActivityScreen.orderAssessment(tape(rows),CODE,NOW).has("breakout150"), "a suspended or missing trading date leaves the observation absent");
    }

    private static void priorAmountChecks() throws Exception {
        JSONArray daily = window("2026-10-28");
        for(int i=0;i<daily.length();i++) {
            JSONArray row=daily.getJSONArray(i);
            boolean recent=row.getString(0).compareTo("2026-11-23")>=0;
            row.put(8,recent?"2000.00":"1000.00").put(9,"0.45%");
        }
        daily.put(row("2026-11-30","100","0").put(8,"999999.00"));
        JSONObject result=read(daily), observation=result.getJSONObject("priorAmount");
        check(observation.getDouble("ratio")==2 && observation.getDouble("recentMeanYuan")==20_000_000
                        && observation.getDouble("baselineMeanYuan")==10_000_000 && observation.getString("asOf").equals("2026-11-27")
                        && observation.getString("recentFrom").equals("2026-11-23") && observation.getString("baselineThrough").equals("2026-11-20")
                        && observation.getString("baselineFrom").equals("2026-11-02"),"two disjoint prior windows use actual Sohu traded yuan");
        JSONObject afterClose=ActivityScreen.orderAssessment(tape(daily),CODE,TradeTiming.timestamp("2026-11-30T16:30:00+08:00"));
        check(afterClose.getJSONObject("priorAmount").getDouble("ratio")==2 && afterClose.getString("summary").contains("2.00倍"),
                "the signal day's turnover is excluded even after close and the current order gets an explanation");
        check(!ActivityScreen.measure(tape(daily),"000001",NOW).has("priorAmount"),"identity mismatch cannot supply amount history");
        int cut=idx(daily,"2026-11-19");
        daily.getJSONArray(cut).put(8,"0");
        check(!read(daily).has("priorAmount") && ActivityScreen.priorAmountSummary(read(daily)).isEmpty(),"missing or zero consideration never becomes a zero signal");
        daily.remove(cut);
        check(!read(daily).has("priorAmount"),"a suspension cannot be skipped in either window");
    }

    public static void main(String[] args) throws Exception {
        breakoutChecks();
        priorAmountChecks();
        JSONArray rows = window();
        JSONObject coverage = read(rows);
        check("block".equals(coverage.getString("state")) && coverage.getInt("sessions6") == 123
                && coverage.getInt("sessions2") == 38 && coverage.getString("from6").equals("2026-05-30")
                && coverage.getString("from2").equals("2026-09-30") && coverage.getString("asOf").equals("2026-11-27"),
                "calendar months include boundaries but exclude today's unclosed candle");
        rows.put(idx(rows,"2026-09-29"),row("2026-09-29","100","8"));
        rows.put(idx(rows,"2026-09-30"),row("2026-09-30","100","5"));
        rows.put(idx(rows,"2026-05-29"),row("2026-05-29","100","10"));
        rows.put(row("2026-11-30","100","10")); rows.put(row("2026-12-01","100","10"));
        check("block".equals(read(rows).getString("state")), "equality does not pass; prior day, current and future do not count");
        JSONArray small = new JSONArray().put(row("2026-09-30","19.99","1"));
        JSONObject hit = read(small);
        check("pass".equals(hit.getString("state")) && hit.getDouble("max2Pct") > 5
                && "5.00%".equals(small.getJSONArray(0).getString(4)), "calculate before rounding even with partial IPO window");
        check("pass".equals(read(new JSONArray().put(row("2026-06-01","100","8.01"))).getString("state")), "older >8 sufficient");
        check("unknown".equals(read(new JSONArray().put(row("2026-09-29","100","6"))).getString("state")), "older >5 alone insufficient on short history");
        rows = window(); rows.remove(idx(rows,"2026-08-10"));
        check("unknown".equals(read(rows).getString("state")), "missing session or suspension cannot establish a negative history");
        rows = window(); rows.put(row("2026-09-30","100","20"));
        check("unknown".equals(read(rows).getString("state")), "conflicting duplicate date cannot establish a hit or a full window");
        rows = window(); rows.getJSONArray(idx(rows,"2026-11-27")).put(4,"5.02%");
        check("unknown".equals(read(rows).getString("state")), "inconsistent displayed return excluded");
        JSONArray ex = new JSONArray().put(row("2026-11-17","10","0")).put(row("2026-11-18","8.00","0.50"));
        JSONObject exHit = read(ex);
        check("pass".equals(exHit.getString("state")) && exHit.getDouble("max2Pct") == 6.25,
                "explicit ex-right reference rather than previous unadjusted close");
        JSONObject east = new JSONObject().put("rc", 0).put("data",new JSONObject().put("market",1).put("code",CODE)
                .put("klines",new JSONArray().put("2026-11-18,8.00,8.50,8.65,7.95,5000,6.25,0.50")));
        check("pass".equals(ActivityScreen.measure(east,CODE,NOW).getString("state")), "Eastmoney reported return and delta fallback");
        east.getJSONObject("data").put("market",0);
        check("unknown".equals(ActivityScreen.measure(east,CODE,NOW).getString("state")), "wrong exchange invalidates fallback");
        rows = window();
        JSONObject reused = ActivityScreen.payoff(tape(rows),SYMBOL,100,100,NOW,NOW);
        check(reused != null && reused.getBoolean("available") && reused.getDouble("stop") == 99.99, "reuse 21 anchored raw sessions for payoff");
        check(reused.getDouble("ma5")==100,"candidate MA5 uses the five complete daily closes verified with its quote");
        check(Math.abs(ActivityScreen.payoff(tape(rows),SYMBOL,103,100,NOW,NOW).getDouble("fiveDayChangePct")-3)<1e-9,
                "current price compared to close five sessions earlier");
        JSONArray subCent=window();
        subCent.put(idx(subCent,"2026-11-26"),row("2026-11-26","100","0.01"));
        subCent.put(idx(subCent,"2026-11-27"),row("2026-11-27","100.01","-0.01"));
        check("100.002".equals(ActivityScreen.payoff(tape(subCent),SYMBOL,100,100,NOW,NOW).getString("ma5")),
                "anchored five-day mean retains sub-cent precision until the executable tick is calculated");
        rows.put(idx(rows,"2026-11-18"),row("2026-11-18","98","0"));
        check(ActivityScreen.payoff(tape(rows),SYMBOL,100,100,NOW,NOW) == null, "ex-right discontinuity requests separate adjusted history");
        check(ActivityScreen.payoff(tape(window()),SYMBOL,100,99,NOW,NOW) == null, "detached current price reference cannot reuse payoff");
        if (args.length > 0 && "--live".equals(args[0])) for (String code : new String[]{CODE,"601880","600008"})
            System.out.println(ActivityScreen.load(code,System.currentTimeMillis()).toString());
        System.out.println("Activity screen checks passed.");
    }
}
