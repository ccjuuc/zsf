package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class TzzbPerformanceChecks {
    private static JSONObject nav(String date, Object value, Object pnl) throws Exception {
        return new JSONObject().put("time",date).put("totalNetValueIndex",value)
                .put("dailyProfitLoss",pnl).put("dailyReturnRate",-0.0001).put("totalReturnRate",0.59);
    }
    private static JSONObject security(String code, Object pnl) throws Exception {
        return new JSONObject().put("stockCode",code).put("stockName",code).put("totalProfit",pnl);
    }
    public static void main(String[] args) throws Exception {
        JSONArray points = new JSONArray().put(nav("20260102",1400,15)).put(nav("20251230",1500,200))
                .put(nav("20251229",1800,1)).put(nav("20260101",900,-120));
        JSONObject pnl = new JSONObject().put("totalProfitLoss","95.0000").put("totalReturnRate","0.0102").put("netValueTrend",points);
        JSONArray rows = new JSONArray().put(security("A","-58")).put(security("B","19.1111"))
                .put(security("C",0)).put(security("D",30)).put(security("E",50));
        JSONObject cleared = new JSONObject().put("list",rows);
        JSONObject s = TzzbPerformance.summarize(pnl,cleared,"20251230","20260102");
        assert s.getDouble("profit")==95 && s.getDouble("returnPct")==1.02;
        assert s.getJSONArray("years").length()==2 && s.getJSONArray("years").getJSONObject(0).getDouble("profit")==-105;
        assert s.getJSONArray("years").getJSONObject(1).getDouble("profit")==200;
        assert s.getJSONObject("lastDay").getDouble("returnPct")==-0.01;
        assert s.getJSONObject("maxDrawdown").getDouble("pct")==50;
        assert s.getJSONObject("maxDrawdown").getString("from").equals("2025-12-29");
        assert s.getJSONObject("maxDrawdown").getString("to").equals("2026-01-01");
        JSONObject c = s.getJSONObject("closed");
        assert c.getInt("winning")==3 && c.getInt("losing")==1 && c.getInt("flat")==1;
        assert c.getDouble("grossWins")==99.11 && c.getDouble("grossLosses")==-58 && c.getDouble("topTwoWinSharePct")==80.72;
        assert c.getJSONArray("best").getJSONObject(0).getString("code").equals("E") && c.getJSONArray("worst").length()==1;

        rows.put(security("F",JSONObject.NULL));
        points.put(nav("20260103",JSONObject.NULL,JSONObject.NULL));
        pnl.put("totalReturnRate",JSONObject.NULL);
        s = TzzbPerformance.summarize(pnl,cleared,"20251230","20260103");
        assert !s.has("returnPct") && !s.has("maxDrawdown");
        assert s.getJSONObject("closed").getInt("skipped")==1 && !s.getJSONObject("closed").has("topTwoWinSharePct");
        assert !s.getJSONArray("years").getJSONObject(0).has("profit") && !s.getJSONObject("lastDay").has("profit");
        s = TzzbPerformance.summarize(null,null,"20251230","20260103");
        assert !s.has("profit") && !s.has("closed") && !s.has("maxDrawdown");
        s = TzzbPerformance.summarize(null,new JSONObject().put("list",new JSONArray()),"20251230","20260103");
        assert !s.getJSONObject("closed").has("grossWins");
        try {
            TzzbPerformance.summarize(null,null,"20250229","20260103");
            throw new AssertionError("impossible date");
        } catch (JSONException expected) { }
        rows.put(security("A",-10));
        try {
            TzzbPerformance.summarize(pnl,cleared,"20251230","20260103");
            throw new AssertionError("duplicate security totals");
        } catch (JSONException expected) { }
        transfers();
        System.out.println("TzzbPerformanceChecks passed");
    }
    private static void transfers() throws Exception {
        JSONObject report = new JSONObject().put("profit",1500).put("returnPct",10).put("from","2025-01-01").put("to","2026-12-31")
                .put("years",new JSONArray().put(new JSONObject().put("year","2026").put("profit",1000)));
        JSONObject cycle = new JSONObject().put("code","800001").put("startDate","2026-02-10").put("firstDate","2026-02-11")
                .put("saleDate","2026-02-20").put("qty",100).put("cost","1500").put("proceeds","2000.01").put("fees",2).put("paidCost",1500);
        JSONObject stock = security("800001","498").put("openDate","2026-02-10").put("closeDate","2026-02-20").put("ocCount",1).put("fee",2);
        JSONArray candidates = new JSONArray().put(cycle);
        JSONObject cleared = new JSONObject().put("list",new JSONArray().put(stock));
        TzzbPerformance.addTransfers(report,cleared,candidates);
        JSONObject separate = report.getJSONObject("transfers");
        assert separate.getDouble("profit")==498 && separate.getDouble("without")==1002 && report.getDouble("returnPct")==10;
        assert separate.getJSONArray("byYear").getJSONObject(0).getDouble("without")==502 && !separate.has("returnPct");
        stock.put("ocCount",2);
        TzzbPerformance.addTransfers(report,cleared,candidates);
        assert !report.has("transfers");
        stock.put("ocCount",1);
        cycle.put("proceeds",2000.02);
        TzzbPerformance.addTransfers(report,cleared,candidates);
        assert !report.has("transfers");
        cycle.put("proceeds",2000);
        stock.put("fee",JSONObject.NULL);
        TzzbPerformance.addTransfers(report,cleared,candidates);
        assert !report.has("transfers");
        stock.put("fee",2).put("openDate","2025-12-31");
        TzzbPerformance.addTransfers(report,cleared,candidates);
        assert !report.has("transfers");
        cycle.put("startDate","2025-12-31").put("fees",JSONObject.NULL);
        TzzbPerformance.addTransfers(report,cleared,candidates);
        assert report.getJSONObject("transfers").getJSONArray("byYear").length()==0;
        assert report.getJSONObject("transfers").getDouble("without")==1002;
        candidates.put(cycle);
        TzzbPerformance.addTransfers(report,cleared,candidates);
        assert !report.has("transfers");
    }
}
