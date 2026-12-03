package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.StringReader;

public final class TzzbHabitsChecks {
    private static String row(String date,String op,int qty,double price) throws Exception {
        return new JSONObject().put("stockCode","600000").put("stockName","测试").put("entryDate",date)
                .put("opName",op).put("entryCount",qty).put("entryPrice",price).put("entryMoney",qty*price)+"\n";
    }
    private static JSONObject calc(String rows,JSONObject position) throws Exception {
        return TzzbHabits.summarize(new BufferedReader(new StringReader(rows)),position,"20261130");
    }
    public static void main(String[] args) throws Exception {
        JSONObject empty=new JSONObject().put("asOf","20261130").put("complete",true).put("holdings",new JSONArray());
        String buy=row("2026-11-01","买入",100,10), add=row("2026-11-02","买入",100,9),
                sell=row("2026-11-03","卖出",200,8);
        JSONObject result=calc(sell+add+buy,empty), all=result.getJSONObject("all");
        assert all.getInt("rounds")==1 && all.getLong("gross")==-300 && all.getInt("downAddRounds")==1;
        assert all.getLong("meanLoss")==-300 && all.isNull("meanWin");
        JSONObject attributed=result.getJSONArray("attributionRounds").getJSONObject(0);
        assert attributed.getLong("grossCents")==-30000 && attributed.getJSONArray("days").length()==3;
        assert attributed.getJSONArray("days").getJSONArray(0).getDouble(5)==10;
        assert calc(sell+add+buy+row("2026-10-20","卖出",100,7),empty).getInt("excludedFills")==1;
        assert "unavailable".equals(calc(sell+add+buy+row("2026-10-20","入账",100,7),empty).getString("state"));
        assert "unavailable".equals(calc(buy,empty).getString("state"));
        String credited=row("2026-11-01","入账",200,1.6);
        String funding=new JSONObject(row("2026-10-29","转出",200,1.6)).put("entryCost",320).toString()+"\n";
        JSONObject special=calc(funding+credited+sell,empty).getJSONArray("transferCandidates").getJSONObject(0);
        assert calc(funding+credited+sell,empty).getJSONArray("attributionRounds").length()==0;
        assert special.getString("startDate").equals("2026-10-29") && special.getDouble("proceeds")==1600
                && special.getDouble("cost")==320 && special.getDouble("paidCost")==320 && special.isNull("fees");
        assert "unavailable".equals(calc(credited+credited+sell,empty).getString("state"));
        assert "unavailable".equals(calc(credited+buy+sell,empty).getString("state"));
        assert "unavailable".equals(calc(sell+add+buy,new JSONObject()).getString("state"));
        JSONObject past=new JSONObject(empty.toString()).put("asOf","20261129");
        assert "unavailable".equals(calc(sell+add+buy,past).getString("state"));
        assert calc(sell+add+buy,new JSONObject(empty.toString()).put("holdings",new JSONArray()
                .put(new JSONObject().put("stockCode","600000").put("holdQuantity","100")))).optString("state").equals("unavailable");
        System.out.println("Dated ledger position reconciliation and lower-price additions checked.");
    }
}
