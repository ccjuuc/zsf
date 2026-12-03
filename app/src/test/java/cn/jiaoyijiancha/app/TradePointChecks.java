package cn.jiaoyijiancha.app;

import org.json.JSONObject;

final class TradePointChecks {
    private static final String TODAY = "2026-11-25", PRIOR = "2026-11-24";
    private static long at(String time) { return TradeTiming.timestamp(TODAY + "T" + time + "+08:00"); }
    private static void check(boolean test, String msg) { if (!test) throw new AssertionError(msg); }

    private static JSONObject order(boolean buy) throws Exception {
        JSONObject input = TradeTimingChecks.fixture(buy);
        input.getJSONObject("order").put("type","限价").put("price",buy ? 11 : 9.2).put("heldShares",200).put("sellableShares",200);
        input.getJSONObject("market").put("bid1",buy ? 10.98 : 8.99).put("ask1",buy ? 11.01 : 9.01);
        input.put("activityScreen",new JSONObject().put("code","600000").put("asOf",PRIOR).put("state","pass"));
        input.put("orderPayoff",new JSONObject().put("available",true).put("qualified",true).put("asOf",PRIOR)
                .put("target",14).put("stop",9.5));
        return input;
    }

    private static JSONObject point(JSONObject input, long now, int shares) throws Exception {
        JSONObject timing = TradeTiming.assess(input);
        input.put("tradeTiming",timing);
        JSONObject strategy = new JSONObject(timing.toString()).put("shares",shares);
        return TradePoint.evaluate(input,strategy,now,false);
    }

    public static void main(String[] args) throws Exception {
        JSONObject buy=order(true);
        JSONObject p=point(buy,at("10:12:05"),100);
        check("conditional".equals(p.getString("state")) && p.getString("price").contains("10.15 元 至 11 元")
                && p.getString("trend").contains("大盘") && p.getString("trend").contains("板块") && p.getString("trend").contains("个股")
                && p.getLong("validUntilMs")==at("10:14:54"),"buy price covers strength, reward/risk and original limit");
        check("unknown".equals(point(buy,at("10:14:54"),100).getString("state")),"stale quote at the exact cutoff");
        JSONObject waiting = order(true);
        waiting.getJSONObject("orderPayoff").put("target",6.81).put("stop",6.16).put("qualified",false);
        waiting.getJSONObject("order").put("price",6.40);
        waiting.getJSONObject("market").put("last",6.30);
        JSONObject waitingStock = waiting.getJSONObject("trends").getJSONObject("stock");
        waitingStock.put("ma5",6.374);
        waitingStock.getJSONObject("intraday").put("referenceMa5",6.374).put("price",6.30).put("position","下方");
        p=point(waiting,at("10:12:05"),0);
        check("watch".equals(p.getString("state")) && "当前无合适买价".equals(p.getString("headline"))
                && !p.has("price") && p.getString("trigger").contains("6.38 元") && p.getString("trigger").contains("6.37 元")
                && p.getString("trigger").contains("同期报价尚未确认"),"live unconfirmed MA5 shows actual timing gap and empty price intersection");
        waiting.getJSONObject("orderPayoff").put("target",6.85);
        p=point(waiting,at("10:12:05"),0);
        check("watch".equals(p.getString("state")) && p.getString("price").contains("等待三层确认的观察区间 6.38 元 至 6.39 元"),
                "watch-only interval while intraday three-layer timing remains unconfirmed");
        buy.getJSONObject("trends").getJSONObject("sector").getJSONObject("intraday").put("asOf",TODAY+"T10:09:20+08:00");
        check(point(buy,at("10:12:19"),100).getLong("validUntilMs")==at("10:12:20")
                && !point(buy,at("10:12:20"),100).has("price"),"older sector evidence is first to expire");
        buy=order(true);
        buy.getJSONObject("activityScreen").put("state","block");
        check("blocked".equals(point(buy,at("10:12:05"),0).getString("state")) && !point(buy,at("10:12:05"),0).has("price"),"hard exclusion cannot give a price");
        buy=order(true);
        buy.put("marketRadar",new JSONObject().put("state","risk"));
        check(!point(buy,at("10:12:05"),100).has("price"),"market risk suspends new buys");
        buy=order(true);
        buy.getJSONObject("market").put("freshness","午间快照").put("asOf",TODAY+"T11:30:00+08:00").put("usableForCurrentMarket",false);
        p=point(buy,at("12:15:00"),0);
        check("watch".equals(p.getString("state")) && p.getString("timing").contains("13:15") && p.getLong("validUntilMs")==at("13:00:00")
                && p.getString("price").contains("下一时段观察区间"),"lunch uses dated daily prices only");
        buy.getJSONObject("market").put("freshness","收盘后快照").put("asOf",TODAY+"T15:00:00+08:00");
        buy.getJSONObject("activityScreen").put("asOf",TODAY);
        buy.getJSONObject("order").put("price",6.40);
        buy.getJSONObject("orderPayoff").put("asOf",TODAY).put("target",6.81).put("stop",6.16);
        JSONObject trends=buy.getJSONObject("trends");
        trends.put("asOf",TODAY);
        for(String key:new String[]{"stock","sector","market"}) trends.getJSONObject(key).put("asOf",TODAY);
        trends.getJSONObject("stock").put("ma5",6.374);
        p=point(buy,at("16:00:00"),0);
        check("当前无合适买价".equals(p.getString("headline")) && p.getString("trigger").contains("6.38 元")
                && p.getString("trigger").contains("6.37 元") && !p.has("price") && p.getString("timing").contains("下一交易日 09:45"),
                "close: strict trend tick 6.38 cannot fit risk ceiling 6.37");
        buy.getJSONObject("orderPayoff").put("target",6.82);
        check(point(buy,at("16:00:00"),0).getString("price").contains("6.38 元 至 6.38 元"),"one-tick intersection");
        JSONObject sell=order(false);
        sell.getJSONObject("activityScreen").put("state","block");
        sell.put("stockNotes", new JSONObject().put("code","600001").put("plan",new JSONObject().put("手记操作状态","停卖")));
        p=point(sell,at("10:12:05"),100);
        check("conditional".equals(p.getString("state")) && p.getString("headline").contains("三层放量走弱") &&
                p.getString("price").contains("快照买一 8.99 元") && p.getString("price").contains("当时买一低于限价"),"technical sell uses independent weak layers and actual book");
        sell.getJSONObject("intradayVolume").getJSONObject("market").put("priceTrend","上涨");
        p=point(sell,at("10:12:05"),0);
        check("watch".equals(p.getString("state")) && p.getString("price").contains("五日线 10.145 元")
                && !p.getString("price").contains("买一") && p.getString("trigger").contains("大盘"),"unconfirmed market decline shows support reference only");
        for (String reason:new String[]{"触发退出条件","主动降低风险"}) {
            sell.put("plan",new JSONObject().put("sellReason",reason));
            sell.remove("trends"); sell.remove("intradayVolume");
            p=point(sell,at("10:12:05"),100);
            check("conditional".equals(p.getString("state")) && !p.getString("trigger").contains("十五分钟"),"protective sell need not wait for technical weakness");
        }
        sell.getJSONObject("market").remove("bid1");
        check(!point(sell,at("10:12:05"),100).has("price"),"never synthesize an executable bid");
        sell.getJSONObject("order").put("sellableShares",0);
        check("blocked".equals(point(sell,at("10:12:05"),100).getString("state")),"no sellable position");
        sell=order(false);
        sell.getJSONObject("order").remove("heldShares");
        check("watch".equals(point(sell,at("10:12:05"),100).getString("state"))
                && !point(sell,at("10:12:05"),100).has("price"),"a suggested sell alone cannot certify that the user holds the stock");
        sell.getJSONObject("market").put("code","600001");
        check(!point(sell,at("10:12:05"),100).has("price"),"other symbol cannot generate a price");
        System.out.println("TradePointChecks passed");
    }
}
