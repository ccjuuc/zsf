package cn.jiaoyijiancha.app;

import org.json.JSONObject;

public final class ScreenerStrengthChecks {
    private static void check(boolean passed, String description) {
        if (!passed) throw new AssertionError(description);
    }

    public static void main(String[] args) throws Exception {
        check(Math.abs(ScreenerStrength.relativeChange(20, 10) - 100d / 11) < 1e-9,
                "relative price return differs from a percentage point spread");
        check(Double.isNaN(ScreenerStrength.relativeChange(-100, 0)) && Double.isNaN(ScreenerStrength.relativeChange(0, -100))
                && Double.isNaN(ScreenerStrength.relativeChange(Double.POSITIVE_INFINITY, 1)), "invalid and zero price factors");
        JSONObject input = TradeTimingChecks.fixture(true);
        String stamp = "2026-11-25T10:11:54+08:00";
        long now = TradeTiming.timestamp(stamp) + 5000;
        JSONObject stock = input.getJSONObject("market").put("changePct",-0.45);
        JSONObject benchmark = new JSONObject().put("code","000001").put("name","上证指数").put("changePct",1.2)
                .put("asOf",stamp).put("freshness","盘中快照").put("usableForReview",true);
        stock.put("benchmark",benchmark);
        JSONObject board = new JSONObject().put("forStockCode","600000").put("name","样本行业").put("boardCode","BK1234")
                .put("boardChangePct",0.5).put("asOf",stamp).put("quoteTimeMs",TradeTiming.timestamp(stamp));
        JSONObject bars = input.getJSONObject("intradayVolume").put("forStockCode","600000");
        JSONObject bar = bars.getJSONObject("stock").put("referenceSessions",4).put("barTime","10:10");
        JSONObject scan = ScreenerStrength.forOrder("600000",stock,board,bars,now);
        check(scan.getString("assessment").contains("分时回升") && scan.getDouble("vsMarketPct") == -1.63 && scan.getDouble("vsSectorPct") == -0.95
                && scan.getString("summary").contains("此前4个交易日") && scan.getString("summary").contains("1.10 倍"),
                "dual benchmark weakness with synchronized volume and sample-size evidence");
        input.put("screener",scan);
        check(!ModelEvidence.compact(input).getJSONObject("screener").has("summary"), "no redundant prose in model request");
        board.put("breadth",new JSONObject().put("up",38).put("down",9).put("flat",4));
        JSONObject split = ScreenerStrength.forOrder("600000",stock,board,bars,now);
        JSONObject compact = ModelEvidence.compact(input.put("screener",split)).getJSONObject("screener");
        check(split.getDouble("industryMinusMarketPp") == -0.7 && split.getDouble("stockMinusIndustryPp") == -0.95
                && compact.getDouble("industryAdvancingPctExFlat") == 80.9 && !compact.has("vsMarketPct")
                && split.getString("summary").contains("38涨9跌"), "point-spread attribution uses only comparable quotes, excluding flat names from breadth");
        board.put("breadth",new JSONObject().put("up",0).put("down",0).put("flat",4));
        check(!ScreenerStrength.forOrder("600000",stock,board,bars,now).has("industryAdvancingPctExFlat"),
                "all-flat board has no defined advancing share among moving stocks");
        stock.put("changePct",-0.68);
        board.put("boardChangePct",-0.64);
        check(ScreenerStrength.forOrder("600000",stock,board,bars,now).getString("assessment").contains("贴近同行"),
                "a four-hundredths point stock gap does not imply two distinct sources of significant weakness");
        stock.put("changePct",-0.45);
        board.put("boardChangePct",0.5);
        JSONObject sell = TradeTimingChecks.fixture(false).put("screener",scan);
        sell.put("plan",new JSONObject().put("sellReason","触发退出条件"));
        TradeStrategy.prepare(sell,new JSONObject().put("核对退出计划与可卖数量","ok"));
        check(!sell.has("strategyHold") && sell.getJSONObject("tradeTiming").getBoolean("sellReady"),
                "the price-relative test never cancels a protective sale");
        check(ScreenerStrength.forOrder("600001",stock,board,bars,now) == null
                && ScreenerStrength.forOrder("600000",stock,board,bars,now+180000) == null,"wrong stock and stale quote");
        board.put("forStockCode","600002");
        scan = ScreenerStrength.forOrder("600000",stock,board,bars,now);
        check(!scan.has("vsSectorPct") && scan.getString("assessment").contains("基准不足"),"unrelated industry cannot create a dual lag");
        check(!scan.has("industryMinusMarketPp") && !scan.has("stockMinusIndustryPp") && !scan.has("industryAdvancingPctExFlat"),
                "no attribution or breadth using a mismatched board");
        board.put("forStockCode","600000");
        benchmark.put("code","399001");
        check(!ScreenerStrength.forOrder("600000",stock,board,bars,now).has("vsMarketPct"),"wrong exchange index");
        benchmark.put("code","000001");
        bar.put("referenceSessions",2);
        check(ScreenerStrength.forOrder("600000",stock,board,bars,now).getString("assessment").contains("量能待确认"),"inadequate volume sample");
        bar.put("referenceSessions",4).put("asOf","2026-11-24 10:10");
        check(!ScreenerStrength.forOrder("600000",stock,board,bars,now).getString("summary").contains("同时段均量"),"another day's bar");
        bar.put("asOf","2026-11-25 10:10");
        board.put("boardChangePct",-0.5);
        check(ScreenerStrength.forOrder("600000",stock,board,bars,now).getString("assessment").contains("分化"),"ahead of industry");
        stock.put("changePct",2.2);
        check(ScreenerStrength.forOrder("600000",stock,board,bars,now).getString("assessment").contains("价量一致"),"two benchmarks and volume support");
        bar.put("slotVolumeRatio",0.72);
        check(ScreenerStrength.forOrder("600000",stock,board,bars,now).getString("assessment").contains("量能偏低"),"price leadership with weak volume");
        System.out.println("Order price-relative and same-slot volume checks passed.");
    }
}
