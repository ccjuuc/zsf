package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;

public final class TradeStrategyChecks {
    private static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }

    private static JSONObject order(boolean buy) throws Exception {
        JSONObject input = TradeTimingChecks.fixture(buy);
        if (buy) input.put("activityScreen",new JSONObject().put("code","600000").put("asOf","2026-11-24").put("state","pass"));
        input.getJSONObject("trends").getJSONObject("stock").put("payoffLevels",new JSONObject().put("high20",14).put("low5",10)
                .put("from","2026-10-28").put("asOf","2026-11-24").put("source","示例完整日线"));
        input.getJSONObject("order").put("type","限价").put("assets",200000).put("holding",buy ? 0 : 9000)
                .put("heldShares",buy ? 0 : 1000).put("sellableShares",buy ? 0 : 800)
                .put("availableCashYuan",20000).put("price",buy ? 11 : 9).put("quantity",buy ? 500 : 200);
        return input.put("limits",new JSONObject().put("lossBudget",500).put("lossCostReserve",20))
                .put("plan",new JSONObject()).put("sector",new JSONObject()).put("backdrop",new JSONObject());
    }

    private static JSONObject options(JSONObject input) throws Exception {
        PhoneAdvice.body(input,"test");
        return input.getJSONObject("positionSizing");
    }

    public static void main(String[] args) throws Exception {
        String trade = "按条件分步执行";
        JSONObject buy = order(true);
        check(options(buy).has(trade), "fully verified buy can be considered");
        JSONObject decision = TradeStrategy.decision(buy,trade);
        check(decision.getBoolean("buyReady") && !decision.getBoolean("sellReady"), "report preserves the original side's timing check");
        check(decision.getLong("shares") == 500 && decision.getString("timing").contains("10:10")
                && decision.getString("invalidation").contains("10.145"), "conditional buy quantity, time and priced invalidation");
        JSONObject waited = TradeStrategy.decision(buy,"核对后再决定");
        check(waited.getLong("shares") == 0 && waited.getString("timing").contains("先不提交"), "model can veto a technical signal");
        buy.getJSONObject("order").remove("availableCashYuan");
        options(buy);
        decision = TradeStrategy.decision(buy,trade);
        check(!decision.has("shares") && decision.getLong("upperBoundShares") == 500 && decision.getString("quantity").contains("可用资金"),
                "unknown cash yields only a conditional bound");
        buy.put("stockNotes",new JSONObject().put("code","600000").put("plan",new JSONObject().put("计划卖出价",11.01)));
        check(!options(buy).has(trade) && TradeStrategy.decision(buy,"核对后再决定").getString("timing").contains("2∶1"),
                "a conservative notebook target below the gross payoff threshold prevents promotion");
        buy.getJSONObject("stockNotes").getJSONObject("plan").put("计划卖出价",13);
        check(options(buy).has(trade) && !buy.has("strategyHold"), "clearing target conflict clears prior strategyHold");
        JSONObject unaligned = order(true);
        unaligned.getJSONObject("trends").getJSONObject("stock").getJSONObject("payoffLevels").put("low5",9);
        unaligned.getJSONObject("trends").getJSONObject("sector").put("position","下方").put("direction","向下");
        unaligned.getJSONObject("order").put("assets",100000).put("price",10).put("quantity",600);
        unaligned.getJSONObject("limits").put("lossBudget",5000).put("lossCostReserve",0);
        JSONObject resizeOptions = options(unaligned);
        check(resizeOptions.has("先调整买入委托") && unaligned.getJSONObject("strategyTerms").getDouble("trialCapPct") == 3.0,
                "unaligned buy propagates 3% trial cap to TradeQuantity");
        JSONObject resized = TradeStrategy.decision(unaligned,"先调整买入委托");
        check(resized.getLong("upperBoundShares") == 300 && resized.getString("quantity").contains("最多 300 股"),
                "unaligned buy resize suggestion matches 3% cap instead of 5%");
        JSONObject sell = order(false);
        check(options(sell).has(trade) && TradeStrategy.decision(sell,trade).getLong("shares") == 200, "aligned sell can reduce");
        check(!sell.has("orderPayoff"),"buy payoff cannot block or reframe a sale");
        sell.getJSONObject("order").put("quantity",900);
        check(!options(sell).has(trade) && TradeStrategy.decision(sell,"核对后再决定").getLong("shares") == 0, "oversell is gated");
        JSONObject riskBuy = order(true).put("marketRadar", new JSONObject().put("state", "risk").put("alertable", true));
        JSONObject riskChoices = options(riskBuy);
        check(riskChoices.length() == 1 && riskChoices.getString("核对后再决定").contains("暂停原买单")
                && TradeStrategy.decision(riskBuy,trade).getLong("shares") == 0, "independent risk vetoes even an otherwise qualified buyer");
        riskBuy.getJSONObject("order").put("quantity", 10000);
        check(!options(riskBuy).has("先调整买入委托"), "risk hold never offers an alternative positive-sized buy");
        JSONObject scenario = order(true);
        JSONObject banned = order(true).put("marketRadar",new JSONObject().put("state","rebound"));
        banned.getJSONObject("activityScreen").put("state","block");
        check(options(banned).length() == 1 && !options(banned).has(trade)
                && TradeStrategy.decision(banned,trade).getLong("shares") == 0
                && TradeStrategy.decision(banned,trade).getString("decision").contains("排除买入"),"dual-window absence beats a rebound and an eligible payoff");
        JSONObject suggestion = new JSONObject().put("actions",new JSONArray().put("候选动作")).put("limitations",new JSONArray())
                .put("sizing","核对后再决定");
        for (String section : new String[]{"summary","history","market","sector","backdrop","marketOutlook","priceLevels","nextDayPlan"})
            suggestion.put(section,"开盘加仓");
        JSONObject reply = new JSONObject().put("status","completed").put("output",new JSONArray().put(new JSONObject()
                .put("type","message").put("content",new JSONArray().put(new JSONObject().put("type","output_text").put("text",suggestion.toString())))));
        JSONObject reviewed = PhoneAdvice.parse(reply,banned);
        check(reviewed.getString("priceLevels").contains("排除规则") && reviewed.getString("nextDayPlan").contains("维持观望")
                && reviewed.getJSONObject("strategy").getLong("shares") == 0, "a model-generated next-day plan cannot authorize the excluded ticket");
        banned.getJSONObject("activityScreen").put("state","pass").put("code","600001");
        check(!options(banned).has(trade) && banned.getString("strategyHold").contains("待核实"),"a different symbol's pass is insufficient");
        banned.getJSONObject("activityScreen").put("code","600000").put("asOf","2026-11-23");
        check(!options(banned).has(trade),"an older completed-window cannot release this buy");
        banned.remove("activityScreen");
        check(!options(banned).has(trade) && TradeStrategy.decision(banned,trade).getString("decision").contains("待核实"),
                "missing history cannot be inferred from price momentum");
        JSONObject exiting = order(false).put("activityScreen",new JSONObject().put("code","600000").put("state","block")
                .put("asOf","2026-11-24"));
        exiting.getJSONObject("plan").put("sellReason","触发退出条件");
        check(options(exiting).has("核对退出计划与可卖数量") && TradeStrategy.decision(exiting,"核对退出计划与可卖数量").getLong("shares") == 200,
                "user's buy veto does not constrain sale of an existing position");
        scenario.getJSONObject("limits").remove("lossCostReserve");
        check(options(scenario).has(trade) && TradeStrategy.decision(scenario,trade).getLong("shares") == 500,
                "gross recommendation has no fee prerequisite");
        JSONObject accepted = new JSONObject().put("strategy",TradeStrategy.decision(scenario,trade));
        JSONObject report = TradeStrategy.payoffForReport(scenario,accepted,false);
        check(report.getDouble("ratio") == 3 && report.getDouble("grossRewardYuan") == 1500 && report.getDouble("riskYuan") == 500
                && report.getString("priceBasis").equals("委托限价") && !TradeStrategy.payoffForReport(scenario,accepted,true).getBoolean("qualified"),
                "same verified entry, target and risk reference underpin gross scenario amounts, stale signals are downgraded");
        scenario.getJSONObject("limits").put("lossCostReserve",10000);
        check(options(scenario).has(trade) && TradeStrategy.decision(scenario,trade).getLong("shares") == 500
                && scenario.getJSONObject("limits").getDouble("lossCostReserve") == 10000,
                "a stored reserve is preserved and excluded from the current gross scenario");
        scenario.getJSONObject("order").put("type","市价").remove("price");
        check(!options(scenario).has(trade) && scenario.getJSONObject("orderPayoff").getBoolean("observationOnly")
                && !TradeStrategy.payoffForReport(scenario,new JSONObject(),false).has("shares"),
                "market observation price can never supply an actionable share count");
        scenario = order(true);
        scenario.getJSONObject("trends").getJSONObject("stock").remove("payoffLevels");
        check(!options(scenario).has(trade) && !scenario.getJSONObject("orderPayoff").getBoolean("qualified"),
                "a missing completed price window cannot qualify a buy");
        scenario.getJSONObject("order").put("side","未确认");
        options(scenario);
        check(scenario.getJSONObject("orderPayoff").getString("summary").contains("确认委托方向"),"unknown side carries no invented buy");
        long at = TradeTiming.timestamp(buy.getJSONObject("market").getString("asOf"));
        JSONObject reboundBuy = order(true).put("marketRadar",MarketAlertChecks.reboundLeader(at));
        check(options(reboundBuy).has(trade) && TradeStrategy.decision(reboundBuy,trade).getLong("shares") == 500,
                "confirmed industry and exact leader can proceed when all ticket conditions pass");
        JSONObject scan = reboundBuy.getJSONObject("marketRadar"), pick = scan.getJSONArray("stocks").getJSONObject(0);
        pick.put("code", "000001");
        check(!options(reboundBuy).has(trade) && TradeStrategy.decision(reboundBuy,trade).getLong("shares") == 0,
                "a rebound leader's qualification cannot transfer to an otherwise eligible stock");
        reviewed = PhoneAdvice.parse(reply,reboundBuy);
        JSONObject rotation = reviewed.getJSONObject("strategy").getJSONObject("rotation");
        check(rotation.getString("summary").contains("样例行业的样例0（000001）") && rotation.getString("holdingPlan").contains("未持有")
                        && rotation.getLong("validUntilMs")==scan.getLong("validUntilMs"),
                "share and manual review offer a verified named replacement for a flat account");
        JSONObject held = new JSONObject().put("side","买入").put("code","600000").put("heldShares",100).put("sellableShares",0);
        check(ReboundCandidates.rotation(scan,held).getString("holdingPlan").contains("可卖为 0 股"),
                "an existing position with no saleable shares cannot fund a same-day switch");
        held.remove("sellableShares"); held.remove("heldShares");
        check(ReboundCandidates.rotation(scan,held).getString("holdingPlan").contains("若已持有"),"unverified holdings have separate conditional paths");
        reboundBuy.put("stockNotes",new JSONObject().put("code","600000").put("plan",new JSONObject().put("手记操作状态","停卖")));
        reboundBuy.getJSONObject("order").put("heldShares",200).put("holding",2200);
        check(TradeStrategy.decision(reboundBuy,trade).getJSONObject("rotation").getString("holdingPlan").contains("停卖"),"a same-symbol sell ban remains visible in the rotation advice");
        reboundBuy.getJSONObject("order").put("heldShares",0).put("holding",0);
        reboundBuy.remove("stockNotes");
        check(reviewed.getString("priceLevels").contains("没有可执行") && reviewed.getString("nextDayPlan").contains("维持观察"),
                "unmatched mobile ticket also overrides a model's buy levels and next-day entry");
        pick.put("code","600000").getJSONObject("leaderEvidence").put("amountRank",4);
        check(!options(reboundBuy).has(trade), "an unverified relative popularity rank cannot authorize an order");
        check(ReboundCandidates.rotation(scan,held).getString("summary").contains("等待"),"no verified alternative produces a wait");
        TradeStrategy.expire(reviewed);
        check(!reviewed.has("rotation") && !reviewed.getJSONObject("strategy").has("rotation")
                && !reviewed.getJSONArray("actions").toString().contains("000001"),"expired recommendations remove previously named leaders");
        pick.getJSONObject("leaderEvidence").put("amountRank",2);
        JSONObject group = scan.getJSONArray("sectors").getJSONObject(0);
        JSONObject participation = group.getJSONObject("participation");
        group.remove("participation");
        check(!options(reboundBuy).has(trade),"a missing weighted industry participation confirmation blocks rebound entries");
        group.put("participation",new JSONObject(participation.toString()).put("sectorCode","BK0088"));
        check(!options(reboundBuy).has(trade),"participation from another sector cannot confirm leadership");
        group.put("participation",participation);
        group.remove("formationBenchmarkPct");
        check(!options(reboundBuy).has(trade),"a separate 20-session return is never substituted for a missing same-window benchmark");
        group.put("formationBenchmarkPct",-7);
        check(!options(reboundBuy).has(trade),"the sector's fall alone is insufficient when its matched benchmark fell almost as much");
        group.put("formationBenchmarkPct",2);
        check(options(reboundBuy).has(trade),"a verified decline from the sector's high survives rising benchmark and positive fixed-window returns");
        group.put("stabilizedAtMs",scan.getLong("marketConfirmedAtMs"));
        check(!options(reboundBuy).has(trade), "joint or late sector stabilization cannot authorize an order");
        group.put("stabilizationFrame","priorClose").put("stabilizedAtMs",TradeTiming.timestamp("2026-11-24T15:00:00+08:00"));
        check(options(reboundBuy).has(trade),"qualification also recognizes an earlier confirmed daily close");
        group.put("stabilizationFrame","intraday");
        check(!options(reboundBuy).has(trade),"a previous day's intraday signal cannot be relabelled as current leadership");
        JSONObject reboundSell = order(false).put("marketRadar",MarketAlertChecks.reboundLeader(at));
        JSONObject body = PhoneAdvice.body(reboundSell,"test");
        check(new JSONObject(body.getString("input")).getJSONObject("marketRadar").getJSONArray("stocks").length() == 1
                && body.getString("instructions").contains("不反向下单") && TradeStrategy.decision(reboundSell,trade).getString("decision").contains("减仓"),
                "independent rebound candidates travel with a sell ticket while its execution stays a sale");
        JSONObject lagging = order(true);
        lagging.getJSONObject("trends").put("relativeStrength",new JSONObject().put("lagOnRalliesAndFallsOnDeclines",true));
        lagging.put("screener",new JSONObject().put("assessment","分时回升，相对表现仍落后").put("vsMarketPct",-1.6).put("vsSectorPct",-0.9));
        check(options(lagging).has(trade) && TradeStrategy.decision(lagging,trade).getLong("shares") == 500
                && TradeStrategy.decision(lagging,"核对后再决定").getLong("shares") == 0,
                "historical lag and a negative price relative inform either bounded decision without vetoing a confirmed setup");
        lagging.getJSONObject("trends").remove("relativeStrength");
        check(options(lagging).has(trade), "insufficient historical samples preserve existing checks");
        lagging.getJSONObject("trends").put("relativeToMarket",new JSONObject().put("benchmark","上证指数")
                .put("lagOnRalliesAndFallsOnDeclines",true));
        check(options(lagging).has(trade) && !lagging.has("strategyHold"), "market-only history is a reference");
        JSONObject protective = order(false);
        protective.getJSONObject("plan").put("sellReason","触发退出条件");
        protective.remove("intradayVolume");
        check(options(protective).has("核对退出计划与可卖数量")
                && TradeStrategy.decision(protective,"核对退出计划与可卖数量").getLong("shares") == 200,
                "protective exits do not require a new technical signal");
        JSONObject advice = new JSONObject().put("strategy",decision).put("actions",new JSONArray().put("buy"));
        TradeStrategy.expire(advice);
        check(advice.getJSONObject("strategy").getBoolean("expired")
                && !advice.getJSONObject("strategy").getBoolean("buyReady")
                && !advice.getJSONObject("strategy").getBoolean("sellReady"), "expired timing is never shown as passed");
        check(advice.getJSONObject("strategy").getLong("shares") == 0 && !advice.getJSONObject("strategy").has("upperBoundShares"),
                "stale response suppresses original sizing");
        System.out.println("Integrated buy/sell decisions, quantity, timing, risk terms and model veto passed.");
    }
}
