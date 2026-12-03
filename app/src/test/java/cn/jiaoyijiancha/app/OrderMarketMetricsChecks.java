package cn.jiaoyijiancha.app;

import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class OrderMarketMetricsChecks {
    private static void require(boolean good) { if (!good) throw new AssertionError(); }
    private static void near(double got,double expected) { require(Math.abs(got-expected)<0.0001); }
    private static String dateTime(String day,String time) {return day+"T"+time+"+08:00";}
    private static long stamp(String day,String time) {return TradeTiming.timestamp(dateTime(day,time));}
    private static JSONObject quote(String day,String time) throws Exception {
        return new JSONObject().put("code","600000").put("asOf",dateTime(day,time)).put("usableForReview",true);
    }
    private static JSONObject session(String day,String prior,String... ticks) throws Exception {
        return new JSONObject().put("date",day.replace("-","")).put("prec",prior).put("data",new JSONArray(Arrays.asList(ticks)));
    }
    private static AnchoredVwap.Feed feed(JSONObject... days) throws Exception {
        AnchoredVwap.Feed feed=new AnchoredVwap.Feed();
        feed.symbol="sh600000";
        JSONObject series=new JSONObject().put("qt",new JSONObject().put(feed.symbol,new JSONArray().put("").put("").put("600000")))
                .put("data",new JSONArray(Arrays.asList(days)));
        feed.raw = new JSONObject().put("code",0).put("data",new JSONObject().put(feed.symbol,series));
        return feed;
    }

    private static void capture() throws Exception {
        double[] x=new double[60],y=new double[60];
        for (int i=0;i<60;i++) {y[i]=i<30 ? 1 : -1; x[i]=i<30 ? 0.5 : -1.5;}
        JSONObject r=MonthlyLinkageMath.capture(x,y);
        near(r.getDouble("upPct"),50); near(r.getDouble("downPct"),150);
        require(r.getInt("upN")==30 && r.getInt("downN")==30 && r.getInt("matched")==60);
        Arrays.fill(y,0,21,0.0);
        require(!MonthlyLinkageMath.capture(x,y).has("upPct"));
        Arrays.fill(y,0,30,0.004);
        require(!MonthlyLinkageMath.capture(x,y).has("upPct"));
        Arrays.fill(x,0,13,Double.NaN);
        require(!MonthlyLinkageMath.capture(x,y).has("downPct"));

        String day="2026-11-30";
        JSONObject market=new JSONObject(), peers=new JSONObject(), own=new JSONObject();
        for (int i=0;i<60;i++) {
            double v=i%2==0 ? 1 : -1;
            market.put(day,v); peers.put(day,v); own.put(day,2*v);
            day=PhoneMarket.lastCompletedDay(stamp(day,"09:00:00"));
        }
        JSONArray list=new JSONArray();
        for (int i=0;i<7;i++) list.put(new JSONObject().put("code","60000"+i).put("name","sample"+i)
                .put("sector","BK1001").put("sectorName","同行").put("returns",i==0 ? own : peers));
        JSONObject monthly=MonthlyLinkageMath.compute(new JSONObject().put("month","2026-12").put("cutoff","2026-11-30")
                .put("membershipDate","2026-12-03").put("market",market).put("members",list)).put("observedAtMs",stamp("2026-12-03","09:55:00"));
        JSONObject c=OrderMarketMetrics.capture(monthly,"600000","BK1001",stamp("2026-12-03","10:00:00"));
        near(c.getJSONObject("stock").getDouble("upPct"),200);
        near(c.getJSONObject("stock").getDouble("downPct"),200);
        near(c.getJSONObject("sector").getDouble("upPct"),800.0/7);
        require(OrderMarketMetrics.capture(monthly,"600000","BK1002",stamp("2026-12-03","10:00:00")).has("reason"));
        require(OrderMarketMetrics.capture(monthly,"600000","BK1001",stamp("2026-12-02","10:00:00")).has("reason"));
        require(OrderMarketMetrics.capture(monthly,"600000","BK1001",stamp("2026-12-03","09:50:00")).has("reason"));
    }

    private static void vwap() throws Exception {
        String day="2026-12-02", next="2026-12-03";
        long anchor=stamp(day,"10:00:12");
        JSONObject d=session(day,"10","1000 10 9 9000","1001 10 10 10000","1002 11 11 11100","1500 12 12 12300");
        AnchoredVwap.Feed f=feed(d);
        JSONObject r=AnchoredVwap.measure("600000",quote(day,"10:03:00"),f,anchor,stamp(day,"10:03:40"),null);
        near(r.getDouble("price"),11);
        require(!r.has("save") && r.getString("from").contains("10:01:00") && r.getString("asOf").endsWith("10:02"));
        require(!AnchoredVwap.measure("600000",quote(day,"10:00:20"),f,anchor,stamp(day,"10:00:30"),null).optBoolean("available"));
        JSONObject saved=AnchoredVwap.measure("600000",quote(day,"15:01:00"),f,anchor,stamp(day,"15:02:00"),null).getJSONObject("save");
        JSONObject q=quote(next,"10:03:00");
        JSONObject e=session(next,"12","0930 10 2 2000","1002 10 3 3000","1003 11 5 5200");
        JSONObject all=AnchoredVwap.measure("600000",q,feed(e,d),anchor,stamp(next,"10:04:00"),null);
        near(all.getDouble("price"),10.6); near(all.getDouble("deviationPct"),100*(10/10.6-1));
        near(AnchoredVwap.measure("600000",q,feed(e),anchor,stamp(next,"10:04:00"),saved).getDouble("price"),10.6);
        require(!AnchoredVwap.measure("600000",q,feed(e),anchor,stamp(next,"10:04:00"),null).optBoolean("available"));
        require(!AnchoredVwap.measure("600000",q,feed(new JSONObject(e.toString()).put("prec","6")),anchor,stamp(next,"10:04:00"),saved).optBoolean("available"));
        f.symbol="sh600001";
        require(!AnchoredVwap.measure("600000",q,f,anchor,stamp(next,"10:04:00"),saved).optBoolean("available"));
        f.daily=new JSONObject().put("code","600000").put(next,new JSONObject().put("lots",2).put("reference",12)
                .put("low",9).put("high",12).put("close",12));
        JSONObject estimate=AnchoredVwap.measure("600000",quote(next,"15:10:00"),f,anchor,stamp(next,"15:11:00"),saved);
        near(estimate.getDouble("price"),11.25); require(estimate.getInt("estimatedDays")==1);
        near(AnchoredVwap.measure("600000",quote(next,"15:10:00"),null,anchor,stamp(next,"15:11:00"),estimate.getJSONObject("save")).getDouble("price"),11.25);
        // Full daily OHLCV must never backfill the unobservable fraction of the anchor day or current session.
        require(!AnchoredVwap.measure("600000",q,f,anchor,stamp(next,"10:04:00"),saved).optBoolean("available"));
    }
    public static void main(String[] args) throws Exception {
        capture(); vwap();
        System.out.println("OrderMarketMetricsChecks passed");
    }
}
