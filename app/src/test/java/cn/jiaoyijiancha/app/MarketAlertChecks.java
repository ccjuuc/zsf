package cn.jiaoyijiancha.app;

import java.time.LocalDate;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MarketAlertChecks {
    private static void check(boolean pass, String name) {
        if (!pass) throw new AssertionError(name);
    }

    private static long time(String local) {
        return TradeTiming.timestamp("2026-11-30T" + local + "+08:00");
    }

    private static JSONObject sample(String state, long at) throws Exception {
        return new JSONObject().put("state", state).put("asOf", PhoneMarket.iso(at))
                .put("market", "同期沪深指数与上涨下跌家数。").put("live", true).put("validUntilMs", at + 180000)
                .put("alertable", !"watch".equals(state)).put("sectors", new JSONArray()).put("stocks", new JSONArray());
    }

    static JSONObject reboundLeader(long at) throws Exception {
        long market = at / 60000 * 60000;
        JSONObject result = sample("rebound", market).put("reboundRuleVersion", 4).put("marketConfirmedAtMs", market);
        result.getJSONArray("sectors").put(new JSONObject().put("name", "样例行业").put("code", "BK0001")
                .put("earlyStabilized", true).put("stabilizationFrame","intraday").put("prior20Pct", 6).put("benchmarkPrior20Pct", 3)
                .put("formationFrame","fromHigh").put("formationFrom","2026-11-18").put("priorThrough",PhoneMarket.lastCompletedDay(at))
                .put("formationSectorPct",-8).put("formationBenchmarkPct",2)
                .put("recovery",ReboundRecovery.missing("无足够同轮回落。"))
                .put("participation", BoardParticipationChecks.fixture("BK0001", market, market))
                .put("stabilizedAtMs", market-180000).put("marketConfirmedAtMs", market));
        result.getJSONArray("stocks").put(new JSONObject().put("name", "样例0").put("code", "600000")
                .put("sectorCode", "BK0001").put("leaderQualified", true).put("recovery",ReboundRecovery.missing("未发生可比回落。"))
                .put("leaderEvidence", new JSONObject().put("turnoverState","missing").put("turnoverSampleSize",0)
                        .put("received", 10).put("sampleSize", 9).put("dayRank", 1).put("fiveDayRank", 3).put("amountRank", 2)));
        return result;
    }

    private static JSONObject report() throws Exception {
        return new JSONObject().put("advice", new JSONObject().put("summary", "旧电脑模型建议买入"))
                .put("meta", new JSONObject().put("model", "test").put("historyCount", 4));
    }

    private static void pairedPayoffChecks(long at) throws Exception {
        String code = "601228", symbol = "sh" + code;
        JSONObject buy = new JSONObject().put("code", code).put("side", "买入").put("type", "限价").put("price", 11);
        JSONObject row = new JSONObject().put("f12", code).put("f13", 1).put("f2", 10.5).put("f18", 10).put("f124", at / 1000);
        JSONObject quotes = new JSONObject().put("rc", 0).put("data", new JSONObject().put("total", 1).put("diff", new JSONArray().put(row)));
        JSONArray bars = new JSONArray();
        for (LocalDate day = LocalDate.of(2026, 11, 2); day.isBefore(LocalDate.of(2026, 11, 30)); day = day.plusDays(1)) {
            if (day.getDayOfWeek().getValue() <= 5) bars.put(new JSONArray().put(day.toString()).put(10).put(10).put(17).put(9).put(10000));
        }
        JSONObject daily = new JSONObject().put("code", 0).put("data", new JSONObject().put(symbol, new JSONObject().put("qfqday", bars)));
        JSONObject local = MainActivity.pairedPayoff(buy, quotes, daily, at + 5000);
        check(local.getBoolean("qualified") && local.getDouble("entry") == 11 && local.getDouble("last") == 10.5
                && local.getDouble("ratio") == 3 && code.equals(local.getString("code")), "limit entry distinct from quote, gross R");
        check(!MainActivity.pairedPayoff(buy, quotes, daily, at + 180000).getBoolean("available"), "expired quote");
        row.put("f12", "600008");
        check(!MainActivity.pairedPayoff(buy, quotes, daily, at).getBoolean("available"), "cross-stock quote");
        row.put("f12", code).put("f13", 0);
        check(!MainActivity.pairedPayoff(buy, quotes, daily, at).getBoolean("available"), "wrong exchange");
        row.put("f13", 1).put("f18", 11);
        check(!MainActivity.pairedPayoff(buy, quotes, daily, at).getBoolean("available"), "daily close and quoted previous close mismatch");
        row.put("f18", 10);
        check(!MainActivity.pairedPayoff(buy, quotes, daily, time("11:30:00")).getBoolean("available"), "no lunch buy");
        JSONObject market = new JSONObject(buy.toString()).put("type", "市价");
        check(!MainActivity.pairedPayoff(market, quotes, daily, at).getBoolean("qualified"), "market entry observational");

        JSONObject legacy = report();
        MainActivity.applyPairedPayoff(legacy, buy, local, at);
        check(legacy.getJSONObject("advice").getString("summary").contains("0 股")
                && legacy.getJSONObject("meta").getJSONObject("orderPayoff").getDouble("entry") == 11,
                "old computer cannot approve unverified notebook target even if gross estimate qualifies");
        JSONObject current = report();
        JSONObject paper = new JSONObject(local.toString()).put("target", 16).put("reward", 5).put("ratio", 2.5).put("targetSource", "较低的计划目标");
        current.getJSONObject("meta").put("orderPayoff", paper);
        MainActivity.applyPairedPayoff(current, buy, local, at);
        check(current.getJSONObject("meta").getJSONObject("orderPayoff").getDouble("target") == 16
                && !current.getJSONObject("advice").has("decisionTitle"), "preserve verified lower server target and report");
        current = report(); current.getJSONObject("meta").put("orderPayoff", new JSONObject(paper.toString()).put("target", 14)
                .put("reward", 3).put("ratio", 1.5).put("qualified", false));
        MainActivity.applyPairedPayoff(current, buy, local, at);
        check(current.getJSONObject("advice").getString("summary").contains("0 股"), "lower server target blocks gross R < 2");
        current = report(); current.getJSONObject("meta").put("orderPayoff", paper);
        MainActivity.applyPairedPayoff(current, buy, local, at + 180001);
        check(!current.getJSONObject("meta").getJSONObject("orderPayoff").getBoolean("available")
                && current.getJSONObject("advice").getString("summary").contains("过期"), "discard payoff after slow computer reply");
        JSONObject limited = report(); limited.getJSONObject("meta").put("model", "未调用（电脑规则核对）");
        limited.getJSONObject("advice").put("summary", "已达持仓上限");
        MainActivity.applyPairedPayoff(limited, buy, null, at);
        check(limited.getJSONObject("advice").getString("summary").contains("上限"), "retain hard account limits");
        JSONObject sell = report();
        MainActivity.applyPairedPayoff(sell, new JSONObject(buy.toString()).put("side", "卖出"), null, at);
        check(!sell.getJSONObject("meta").has("orderPayoff"), "sell remains independent");
    }

    public static void main(String[] args) throws Exception {
        for (String hour : new String[]{"09:30:00", "11:29:59", "13:00:00", "14:56:59"})
            check(MarketAlertPolicy.duringTrading(time(hour)), hour);
        for (String hour : new String[]{"09:25:00", "09:29:59", "11:30:00", "12:59:59", "14:57:00", "15:00:00"})
            check(!MarketAlertPolicy.duringTrading(time(hour)), hour);
        check(!MarketAlertPolicy.duringTrading(TradeTiming.timestamp("2026-11-29T10:01:00+08:00")), "Sunday");
        check(!MarketAlertPolicy.duringTrading(TradeTiming.timestamp("2026-10-01T10:01:00+08:00")), "exchange holiday");
        long at = time("10:01:00");
        pairedPayoffChecks(at);
        JSONObject buyIntent = new JSONObject().put("code", "601880").put("side", "买入");
        JSONObject rule = new JSONObject().put("code", "601880").put("state", "block").put("asOf", "2026-11-27")
                .put("summary", "两个窗口均未出现超过门槛的涨幅。");
        JSONObject oldReport = new JSONObject().put("meta", new JSONObject().put("model", "旧电脑"))
                .put("advice", new JSONObject().put("summary", "提交原买单"));
        MainActivity.applyPairedActivity(oldReport, buyIntent, rule, at);
        check(oldReport.getJSONObject("advice").getString("decisionTitle").contains("暂停买入") &&
                !oldReport.toString().contains("提交原买单"), "history block overrides an older computer's buy");
        MainActivity.applyPairedActivity(oldReport, buyIntent, new JSONObject(rule.toString()).put("state", "pass").put("asOf", "2026-11-26"), at);
        check(oldReport.getJSONObject("meta").getJSONObject("activityScreen").getString("state").equals("unknown"), "old history cannot clear hard rule");
        JSONObject sale = new JSONObject().put("meta",new JSONObject()).put("advice",new JSONObject().put("summary","按计划退出"));
        MainActivity.applyPairedActivity(sale, new JSONObject(buyIntent.toString()).put("side","卖出"), rule, at);
        check(!sale.getJSONObject("meta").has("activityScreen") && sale.getJSONObject("advice").getString("summary").equals("按计划退出"), "sale ignores purchase filter");
        JSONObject risk = sample("risk", at);
        check(MarketAlertPolicy.quoteTime(risk) == at, "source time");
        check("risk".equals(MarketAlertPolicy.observedState(risk, at, 0, at + 179999)), "fresh threshold");
        check(MarketAlertPolicy.observedState(risk, at, 0, at + 180000).isEmpty(), "stale");
        check(MarketAlertPolicy.observedState(risk, at, 0, at - 1).isEmpty(), "future");
        check(MarketAlertPolicy.observedState(risk, at, at, at).isEmpty(), "repeated timestamp");
        check(MarketAlertPolicy.observedState(risk, at, at+1, at+9).isEmpty(), "out of order");
        check(MarketAlertPolicy.observedState(sample("risk", time("11:29:59")), time("11:29:59"), 0, time("11:30:00")).isEmpty(), "lunch");
        check(MarketAlertPolicy.observedState(sample("risk", at).put("validUntilMs", at + 500), at, 0, at + 500).isEmpty(), "breadth expired first");
        check(MarketAlertPolicy.observedState(sample("risk", at).put("alertable", false), at, 0, at).isEmpty(), "unconfirmed risk");
        check(MarketAlertPolicy.observedState(sample("watch", at).put("live", false), at, 0, at).isEmpty(), "cached watch cannot re-arm");
        check(MarketAlertPolicy.observedState(sample("unavailable", at), at, 0, at).isEmpty(), "outage cannot re-arm");
        check("watch".equals(MarketAlertPolicy.observedState(sample("watch", at), at, 0, at)), "only credible watch re-arms");
        check(!MarketAlertPolicy.shouldNotify("risk", "risk", at, at-60000) && !MarketAlertPolicy.shouldNotify("watch", "risk", at, at-60000)
                && MarketAlertPolicy.shouldNotify("risk", "watch", at, at-60000)
                && MarketAlertPolicy.shouldNotify("rebound", "risk", at, at-60000), "notify once on transition");
        check(MarketAlertPolicy.shouldNotify("risk", "risk", at, TradeTiming.timestamp("2026-11-27T14:52:00+08:00")), "new day's first signal");
        long beforeClose = time("14:56:20");
        check(MarketAlertPolicy.expiresAt(sample("rebound", beforeClose), beforeClose) == time("14:57:00"), "notification expires at closing auction");
        check(MarketAlertPolicy.notificationText(risk).equals("10:01 暂停新增，优先复核触发退出条件或持续弱于板块的持仓。"), "risk action shown on phone");
        JSONObject publicFeed = sample("rebound", at);
        publicFeed.put("holdings", "银行卡或持仓不得出现在通知");
        check(MarketAlertPolicy.notificationText(publicFeed).contains("本轮暂无合格个股"), "no invented stock");
        publicFeed.getJSONArray("sectors").put(new JSONObject().put("name", "样例行业"));
        for (int i = 0; i < 3; i++) publicFeed.getJSONArray("stocks").put(new JSONObject()
                .put("name", "样例" + i).put("code", "60000" + i).put("sector", "样例行业"));
        check(!MarketAlertPolicy.notificationText(publicFeed).contains("样例"), "legacy names cannot be reused as rebound leaders");
        publicFeed = reboundLeader(at);
        String withLeaders = MarketAlertPolicy.notificationState("rebound", publicFeed, "rebound", at, at-60000);
        check(MarketAlertPolicy.shouldNotify(withLeaders, "rebound", at, at-60000), "the first confirmed leader prompts a follow-up after a market-only rebound");
        String emptyAgain = MarketAlertPolicy.notificationState("rebound", sample("rebound",at), withLeaders, at+60000, at);
        check(!MarketAlertPolicy.shouldNotify(emptyAgain,withLeaders,at+60000,at), "temporarily empty scans do not re-arm the first-leader alert");
        JSONObject firstLeader = publicFeed.getJSONArray("stocks").getJSONObject(0);
        publicFeed.getJSONArray("stocks").put(new JSONObject(firstLeader.toString()).put("code","600002").put("name","错配").put("sectorCode","BK2222"))
                .put(new JSONObject(firstLeader.toString()).put("code","600001").put("name","样例1"))
                .put(new JSONObject(firstLeader.toString()).put("code","600003").put("name","样例2"));
        String notification = MarketAlertPolicy.notificationText(publicFeed);
        check(notification.contains("样例行业") && notification.contains("样例0 600000") && notification.contains("样例1 600001")
                && !notification.contains("错配") && !notification.contains("样例2") && !notification.contains("银行卡"), "only two eligible public names and codes");

        JSONObject buy = new JSONObject().put("side", "买入"), response = report();
        MainActivity.applyPairedRadar(response, buy, risk, at);
        check(response.getJSONObject("advice").getString("summary").contains("0%"), "old server cannot approve risk buy");
        check("risk".equals(response.getJSONObject("meta").getJSONObject("marketRadar").getString("state")), "complete radar in journal input");
        JSONObject rebound = sample("rebound", at);
        rebound.getJSONArray("stocks").put("候选");
        response = report();
        MainActivity.applyPairedRadar(response, buy, rebound, at + 180000);
        JSONObject stale = response.getJSONObject("meta").getJSONObject("marketRadar");
        check(stale.getBoolean("expired") && stale.getJSONArray("stocks").length() == 0
                && response.getJSONObject("advice").getString("summary").contains("过期"), "late report drops old picks and buy recommendation");
        response = report();
        MainActivity.applyPairedRadar(response, buyIntent, publicFeed, at);
        JSONObject advice = response.getJSONObject("advice");
        check(advice.getString("summary").contains("0 股") && !advice.toString().contains("旧电脑模型")
                        && advice.getJSONObject("rotation").getString("summary").contains("样例行业的样例0（600000）"),
                "a previous paired server cannot approve a different symbol during the rebound");
        MainActivity.applyPairedActivity(response,buyIntent,rule,at);
        check(response.getJSONObject("advice").getJSONObject("rotation").getJSONArray("alternatives").length()==2,
                "the activity exclusion retains the verified replacement list");
        JSONObject wire = ModelEvidence.marketRadar(publicFeed,"600003",true);
        check(wire.getJSONArray("stocks").length()==3 && wire.toString().contains("600003") && !wire.toString().contains("错配")
                && wire.getJSONArray("sectors").getJSONObject(0).getJSONObject("participation").has("confirmationAsOfMs"),
                "the paired payload carries the matching stock plus the leading two distinct alternatives with board evidence");
        response = report();
        MainActivity.applyPairedRadar(response, new JSONObject().put("side", "买入").put("code","600000"), publicFeed, at);
        check(!response.getJSONObject("advice").has("decisionTitle"), "same qualified symbol proceeds to separate ticket checks");
        response = report();
        response.getJSONObject("meta").put("model", "未调用（电脑规则核对）").put("marketRadar", risk);
        response.getJSONObject("advice").put("summary", "风险和金额上限已限制本单");
        MainActivity.applyPairedRadar(response, buy, risk, at);
        check(response.getJSONObject("advice").getString("summary").contains("金额上限"), "new server constraints retained");
        response = report();
        MainActivity.applyPairedRadar(response, new JSONObject().put("side", "卖出"), risk, at);
        check(!response.getJSONObject("advice").has("decisionTitle"), "exit remains independently reviewed");
        System.out.println("MarketAlertChecks passed");
    }
}
