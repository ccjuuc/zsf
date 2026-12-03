package cn.jiaoyijiancha.app;

import org.json.JSONObject;

public final class TradeTimingChecks {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    static JSONObject fixture(boolean buy) throws Exception {
        String stamp = "2026-11-25T10:11:54+08:00", prior = "2026-11-24";
        String pos = buy ? "上方" : "下方";
        JSONObject quote = new JSONObject().put("code","600000").put("last",buy ? 11 : 9).put("asOf",stamp)
                .put("usableForReview",true).put("freshness","盘中快照").put("usableForCurrentMarket",true);
        JSONObject trends = new JSONObject().put("aligned",true).put("asOf",prior), bars = new JSONObject();
        for (String key : new String[]{"stock","market","sector"}) {
            JSONObject intra = new JSONObject().put("asOf",stamp).put("referenceAsOf",prior).put("price",buy ? 11 : 9)
                    .put("referenceMa5",10.145).put("position",pos);
            trends.put(key, new JSONObject().put("code",key.equals("stock") ? "600000" : "index")
                    .put("available",true).put("asOf",prior).put("position",pos).put("direction",buy ? "向上" : "向下")
                    .put("close",buy ? 11 : 9).put("ma5",10.145).put("intraday",intra)
                    .put("volume",new JSONObject().put("available",true).put("ratio",1.2)));
            bars.put(key, new JSONObject().put("asOf","2026-11-25 10:10").put("available",true)
                    .put("priceTrend",buy ? "上涨" : "下跌").put("volumeTrend","增强")
                    .put("slotVolumeRatio",1.1).put("cumulativeVolumeRatio",1.2));
        }
        return new JSONObject().put("order",new JSONObject().put("code","600000").put("side",buy ? "买入" : "卖出"))
                .put("market",quote).put("trends",trends).put("intradayVolume",bars);
    }

    public static void main(String[] args) throws Exception {
        JSONObject buy = fixture(true), output = TradeTiming.assess(buy), quote = buy.getJSONObject("market");
        JSONObject delayed = new JSONObject(quote.toString());
        long captured = java.time.OffsetDateTime.parse(delayed.getString("asOf")).toInstant().toEpochMilli();
        check(!TradeTiming.expired(delayed, captured + 179999) && TradeTiming.expired(delayed, captured + 180000),
                "exact freshness boundary when the model returns");
        JSONObject radar = new JSONObject().put("state","rebound").put("alertable",true).put("asOf",delayed.getString("asOf"))
                .put("validUntilMs",captured + 90000);
        check(!TradeTiming.expiredRadar(radar,captured+89999) && TradeTiming.expiredRadar(radar,captured+90000),
                "oldest candidate or breadth quote can expire earlier than the index");
        check(TradeTiming.orderExpired(true,quote,radar,captured+90000) && !TradeTiming.orderExpired(false,quote,radar,captured+90000),
                "a stale entry scan cannot veto a sell based on fresh exit evidence");
        check(TradeTiming.orderExpired(false,quote,radar,captured+180000), "a sell still requires a current quote");
        radar.remove("validUntilMs");
        check(TradeTiming.expiredRadar(radar,captured+180000), "legacy radar without an explicit expiry obeys index freshness");
        for (String[] pair : new String[][] {{"盘中快照","11:29:59"}, {"盘中快照","14:56:59"},
                {"开盘集合竞价快照","09:24:59"}, {"收盘集合竞价快照","14:59:59"}}) {
            String stamp = "2026-11-25T" + pair[1] + "+08:00";
            captured = java.time.OffsetDateTime.parse(stamp).toInstant().toEpochMilli();
            delayed.put("freshness",pair[0]).put("asOf",stamp).put("usableForCurrentMarket","盘中快照".equals(pair[0]));
            check(!TradeTiming.expired(delayed,captured + 999) && TradeTiming.expired(delayed,captured + 1000),
                    "phase transition invalidates even a one-second-old trading snapshot");
        }
        check(TradeTiming.expired(delayed,captured + 86400000), "cannot act the next day on yesterday's auction");
        delayed.put("freshness","收盘后快照");
        check(!TradeTiming.expired(delayed,captured + 86400000), "a closed-session plan was never actionable");
        check(output.getBoolean("buyReady") && !output.getBoolean("sellReady") && output.getString("timing").contains("10:10"), "aligned buy window");
        check(output.getDouble("invalidationPrice") == 10.145 && output.getString("invalidation").contains("2026-11-24")
                && output.getString("invalidation").contains("下一交易日收盘"), "dated fixed MA5 reference");
        JSONObject sector = buy.getJSONObject("intradayVolume").getJSONObject("sector");
        sector.put("asOf","2026-11-25 10:05");
        output = TradeTiming.assess(buy);
        check(!output.getBoolean("buyReady") && output.getString("timing").contains("行业") && output.getString("timing").contains("10:15"), "delayed sector bar");
        sector.put("asOf","2026-11-25 10:10").put("priceTrend","下跌");
        check(!TradeTiming.assess(buy).getBoolean("buyReady"), "intraday reversal");
        JSONObject stock = buy.getJSONObject("trends").getJSONObject("stock");
        stock.getJSONObject("intraday").put("referenceAsOf","2026-11-23");
        check(!TradeTiming.assess(buy).has("invalidationPrice"), "ex-date or mismatched prior reference");
        stock.getJSONObject("intraday").put("referenceAsOf","2026-11-24");
        quote.put("last",9);
        check(!TradeTiming.assess(buy).has("invalidationPrice"), "no fallback stop above spot");
        buy = fixture(true);
        buy.getJSONObject("trends").getJSONObject("stock").put("code","600001");
        output = TradeTiming.assess(buy);
        check(!output.getBoolean("buyReady") && !output.has("invalidationPrice"), "no level or signal from another stock");
        buy = fixture(true);
        buy.put("plan",new JSONObject().put("entry","未满足"));
        check(!TradeTiming.assess(buy).getBoolean("buyReady"), "a marked unmet plan prevents entry");
        buy = fixture(true);
        quote = buy.getJSONObject("market");
        quote.put("asOf","2026-11-25T13:01:00+08:00");
        output = TradeTiming.assess(buy);
        check(!output.getBoolean("buyReady") && output.getString("timing").contains("13:15"), "morning volume cannot fill afternoon window");
        quote.put("asOf","2026-11-25T11:27:00+08:00");
        output = TradeTiming.assess(buy);
        check(!output.getBoolean("buyReady") && output.getString("timing").contains("13:15") && !output.getString("timing").contains("11:30"),
                "pre-lunch recheck directs to afternoon 13:15 rather than lunch break 11:30");
        quote.put("usableForCurrentMarket",false).put("freshness","午间快照").put("asOf","2026-11-25T11:30:00+08:00");
        check(TradeTiming.assess(buy).getString("timing").contains("13:15") && !TradeTiming.assess(buy).getBoolean("buyReady"), "lunch");
        quote.put("freshness","往日快照").put("asOf","2026-11-24T15:00:00+08:00");
        output = TradeTiming.assess(buy);
        check(!output.getBoolean("buyReady") && output.has("invalidationPrice"), "closed market supports only next-session planning");
        JSONObject sell = fixture(false);
        check(TradeTiming.assess(sell).getBoolean("sellReady"), "synchronized technical sell window");
        sell.getJSONObject("intradayVolume").getJSONObject("stock").put("volumeTrend","减弱");
        check(!TradeTiming.assess(sell).getBoolean("sellReady"), "thin decline alone is insufficient");
        for (String reason : new String[]{"触发退出条件","主动降低风险"}) {
            sell = fixture(false);
            sell.put("plan",new JSONObject().put("sellReason",reason));
            sell.remove("trends"); sell.remove("intradayVolume");
            output = TradeTiming.assess(sell);
            check(output.getBoolean("sellReady") && output.getString("timing").contains("无需等待"), "risk decision independent of technical confirmation");
            sell.getJSONObject("market").put("freshness","午间快照").put("usableForCurrentMarket",false);
            output = TradeTiming.assess(sell);
            check(!output.getBoolean("sellReady") && output.getString("timing").contains("允许申报"), "outside trading hours preserve the exit instruction");
            sell.getJSONObject("order").put("sellableShares",0);
            check(TradeTiming.assess(sell).getString("timing").contains("可卖股数为零"), "respect sellability");
        }
        System.out.println("Trade timing and dated invalidation checks passed.");
    }
}
