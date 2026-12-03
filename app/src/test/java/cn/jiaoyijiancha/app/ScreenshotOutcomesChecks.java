package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ScreenshotOutcomesChecks {
    private static final String DAY="2026-12-03";
    private static final long NOW=TradeTiming.timestamp(DAY+"T10:15:21+08:00");
    private static void check(boolean ok,String why) { if (!ok) throw new AssertionError(why); }
    private static void state(JSONObject x,String expected) { check(expected.equals(x.optString("state")),x.toString()); }

    public static void main(String[] args) throws Exception {
        JSONObject order=new JSONObject().put("side","买入").put("code","600000").put("type","限价").put("price",10.4).put("quantity",100);
        JSONObject first=new JSONObject().put("code","000001").put("entryEligible",true).put("minimum",8).put("maximum",9)
                .put("asOf",PhoneMarket.iso(NOW)).put("validUntilMs",NOW+180000);
        JSONObject pool=new JSONObject().put("targetCode","600000").put("status","live").put("validUntilMs",NOW+180000)
                .put("rows",new JSONArray().put(first).put(new JSONObject().put("code","000002")));
        JSONObject entry=new JSONObject().put("title","暂缓买入").put("orderAlternatives",pool);
        JSONObject meta=new JSONObject().put("screenshotReview",true).put("marketAsOf",PhoneMarket.iso(NOW))
                .put("marketFreshness","盘中快照").put("orderAlternatives",pool);
        JSONObject frozen=ScreenshotOutcomes.freeze(meta,entry,order,NOW);
        JSONObject rule=frozen.getJSONObject("original"), alternative=frozen.getJSONObject("alternative");
        state(rule,"pending"); state(alternative,"pending");
        long sample=frozen.getLong("sampleMs");
        check(PhoneMarket.iso(sample).endsWith("10:17:00+08:00") && alternative.getDouble("max")==9 && frozen.getBoolean("advisedSkip"),"own price and immutable clock");
        entry.remove("orderAlternatives");
        state(ScreenshotOutcomes.freeze(meta,entry,order,NOW).getJSONObject("alternative"),"watch");
        first.put("entryEligible",false); entry.put("orderAlternatives",pool);
        state(ScreenshotOutcomes.freeze(meta,entry,order,NOW).getJSONObject("alternative"),"watch");
        meta.put("marketFreshness","午间快照");
        state(ScreenshotOutcomes.freeze(meta,entry,order,NOW).getJSONObject("original"),"watch");
        check(ScreenshotOutcomes.freeze(meta,entry,order.put("side","卖出"),NOW)==null,"sell is not a cash-funded buy alternative");
        PriorRally.Tape tape=new PriorRally.Tape(DAY,"示例",BigDecimal.TEN);
        Arrays.fill(tape.prices,BigDecimal.TEN);
        Arrays.fill(tape.traded,true);
        int slot=47;
        state(ScreenshotOutcomes.sample(rule,sample,null),"missing");
        tape.traded[slot]=false;
        state(ScreenshotOutcomes.sample(rule,sample,tape),"untriggered");
        tape.traded[slot]=true;
        tape.prices[slot]=new BigDecimal("10.4");
        state(ScreenshotOutcomes.sample(rule,sample,tape),"unverified");
        tape.prices[slot]=new BigDecimal("10.3");
        tape.prices[slot+1]=new BigDecimal("11");
        state(ScreenshotOutcomes.sample(rule,sample,tape),"unverified");
        tape.prices[slot-1]=new BigDecimal("10.31");
        JSONObject priced=ScreenshotOutcomes.sample(rule,sample,tape);
        state(priced,"priced");
        tape.prices[slot]=new BigDecimal("10.41");
        state(ScreenshotOutcomes.sample(rule,sample,tape),"untriggered");
        JSONObject bars=new JSONObject(), index=new JSONObject();
        String[] days={DAY,"2026-12-04","2026-12-07","2026-12-08","2026-12-09","2026-12-10"};
        for (int i=0;i<days.length;i++) {
            bars.put(days[i],new JSONArray().put(10+i).put(10+i).put(11+i).put(9+i).put(i==0?10:9+i));
            index.put(days[i],new JSONArray().put(100).put(100));
        }
        JSONObject mark1=ScreenshotOutcomes.mark(priced,bars,index,DAY,days[1],1);
        state(mark1,"ok");
        check(Math.abs(mark1.getDouble("pct")-100*(11/10.3-1))<.000001,"next session close");
        state(ScreenshotOutcomes.mark(priced,bars,index,DAY,days[1],5),"pending");
        state(ScreenshotOutcomes.mark(priced,bars,index,DAY,days[5],5),"ok");
        bars.getJSONArray(days[2]).put(4,8);
        state(ScreenshotOutcomes.mark(priced,bars,index,DAY,days[5],5),"unverified");
        index.remove(days[2]);
        state(ScreenshotOutcomes.mark(priced,bars,index,DAY,days[5],5),"missing");
        JSONObject summary=new JSONObject(), stock=new JSONObject().put("h1",mark1), item=new JSONObject()
                .put("advisedSkip",true).put("original",stock).put("alternative",new JSONObject());
        ScreenshotOutcomeStore.collect(summary,item,1);
        check(summary.getJSONObject("h1").getInt("missed")==1 && !summary.getJSONObject("h1").has("paired"),"missing alternative cannot enter matched cohorts");
        item.put("alternative",new JSONObject().put("h1",new JSONObject().put("state","ok").put("pct",20)));
        ScreenshotOutcomeStore.collect(summary,item,1);
        check(summary.getJSONObject("h1").getInt("improved")==1 && summary.getJSONObject("h1").getInt("paired")==1,"paired comparison");
        System.out.println("ScreenshotOutcomesChecks passed");
    }
}
