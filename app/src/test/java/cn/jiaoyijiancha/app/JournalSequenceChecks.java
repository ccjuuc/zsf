package cn.jiaoyijiancha.app;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises both active ordinary-account and broker-import paths with synthetic trades. */
public final class JournalSequenceChecks {
    private static final String KEY = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DAY = "2026-12-02";

    private static void check(boolean ok,String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JSONObject trade(String day,String code,String side,int qty,int price) throws Exception {
        return new JSONObject().put("stockCode",code).put("opName",side).put("entryDate",day)
                .put("entryCount",qty).put("entryPrice",price);
    }

    private static JSONObject cloud(JSONObject... trades) throws Exception {
        File dir = Files.createTempDirectory("review-sequence-cloud-").toFile();
        try {
            MobileHistory store = new MobileHistory(null,dir,(a,b)->Files.move(a.toPath(),b.toPath(),StandardCopyOption.REPLACE_EXISTING));
            try (TzzbHistory.Batch batch = store.beginTzzb(KEY,"合成普通账户",false,"20261130","20261202")) {
                JSONArray page = new JSONArray();
                for (JSONObject row : trades) page.put(row);
                batch.addPage(page);
                batch.commit();
            }
            return store.periodOverview(DAY,DAY);
        } finally { clean(dir); }
    }

    private static JSONArray brokerRow(String time,String code,String side,int qty,int price,String net) throws Exception {
        JSONArray row = new JSONArray().put(DAY).put(time).put(code).put(side).put(qty).put(price).put("1");
        if (!net.isEmpty()) row.put(RealizedPerformance.evidence(net,"","","",""));
        return row;
    }

    private static JSONObject imported(JSONArray... trades) throws Exception {
        File dir = Files.createTempDirectory("review-sequence-broker-").toFile();
        try {
            JSONObject audit = new JSONObject().put("version",1).put("reversals",0).put("currencyExcluded",0)
                    .put("ambiguousFills",false).put("conflictingEvidence",false).put("all",new JSONObject());
            JSONObject head = new JSONObject().put("count",trades.length).put("securities",0)
                    .put("warnings",new JSONArray()).put("realizedAudit",audit);
            StringBuilder text = new StringBuilder(head.toString());
            for (JSONArray row : trades) text.append('\n').append(row);
            Files.write(new File(dir,"broker.jsonl").toPath(),text.toString().getBytes(StandardCharsets.UTF_8));
            MobileHistory store = new MobileHistory(null,dir,(a,b)->Files.move(a.toPath(),b.toPath()));
            return store.periodOverview(DAY,DAY);
        } finally { clean(dir); }
    }

    private static void clean(File dir) throws Exception {
        for (File file : dir.listFiles()) Files.delete(file.toPath());
        Files.delete(dir.toPath());
    }

    public static void main(String[] args) throws Exception {
        String code = "600000", other = "600001";
        JSONObject high = trade("20261202",code,"证券买入",100,10), low = trade("20261202",code,"证券买入",100,9);
        JSONObject closeSale = trade("20261202",code,"证券卖出",100,8);
        for (JSONObject result : new JSONObject[]{cloud(high,low,closeSale),cloud(closeSale,low,high)}) {
            JSONObject b = result.getJSONObject("behavior"), a = result.getJSONObject("activity");
            check(b.getInt("downAddCount")==0 && b.getInt("rebuyHigherCount")==0 && b.getInt("uncertainSequenceDays")==1,
                    "date-only rows cannot say which side or price came first");
            check(b.getInt("sameDayRoundTrips")==1 && a.getInt("buyFills")==2 && a.getInt("sellFills")==1
                    && a.getDouble("buyYuan")==1900 && a.getDouble("sellYuan")==800, "all fills and sums preserved");
        }
        JSONObject first = trade("20261130",code,"证券买入",200,12);
        JSONObject partial = trade("20261201",code,"证券卖出",100,9), full = trade("20261201",code,"证券卖出",200,9);
        JSONObject entered = cloud(first,partial,low);
        check(entered.getJSONObject("behavior").getInt("downAddCount")==1 && entered.getJSONObject("activity").getInt("buyFills")==1,
                "earlier purchase and partial sale establish an outstanding holding, without leaking fills into today");
        JSONObject reopened = cloud(first,full,high).getJSONObject("behavior");
        check(reopened.getInt("downAddCount")==0 && reopened.getInt("rebuyHigherCount")==1,"flat then buy is a repurchase");
        check(cloud(first,trade("20261201",code,"转出",200,12),low).getJSONObject("behavior").getInt("downAddCount")==0,
                "a non-trading-day transfer interrupts observed position evidence");
        JSONArray loss = brokerRow("10:00:00.100",code,"卖出",100,10,"-50");
        JSONArray win = brokerRow("10:00:00.1",other,"卖出",100,10,"50");
        JSONArray larger = brokerRow("10:00:00.10",other,"买入",500,10,"");
        for (JSONObject result : new JSONObject[]{imported(loss,win,larger),imported(larger,win,loss)}) {
            JSONObject b = result.getJSONObject("behavior");
            check(b.getInt("currentLossStreak")==0 && b.getInt("maxLossStreak")==1 && b.getInt("revengeBuyCount")==0
                    && b.getInt("uncertainSequenceDays")==1,"mixed verified outcomes at the same instant have no known last sale or revenge buy");
        }
        JSONArray knownFirst = brokerRow("09:40:00",code,"买入",100,10,"");
        JSONArray knownNext = brokerRow("10:20:00",code,"买入",100,9,"");
        JSONObject independent = imported(knownNext,brokerRow("",other,"买入",100,11,""),knownFirst).getJSONObject("behavior");
        check(independent.getInt("downAddCount")==1,"an undated clock for another stock preserves this stock's known order");
        System.out.println("JournalSequenceChecks passed");
    }
}
