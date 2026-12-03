package cn.jiaoyijiancha.app;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

public final class PriorRallyChecks {
    private static final String DATE = "2026-11-27";
    private static void check(boolean ok, String description) { if (!ok) throw new AssertionError(description); }

    private static JSONArray minutes(boolean stock, int highest) {
        JSONArray rows = new JSONArray();
        for (int m = 570; m <= 900; m++) {
            if (m > 690 && m <= 780) continue;
            double price = stock ? (m >= 900 ? 51.1 : m >= 809 ? 50.75 : 50)
                    : m >= 814 ? 100 + highest : m >= 781 ? Math.min(101, 100 + highest) : 100;
            rows.put(String.format(Locale.ROOT,"%s %02d:%02d,%.2f,25", DATE, m / 60, m % 60, price));
        }
        return rows;
    }

    private static JSONObject east(JSONArray rows) throws Exception {
        return new JSONObject().put("rc",0).put("data", new JSONObject().put("code","000001").put("market",1)
                .put("name","上证指数").put("preClose",100).put("trends", rows));
    }

    private static JSONObject tencent(JSONArray rows) throws Exception {
        JSONArray ticks = new JSONArray();
        for (int i = 0; i < rows.length(); i++) {
            String[] fields = rows.getString(i).split(",");
            ticks.put(fields[0].substring(11).replace(":", "") + " " + fields[1] + " " + (25 * (i + 1)));
        }
        ticks.put("1501 99 100000");
        JSONObject session = new JSONObject().put("date","20261127").put("prec",50).put("data",ticks);
        JSONArray qt = new JSONArray().put(1,"测试股").put(2,"600000").put(4,78);
        JSONObject series = new JSONObject().put("qt",new JSONObject().put("sh600000",qt))
                .put("data",new JSONArray().put(session));
        return new JSONObject().put("code",0).put("data",new JSONObject().put("sh600000",series));
    }

    public static void main(String[] args) throws Exception {
        JSONObject raw = tencent(minutes(true,3));
        PriorRally.Tape stock = TencentMinutes.prior(raw, "sh600000", "1.600000", DATE);
        JSONArray indexRows = minutes(false,3);
        PriorRally.Tape market = PriorRally.east(east(indexRows), "1.000001", DATE);
        JSONObject r = PriorRally.compare(market, stock);
        check(r.getInt("thresholdPct") == 3 && r.getString("firstTime").equals("13:34")
                && r.getDouble("stockAtPct") == 1.5 && r.getDouble("stockClosePct") == 2.2
                && r.getDouble("marketClosePct") == 3 && !r.has("stockThresholdTime")
                && r.getString("marketFirst1Time").equals("13:01") && r.getString("stockFirst1Time").equals("13:29"),
                "highest crossed level, independent per-date baseline and synchronous prices; excludes after-hours");
        for (int grade = 1; grade <= 2; grade++) {
            PriorRally.Tape index = PriorRally.east(east(minutes(false,grade)), "1.000001", DATE);
            JSONObject lower = PriorRally.compare(index, stock);
            check(lower.getInt("thresholdPct") == grade && lower.getString("stockThresholdTime").equals(grade == 1 ? "13:29" : "15:00"),
                    "only highest achieved level is reported");
        }
        check(PriorRally.compare(PriorRally.east(east(minutes(false,0)),"1.000001",DATE), stock) == null, "no +1% event");
        indexRows.put("2026-11-30 09:30,103,1");
        check(PriorRally.east(east(indexRows),"1.000001",DATE) == null, "a latest-day preClose cannot anchor an earlier day");
        check(PriorRally.east(east(minutes(false,3)),"0.000001",DATE) == null, "matching code on wrong exchange");
        check(TencentMinutes.prior(raw,"sh600000","1.600000","2026-11-26") == null, "wrong day");
        JSONObject day = raw.getJSONObject("data").getJSONObject("sh600000").getJSONArray("data").getJSONObject(0);
        day.remove("prec");
        check(TencentMinutes.prior(raw,"sh600000","1.600000",DATE) == null, "unrelated latest qt prev-close cannot supply the daily reference");
        day.put("prec",50).getJSONArray("data").remove(60);
        check(TencentMinutes.prior(raw,"sh600000","1.600000",DATE) == null, "missing minute prevents inference of a first hit");
        JSONArray stopped = minutes(true,3);
        for (int i = 0; i < stopped.length(); i++) stopped.put(i, stopped.getString(i).replace(",25",",0"));
        check(PriorRally.tape(stopped,DATE,"股票","50") == null, "suspended day");
        JSONArray gap = minutes(true,3);
        gap.put(154,gap.getString(154).replace(",25",",0"));
        check(PriorRally.compare(market,PriorRally.tape(gap,DATE,"股票","50")) == null,"no trade in the comparison minute");
        System.out.println("Prior rally comparison checks passed.");
    }
}
