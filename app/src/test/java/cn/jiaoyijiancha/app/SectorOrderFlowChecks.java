package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;

public final class SectorOrderFlowChecks {
    private static final String FRI = "2026-11-27,20057853,50983040,-71040896,-41087728,61145581,0.80,2.02,-2.82,-1.63,2.42,1618.72,1.48";
    private static final String MON = "2026-11-30,36777065,-95645216,58868128,58736480,-21959415,1.41,-3.66,2.25,2.25,-0.84,1608.87,-0.61";
    private static final String THU = "2026-11-26,-53020701,73550784,-20530080,8561232,-61581933,-2.99,4.14,-1.16,0.48,-3.47,1595.06,0.64";

    private static long at(String time) { return TrendContext.parse(time, "yyyy-MM-dd HH:mm"); }
    private static JSONObject response(String... lines) throws Exception {
        JSONArray rows = new JSONArray();
        for (String line : lines) rows.put(line);
        return new JSONObject().put("rc", 0).put("data", new JSONObject().put("market", 90).put("code","BK1481")
                .put("name","港口").put("klines",rows));
    }
    private static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }

    public static void main(String[] args) throws Exception {
        JSONObject sector = new JSONObject().put("boardCode","BK1481").put("name","港口").put("membershipSource","东方财富F10三级行业");
        long morning = at("2026-11-30 10:00"), after = at("2026-11-30 15:35");
        JSONObject snap = SectorOrderFlow.measure(sector,response(FRI,MON),morning);
        check(snap.getString("date").equals("2026-11-27") && snap.getDouble("netYuan") == 20057853 && snap.getDouble("netPct")==.8, "intraday prior close");
        check(SectorOrderFlow.measure(sector,response(THU,FRI),at("2026-11-27 11:00")).getDouble("netYuan") == -53020701, "reported outflow");
        check(SectorOrderFlow.measure(sector,response(FRI,MON),at("2026-11-30 15:01")).getString("date").equals("2026-11-27"), "closing auction guard");
        check(SectorOrderFlow.measure(sector,response(FRI,MON),after) == null, "same day needs corroborated close");
        sector.put("boardLast",1608.87).put("boardChangePct",-.61).put("quoteTimeMs",at("2026-11-30 15:00"));
        snap = SectorOrderFlow.measure(sector,response(FRI,MON),after);
        check(snap.getDouble("netYuan") == 36777065 && SectorOrderFlow.summary(snap).contains("+1.41%"), "board close and flow are separate series");
        check(SectorOrderFlow.measure(sector,response(FRI),after) == null, "missing target day");
        check(SectorOrderFlow.measure(sector,response(FRI,FRI),morning) == null, "duplicate date");
        check(SectorOrderFlow.measure(sector,response(FRI.replace("20057853","20000000")),morning) == null,"inconsistent net categories");
        check(SectorOrderFlow.measure(sector,response(FRI.replace(",0.80,",",NaN,")),morning) == null,"invalid ratio");
        check(SectorOrderFlow.measure(sector,response(FRI,MON.replace("1608.87","1610.70")),after) == null,"closing price mismatch");
        check(SectorOrderFlow.measure(sector,response(FRI,MON.replace("2026-11-30","2026-12-01")),morning).getString("date").equals("2026-11-27"), "ignore future observation without dropping verified cash");
        snap = SectorOrderFlow.measure(sector,response("malformed",THU,FRI,MON),after);
        check(snap.getJSONObject("verifiedBoardCloses").length() == 2 && snap.getJSONObject("verifiedBoardCloses").getDouble("2026-11-27") == 1618.72,
                "f62 close is verified against its immediately preceding trading close and f63");
        JSONObject publicCash = SectorOrderFlow.publicCash(snap);
        check(publicCash.length() == 4 && !publicCash.has("verifiedBoardCloses"), "price series excluded from public evidence");
        JSONObject historyOnly = SectorOrderFlow.measure(sector,response(THU,FRI,MON.replace("36777065","777")),after);
        check(historyOnly.getJSONObject("verifiedBoardCloses").length() == 2 && SectorOrderFlow.publicCash(historyOnly) == null,
                "malformed flow does not discard independently verified history");
        JSONObject priorOnly = SectorOrderFlow.measure(sector,response(THU,FRI,MON),morning);
        check(!priorOnly.getJSONObject("verifiedBoardCloses").has("2026-11-30"), "no open session in daily history");
        snap = SectorOrderFlow.measure(sector,response(THU,FRI.replace(",1.48",",2.48"),MON),after);
        check(snap.has("date") && !snap.getJSONObject("verifiedBoardCloses").has("2026-11-27"),
                "one inconsistent older return cannot discard valid current net flow");
        snap = SectorOrderFlow.measure(sector,response(THU,MON),after);
        check(snap.has("date") && !snap.getJSONObject("verifiedBoardCloses").has("2026-11-30"),
                "missing preceding session cannot be bridged");
        JSONObject wrong = response(FRI);
        wrong.getJSONObject("data").put("name","航运");
        check(SectorOrderFlow.measure(sector,wrong,morning) == null,"different sector");
        sector.put("membershipSource","宽口径");
        check(SectorOrderFlow.measure(sector,response(FRI),morning) == null,"unconfirmed industry level");
        System.out.println("Closed sector order-flow identity, period, sign, cross-check and settlement checks passed.");
    }
}
