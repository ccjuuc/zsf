package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;

final class SectorLinkageChecks {
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }

    private static JSONObject history(String code, JSONArray lines) throws Exception {
        return new JSONObject().put("rc", 0).put("data", new JSONObject().put("code", code).put("klines", lines));
    }

    private static JSONObject sample(String code, String name, double pct, long stamp) throws Exception {
        return new JSONObject().put("f12", code).put("f14", name).put("f3", pct).put("f6", 1000).put("f124", stamp / 1000);
    }

    public static void main(String[] args) throws Exception {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        c.clear(); c.set(2026, Calendar.AUGUST, 3, 10, 30);
        String board = "BK0001", peer = "BK0002";
        JSONArray own = new JSONArray(), inverse = new JSONArray(), flat = new JSONArray();
        double x = 1000, y = 1200;
        for (int i = 0; i < 23; ) {
            if (c.get(Calendar.DAY_OF_WEEK) != Calendar.SATURDAY && c.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY) {
                String day = PhoneMarket.iso(c.getTimeInMillis()).substring(0,10);
                double pct = i % 3 - 1;
                x *= 1 + pct / 100; y *= 1 - pct / 100;
                own.put(day + ",1000," + x + ",1001,999,500,0,0," + pct);
                inverse.put(day + ",1000," + y + ",1001,999,500,0,0," + -pct);
                flat.put(day + ",1000,1000,1000,1000,500,0,0,0");
                i++;
            }
            if (i < 23) c.add(Calendar.DATE, 1);
        }
        long now = c.getTimeInMillis();
        JSONObject industry = new JSONObject().put("boardCode",board).put("name","通信").put("boardChangePct",1.5)
                .put("quoteTimeMs",now).put("breadth",new JSONObject().put("up",5).put("down",2).put("flat",1));
        JSONObject stock = new JSONObject().put("changePct",1.1).put("asOf",PhoneMarket.iso(now-60000));
        JSONArray choices = new JSONArray().put(sample(board,"通信",1.5,now)).put(sample("BK0003","通信设备",2,now))
                .put(sample(peer,"电子",2,now)).put(sample(peer,"电子",3,now));
        JSONArray peers = SectorLinkage.select(choices, industry, now);
        check(peers.length()==1 && peers.getJSONObject(0).getString("f12").equals(peer), "skip target, overlapping names and duplicates");
        Map<String,JSONObject> histories = new HashMap<>();
        histories.put(board,history(board,own)); histories.put(peer,history(peer,inverse));
        JSONObject r = SectorLinkage.measure(industry,stock,peers,histories,now);
        JSONObject p = r.getJSONArray("partners").getJSONObject(0);
        check(r.getDouble("stockBoardSpreadPp")==-0.4 && r.has("breadth"), "synchronized spread and breadth");
        check(p.getString("currentDirection").equals("同涨") && p.getDouble("correlation20")==-1, "today direction differs from historical linkage");
        check(!p.getString("to").equals(PhoneMarket.iso(now).substring(0,10)), "exclude incomplete session");
        stock.put("asOf",PhoneMarket.iso(now+1000));
        check(!SectorLinkage.measure(industry,stock,peers,histories,now).has("stockBoardSpreadPp"), "future quote rejected");
        peers.getJSONObject(0).put("f124",(now-600000)/1000);
        JSONObject old = SectorLinkage.measure(industry,stock,peers,histories,now).getJSONArray("partners").getJSONObject(0);
        check(!old.has("currentDirection") && old.has("correlation20"), "stale snapshot independent from historical evidence");
        histories.put(peer,history(peer,flat));
        check(!SectorLinkage.measure(industry,stock,peers,histories,now).getJSONArray("partners").getJSONObject(0).has("correlation20"), "constant series");
        inverse.put(7,inverse.getString(6));
        histories.put(peer,history(peer,inverse));
        check(!SectorLinkage.measure(industry,stock,peers,histories,now).getJSONArray("partners").getJSONObject(0).has("correlation20"), "duplicate dates");
        check(!SectorLinkage.measure(industry,stock,peers,histories,now+20L*86400000).getBoolean("available"), "stale historical windows");
        c.set(Calendar.HOUR_OF_DAY, 15);
        c.set(Calendar.MINUTE, 0);
        long close = c.getTimeInMillis(), preClose = close - 1000;
        stock.put("asOf", PhoneMarket.iso(preClose));
        industry.put("quoteTimeMs", preClose);
        check(!SectorLinkage.measure(industry,stock,peers,histories,close).has("stockBoardSpreadPp"),
                "closing auction cannot stand in for the close");
        System.out.println("Sector linkage comparison checks passed.");
    }
}
