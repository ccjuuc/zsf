package cn.jiaoyijiancha.app;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ModelEvidenceChecks {
    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }

    private static int bytes(JSONObject obj) { return obj.toString().getBytes(StandardCharsets.UTF_8).length; }

    private static void tradedAmounts() throws Exception {
        long at=TradeTiming.timestamp("2026-11-30T10:15:00+08:00");
        JSONObject radar=MarketAlertChecks.reboundLeader(at);
        JSONObject prior=new JSONObject().put("code","600000").put("signalDate","2026-11-30").put("asOf","2026-11-27")
                .put("recentFrom","2026-11-23").put("baselineFrom","2026-11-02").put("baselineThrough","2026-11-20")
                .put("recentMeanYuan",200000000).put("baselineMeanYuan",100000000).put("ratio",2).put("summary","本地展示");
        radar.getJSONArray("stocks").getJSONObject(0).put("activityScreen",new JSONObject().put("priorAmount",prior));
        radar.getJSONArray("sectors").getJSONObject(0).put("observedAmountShare",new JSONObject().put("amountYuan",100000000)
                .put("totalAmountYuan",3000000000L).put("sharePct",100.0/30).put("rank",5).put("verifiedIndustries",20)
                .put("rosterIndustries",22).put("asOfMinuteMs",at));
        JSONObject phone=ModelEvidence.marketRadar(radar,"600000",false);
        JSONObject wire=ModelEvidence.marketRadar(radar,"600000",true);
        JSONObject phoneShare=phone.getJSONArray("sectors").getJSONObject(0).getJSONObject("observedAmountShare");
        JSONObject pairedShare=wire.getJSONArray("sectors").getJSONObject(0).getJSONObject("observedAmountShare");
        check(phoneShare.getDouble("sharePct")==3.33 && !phoneShare.has("amountYuan") && phoneShare.getInt("rosterIndustries")==22
                && pairedShare.getLong("totalAmountYuan")==3000000000L && pairedShare.getDouble("sharePct")==100.0/30,
                "model receives compact observation while paired computer can recompute the fraction");
        JSONObject phoneStock=phone.getJSONArray("stocks").getJSONObject(0).getJSONObject("priorAmount");
        JSONObject pairedStock=wire.getJSONArray("stocks").getJSONObject(0).getJSONObject("priorAmount");
        JSONObject current=ModelEvidence.compact(new JSONObject().put("activityScreen",new JSONObject().put("priorAmount",prior)))
                .getJSONObject("activityScreen").getJSONObject("priorAmount");
        check(phoneStock.length()==2 && current.length()==2 && phoneStock.getDouble("ratio")==2
                && current.getString("asOf").equals("2026-11-27") && pairedStock.getLong("baselineMeanYuan")==100000000
                && !pairedStock.has("summary"),"dated ratio for direct model, auditable inputs for pairing");
    }

    public static void main(String[] args) throws Exception {
        tradedAmounts();
        JSONArray trades = new JSONArray();
        for (int i = 0; i < 20; i++) trades.put(new JSONObject().put("code", "002736").put("side", "买入")
                .put("date", "2026-11-24").put("price", 9).put("quantity", 100));
        JSONArray row = new JSONArray().put(new JSONObject().put("code", "002736").put("name", "国信证券").put("maxDrawdownPct", 3.2));
        JSONObject hist = new JSONObject().put("tradeCount", 20).put("symbolTradeCount", 20).put("recentTrades", trades).put("recentSymbolTrades", trades);
        JSONObject ratios = new JSONObject().put("available", true).put("asOf", "2026-11-24").put("ma5", 9.02)
                .put("position", "下方").put("direction", "向下").put("dates", new JSONArray().put("2026-11-24"))
                .put("volume", new JSONObject().put("ratio", 0.77)).put("sourceUrl", "https://example.com");
        JSONObject md = new JSONObject().put("order", new JSONObject().put("code","002736").put("quantity", JSONObject.NULL).put("side","买入"))
                .put("history", hist).put("market", new JSONObject().put("last", 8.88).put("freshness","盘中快照"))
                .put("sector", new JSONObject().put("name","证券Ⅱ").put("peerHistory", new JSONObject().put("rows", row).put("steadierCodes", new JSONArray())))
                .put("trends", new JSONObject().put("aligned",false).put("stock",ratios))
                .put("intradayVolume", new JSONObject().put("stock",new JSONObject().put("referenceSessions",3).put("slotVolumeRatio",1.2)
                        .put("cumulativeVolumeRatio",0.87).put("priceTrend","回落").put("volumeTrend","缩量").put("windowPriceChangePct",-0.1)))
                .put("stockNotes",new JSONObject().put("note", new String(new char[2000]).replace((char)0,'甲'))
                        .put("plan",new JSONObject().put("手记操作状态","停买")))
                .put("positionSizing",new JSONObject().put("核对后再决定","暂不新增"));
        md.put("sectorBuyingSummary","近5个交易日已买另一只样本内同行，当前持仓尚待核对。");
        md.put("backdrop", new JSONObject().put("events", new JSONArray().put(new JSONObject().put("kind", "海外货币政策")
                .put("date", "2026-11-25").put("publishedAt", "2026-11-24T19:00:00Z").put("source", "美联储")
                .put("title", "货币政策发布").put("url", "https://example.com"))));
        String original = md.toString();
        JSONObject out = ModelEvidence.compact(md);
        check(out.getString("sectorBuyingSummary").equals(md.getString("sectorBuyingSummary")), "verified same-sector purchase context reaches the model");
        JSONObject sample = out.getJSONObject("history");
        check(out.getJSONObject("order").isNull("quantity") && sample.getJSONArray("recentSymbolTrades").length() == 4
                && !sample.has("recentTrades") && !sample.has("recentOtherTrades"), "bounded ticket sample is not repeated as account-wide examples");
        check(out.getJSONObject("trends").getJSONObject("stock").getJSONObject("volume").getDouble("ratio") == 0.77 && !out.toString().contains("sourceUrl"), "decision data kept, URLs excluded");
        check(out.getJSONObject("intradayVolume").getJSONObject("stock").getDouble("cumulativeVolumeRatio") == 0.87, "two time-aligned volume ratios");
        check(out.getJSONObject("sector").getJSONObject("peerHistory").getJSONArray("steadierCodes").length() == 0, "empty eligible pool");
        JSONObject event = out.getJSONObject("backdrop").getJSONArray("events").getJSONObject(0);
        check(event.getString("publishedAt").equals("2026-11-24T19:00:00Z") && !event.has("url"), "absolute publication time retained");
        check(out.getJSONObject("stockNotes").getString("note").length() <= 421 && out.getJSONObject("stockNotes").getJSONObject("plan").has("手记操作状态"), "bounded note, plan status intact");
        out.getJSONObject("positionSizing").put("核对后再决定", "修改");
        check(original.equals(md.toString()), "no alias or mutation of native input");
        JSONObject copy = new JSONObject(md.toString());
        copy.getJSONObject("history").getJSONArray("recentTrades").put(0,new JSONObject().put("code","600001").put("side","买入"));
        JSONObject daily = copy.getJSONObject("trends").put("asOf","2026-11-24");
        daily.put("relativeToMarket",new JSONObject().put("upDays",10).put("lagDays",7).put("summary","repeated count explanation"));
        daily.put("candleFactors20",new JSONObject().put("available",true).put("asOf","2026-11-24").put("sessions",20)
                .put("jdqs",new JSONObject().put("hits",1).put("denominator",2).put("pct",50))
                .put("jdrs",new JSONObject().put("hits",8).put("denominator",17)));
        daily.getJSONObject("stock").put("bars",new JSONArray().put("raw full history"));
        JSONObject minutes = copy.getJSONObject("intradayVolume");
        minutes.put("priorRally",new JSONObject().put("date","2026-11-24").put("firstTime","13:34")
                .put("marketAtPct",3.09).put("stockAtPct",1.38).put("summary","unnecessary repeated description"));
        minutes.put("market",new JSONObject().put("asOf","2026-11-25 10:35"));
        minutes.getJSONObject("stock").put("asOf","2026-11-25 10:30").put("barTime","10:30").put("ticks","raw minute history");
        JSONObject dedup = ModelEvidence.compact(copy);
        JSONObject candles = dedup.getJSONObject("trends").getJSONObject("candleFactors20");
        JSONObject rally = dedup.getJSONObject("intradayVolume").getJSONObject("priorRally");
        check(rally.getString("firstTime").equals("13:34") && rally.getDouble("stockAtPct") == 1.38 && !rally.has("summary"),
                "previous-session matched minute reaches the model without raw ticks or duplicated prose");
        check(candles.getJSONObject("jdqs").getInt("denominator") == 2 && candles.getJSONObject("jdrs").getInt("hits") == 8
                && !candles.getJSONObject("jdqs").has("pct") && !candles.has("asOf"), "aligned open-close counts with denominators, without repetition");
        check(dedup.getJSONObject("history").getJSONArray("recentOtherTrades").length() == 1
                && dedup.getJSONObject("trends").getJSONObject("relativeToMarket").getInt("lagDays") == 7
                && !dedup.getJSONObject("trends").getJSONObject("stock").has("asOf")
                && dedup.getJSONObject("intradayVolume").getString("asOf").endsWith("10:35")
                && dedup.getJSONObject("intradayVolume").getJSONObject("stock").getString("asOf").endsWith("10:30")
                && !dedup.toString().contains("raw ") && !dedup.toString().contains("repeated count explanation"),
                "one historical snapshot, distinct dates and group counts preserved without raw bars, ticks or repeated narratives");
        System.out.println("Model evidence checks passed, fixture " + bytes(md) + " -> " + bytes(out) + " UTF-8 bytes.");
        if (args.length == 2 && args[0].equals("--live")) {
            String code = args[1], sym = PhoneMarket.symbol(code);
            String raw;
            try (Scanner scan = new Scanner(new URL("https://qt.gtimg.cn/q=" + sym + "," + PhoneMarket.benchmark(sym)).openStream(), "GB18030")) {
                raw = scan.useDelimiter("\\A").next();
            }
            long now = System.currentTimeMillis();
            JSONObject q = PhoneMarket.read(raw, sym, now);
            ReviewEnvironment e = ReviewEnvironment.read(code, true, q, now);
            JSONObject probe = new JSONObject().put("market",q).put("trends", e.trends).put("sector", e.sector)
                    .put("backdrop",e.backdrop).put("linkage",e.linkage).put("intradayVolume",e.intradayVolume);
            JSONObject lean = ModelEvidence.compact(probe);
            System.out.println("Public environment only " + code + " at " + PhoneMarket.iso(now) + ": " + bytes(probe) + " -> " + bytes(lean) + " UTF-8 bytes.");
        }
    }
}
