package cn.jiaoyijiancha.app;

import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

public final class StockDiscoveryChecks {
    private static void check(boolean test) { if (!test) throw new AssertionError(); }
    private static JSONObject q(String code,String name,double pb,double ret,double amount) throws Exception {
        JSONObject row=new JSONObject().put("code",code).put("name",name).put("amount",amount*1e8).put("close",10).put("previousClose",9.9)
                .put("turnover",3).put("day",ret).put("five",ret*2);
        if (!Double.isNaN(pb)) row.put("pb",pb);
        return row;
    }
    public static void main(String[] args) throws Exception {
        Map<String,CloseScreen.Group> groups=new LinkedHashMap<>();
        CloseScreen.Group covered=new CloseScreen.Group("BK0001","示例行业");
        covered.quotes.add(q("600001","同行甲",1,3,4));
        covered.quotes.add(q("600002","同行乙",3,2,2));
        covered.quotes.add(q("600003","同行丙",3,-1,8));
        covered.quotes.add(q("600004","同行丁",5,0,1));
        covered.quotes.add(q("600005","同行戊",Double.NaN,1,2));
        covered.quotes.add(q("600006","*ST测试",.01,10,20));
        covered.size=6;covered.day=1;covered.five=2;covered.breadth=66.67;
        groups.put(covered.code,covered);
        CloseScreen.Group sparse=new CloseScreen.Group("BK0002","覆盖不足");
        sparse.quotes.add(q("600010","稀疏",.1,15,40));sparse.size=5;groups.put(sparse.code,sparse);
        Map<String,JSONObject> sample = new LinkedHashMap<>();
        JSONObject out=StockDiscovery.build(groups,new JSONObject().put("day",.5).put("five",1),"2026-11-30",sample);
        JSONArray profiles=out.getJSONArray("profiles");
        check(out.getJSONArray("sectors").length()==1 && profiles.length()==4);
        check("pullback".equals(profiles.getJSONObject(0).getString("id")) && profiles.getJSONObject(0).getInt("matched")==3);
        check("relative".equals(profiles.getJSONObject(1).getString("id")) && profiles.getJSONObject(1).getInt("matched")==2);
        check(profiles.getJSONObject(2).getInt("matched")==1);
        check("600001".equals(profiles.getJSONObject(2).getJSONArray("rows").getJSONObject(0).getString("code")));
        check(profiles.getJSONObject(2).getJSONArray("rows").getJSONObject(0).getInt("rps5") >= 80);
        check(profiles.getJSONObject(3).getInt("matched")==2);
        check("600003".equals(profiles.getJSONObject(3).getJSONArray("rows").getJSONObject(0).getString("code")));
        check(profiles.getJSONObject(3).getJSONArray("rows").getJSONObject(0).getInt("rps5") == 0);
        check(!out.toString().contains("600010") && !out.toString().contains("600006"));
        Map<String,JSONObject> panel = StockDiscovery.breakoutPanel(out,groups);
        check(panel.size()==5 && panel.containsKey("600004") && !panel.containsKey("600006") && !panel.containsKey("600010"));
        check(out.getJSONArray("sectors").getJSONObject(0).getJSONObject("breakouts").getInt("asked")==5);
        check(!StockDiscovery.breakoutWindow("2026-11-30",TrendContext.parse("2026-11-30 15:29","yyyy-MM-dd HH:mm")));
        check(StockDiscovery.breakoutWindow("2026-11-30",TrendContext.parse("2026-11-30 15:30","yyyy-MM-dd HH:mm")));
        JSONObject candidate=sample.get("600001");
        JSONObject levels=new JSONObject().put("high20",12).put("low5",9);
        JSONObject payoff=ScreenerPayoff.fromLevels(levels,10,Double.NaN);
        check("pass".equals(StockDiscovery.priceVerdict(candidate,payoff,"pass").getString("state")));
        check("unknown".equals(StockDiscovery.priceVerdict(candidate,payoff,"unknown").getString("state")));
        check("watch".equals(StockDiscovery.priceVerdict(candidate,payoff,"block").getString("state")));
        check("watch".equals(StockDiscovery.priceVerdict(candidate,ScreenerPayoff.fromLevels(levels,10.5,Double.NaN),"pass").getString("state")));
        check("unknown".equals(StockDiscovery.priceVerdict(candidate,new JSONObject(),"pass").getString("state")));
        check("watch".equals(StockDiscovery.priceVerdict(candidate,new JSONObject().put("feedConfirmed",true),"pass").getString("state")));
        JSONObject wideStop=ScreenerPayoff.fromLevels(new JSONObject().put("high20",16).put("low5",8),10,Double.NaN);
        check("watch".equals(StockDiscovery.priceVerdict(candidate,wideStop,"pass").getString("state")));
        check(!StockDiscovery.priceVerdict(candidate,payoff,"pass").has("bias20Pct"));
        payoff.put("quant", new JSONObject().put("bias5Pct",2).put("profitChipPct",70).put("chipConc90Pct",10)
                .put("bias20Pct",14.9));
        JSONObject passing = StockDiscovery.priceVerdict(candidate,payoff,"pass");
        JSONObject watching = StockDiscovery.priceVerdict(candidate,payoff,"block");
        check("pass".equals(passing.getString("state")) && passing.getDouble("bias20Pct") == 14.9);
        check("watch".equals(watching.getString("state")) && watching.getDouble("bias20Pct") == 14.9);
    }
}
