package cn.jiaoyijiancha.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Period-scoped trading operation analyzer & style corrector (按天 / 按周 / 按月 / 全部).
 * Provides deterministic local behavioral diagnostics and optional GPT deep review
 * using only desensitized fills and decision records inside the selected period.
 */
final class JournalCoach {
    private JournalCoach() {}

    static JSONObject localDiagnosis(String mode, String periodLabel, JSONObject overview, JSONArray decisions)
            throws JSONException {
        return localDiagnosis(mode, periodLabel, overview, decisions, null);
    }

    static JSONObject localDiagnosis(String mode, String periodLabel, JSONObject overview,
                                     JSONArray decisions, JSONObject decisionSummary)
            throws JSONException {
        String scope = "day".equals(mode) ? "本日" : "week".equals(mode) ? "本周" : "month".equals(mode) ? "本月" : "累计";
        JSONObject act = overview == null ? null : overview.optJSONObject("activity");
        JSONObject beh = overview == null ? null : overview.optJSONObject("behavior");
        int buyFills = act == null ? 0 : act.optInt("buyFills");
        int sellFills = act == null ? 0 : act.optInt("sellFills");
        int totalFills = buyFills + sellFills;
        int stockCount = act == null ? 0 : act.optInt("stockCount");
        JSONObject coverage = overview == null ? null : overview.optJSONObject("coverage");
        boolean periodCovered = coverage != null && "covered".equals(coverage.optString("rangeState"));
        String coverageDetail = coverage == null ? "缺少可核实的本期成交来源。" : coverage.optString("detail");

        int decisionTotal = 0, ignoredHold = 0, disciplinedSkip = 0, executedOk = 0, pendingExec = 0;
        List<String> ignoredCodes = new ArrayList<>();
        if (decisionSummary == null || !decisionSummary.has("ignoredHold")) {
            DecisionJournal.Discipline checked = new DecisionJournal.Discipline();
            for (int i = 0; decisions != null && i < decisions.length(); i++) {
                JSONObject row = decisions.optJSONObject(i);
                if (row == null) continue;
                decisionTotal++;
                checked.add(row);
                if ("待核对".equals(row.optString("execution", "待核对"))) pendingExec++;
            }
            decisionSummary = checked.write(new JSONObject().put("total", decisionTotal).put("pendingCount", pendingExec));
        }
        boolean verifiedSummary = decisionSummary.has("unverifiedExecution");
        int overLimit = decisionSummary.optInt("overLimit"), invalidTiming = decisionSummary.optInt("invalidTiming");
        int unverified = verifiedSummary ? decisionSummary.optInt("unverifiedExecution") : decisionSummary.optInt("executedOk");
        decisionTotal = decisionSummary.optInt("total");
        ignoredHold = decisionSummary.optInt("ignoredHold");
        disciplinedSkip = decisionSummary.optInt("disciplinedSkip");
        executedOk = verifiedSummary ? decisionSummary.optInt("executedOk") : 0;
        pendingExec = decisionSummary.optInt("pendingCount");
        JSONArray rawCodes = decisionSummary.optJSONArray("ignoredCodes");
        for (int i = 0; rawCodes != null && i < rawCodes.length(); i++) {
            String c = rawCodes.optString(i);
            if (!c.isEmpty()) ignoredCodes.add(c);
        }

        List<String> findings = new ArrayList<>();
        List<String> corrections = new ArrayList<>();
        String level = "good"; // good | warn | alert
        int judgedCount = ignoredHold + disciplinedSkip + executedOk + overLimit + invalidTiming;
        Integer disciplinePct = judgedCount > 0
                ? (int) Math.round(100.0 * (disciplinedSkip + executedOk) / judgedCount) : null;

        if (totalFills == 0 && decisionTotal == 0) {
            String headline = periodCovered ? scope + "账本无 A 股成交记录" : scope + "成交待核";
            findings.add(coverageDetail);
            if (periodCovered) findings.add("本机没有该期间的委托核对记录。");
            JSONObject metrics = new JSONObject()
                    .put("tiltState", "unknown")
                    .put("tiltLabel", "证据不足")
                    .put("disciplinePct", JSONObject.NULL)
                    .put("judgedCount", 0)
                    .put("profitFactor", JSONObject.NULL)
                    .put("expectancyYuan", JSONObject.NULL)
                    .put("winRatePct", JSONObject.NULL)
                    .put("currentLossStreak", JSONObject.NULL)
                    .put("maxLossStreak", JSONObject.NULL)
                    .put("worstSlot", "");
            return pack(scope, "neutral", headline, findings, corrections, metrics);
        }
        if (!periodCovered && coverage != null) findings.add(coverageDetail);

        // 1. Check rule-breaking execution (知行不一)
        if (ignoredHold > 0) {
            level = "alert";
            String names = ignoredCodes.isEmpty() ? "" : "（" + join(ignoredCodes) + "）";
            findings.add("发现 " + ignoredHold + " 笔逆纪律成交" + names + "：核对时因风险、时机或条件未达标建议暂缓（0 股），但实际仍执行下单。");
            corrections.add("修正知行不一：凡检查项出现红灯（大盘风险、盈亏比不足 2∶1、乖离过高或非交易确认窗口），必须先撤单等待下一根完整 5 分钟或次日回踩确认。");
        }
        if (disciplinedSkip > 0) {
            findings.add("主动放弃了 " + disciplinedSkip + " 笔条件未达标的计划委托（标记未成交），有效过滤了冲动交易。");
        }
        if (overLimit > 0 || invalidTiming > 0) {
            level = "alert";
            if (overLimit > 0) findings.add(overLimit + " 笔实际成交股数超过当时建议上限。");
            if (invalidTiming > 0) findings.add(invalidTiming + " 笔在原建议有效时机以外成交。");
        }
        if (unverified > 0) findings.add(unverified + " 笔已标成交，股数、建议或有效时机待核，已排除在纪律比例之外。");
        int uncertainDays = beh == null ? 0 : beh.optInt("uncertainSequenceDays");
        if (uncertainDays > 0) findings.add(uncertainDays + " 天的同日部分成交先后待核，补仓、追回与连亏只计可确认部分。");

        // 2. Check overtrading / fragmentation (高频与分散)
        int sameDayT = beh == null ? 0 : beh.optInt("sameDayRoundTrips");
        int rebuyHigh = beh == null ? 0 : beh.optInt("rebuyHigherCount");
        int downAdds = beh == null ? 0 : beh.optInt("downAddCount");
        int maxDaily = beh == null ? 0 : beh.optInt("maxDailyFills");
        int curLossStreak = beh == null ? 0 : beh.optInt("currentLossStreak");
        int maxLossStreak = beh == null ? 0 : beh.optInt("maxLossStreak");
        int revengeBuys = beh == null ? 0 : beh.optInt("revengeBuyCount");

        boolean overDay = "day".equals(mode) && totalFills >= 4;
        boolean overWeek = "week".equals(mode) && (totalFills >= 10 || stockCount >= 5);
        boolean overOther = ("month".equals(mode) && totalFills >= 30) || (!"day".equals(mode) && maxDaily >= 5);
        if (overDay || overWeek || overOther) {
            if (!"alert".equals(level)) level = "warn";
            findings.add(scope + "共成交 " + totalFills + " 笔（买 " + buyFills + " / 卖 " + sellFills + "，涉及 " + stockCount
                    + " 只股票" + (maxDaily >= 4 ? "，单日最高 " + maxDaily + " 笔" : "") + "），出手频次偏高、注意力易分散。");
            corrections.add("收缩出击频率：单日新开仓控制在 1 笔以内，同时持仓不超过 2–3 只主线强势股，砍掉杂毛试错单。");
        } else if (totalFills > 0) {
            findings.add(scope + "实际成交 " + totalFills + " 笔（买 " + buyFills + " 笔、卖 " + sellFills + " 笔，涉及 " + stockCount + " 只标的），交易频次可控。");
        }

        // 3. Same-day T / chasing higher after selling
        if (sameDayT > 0 || rebuyHigh > 0) {
            if (!"alert".equals(level)) level = "warn";
            if (sameDayT > 0) findings.add("出现 " + sameDayT + " 次同股同日既买又卖，容易在盘中分时波动里反复损耗手续费与心态。");
            if (rebuyHigh > 0) findings.add("出现 " + rebuyHigh + " 次卖出后以更高价格追回同一股票，属于典型「卖飞后情绪化追高」。");
            corrections.add("减少盘中随意做 T 与卖后立刻追回：卖出前先区分「触发破位止损」还是「止盈减仓」；止损离场后未重新站稳 5 日线绝不买回。");
        }

        // 4. Averaging down into losers & Revenge sizing & Loss streaks (Edgewonk Tiltmeter)
        if (downAdds > 0) {
            level = "alert";
            findings.add("检测到 " + downAdds + " 次同股低于前次买价继续补仓，存在下跌途中摊平成本的逆势扛单倾向。");
            corrections.add("严禁亏损加仓摊平：买入后若跌破近 5 日低点或预设止损位应直接认错减仓，加仓权只留给已脱离成本区的盈利底仓。");
        }
        if (revengeBuys > 0) {
            level = "alert";
            findings.add("检测到 " + revengeBuys + " 次当日亏损卖出后随即放大金额重仓买回或新开仓，存在「报复性加码翻本」倾向。");
            corrections.add("禁止止损当日扩仓翻本：当日一旦发生止损平仓，剩余时段锁死单笔上限（不超过前笔卖出额），把翻本冲动隔离到盘后复盘。");
        }
        if (curLossStreak >= 3 || maxLossStreak >= 3) {
            if (curLossStreak >= 3) level = "alert";
            else if (!"alert".equals(level)) level = "warn";
            findings.add(curLossStreak >= 3
                    ? "当前已连续亏损卖出 " + curLossStreak + " 笔，处于连亏上头高压区，极易诱发变形追单。"
                    : scope + "曾出现连续 " + maxLossStreak + " 笔亏损卖出，连亏阶段回撤集中放大。");
            corrections.add("启动连亏熔断保护：连亏达 3 笔后，下一笔仓位与单笔亏损预算强制减半（或主动停手休整 1 个交易日），待首笔盈利确认后再恢复常规仓位。");
        }

        // 5. Time-of-day attribution leak (TraderSync slot analysis)
        String worstSlot = "";
        JSONObject slots = beh == null ? null : beh.optJSONObject("timeSlots");
        if (slots != null) {
            JSONObject open = slots.optJSONObject("open");
            JSONObject mid = slots.optJSONObject("mid");
            JSONObject close = slots.optJSONObject("close");
            double openNet = open != null && !open.isNull("netYuan") ? open.optDouble("netYuan", 0) : 0;
            double midNet = mid != null && !mid.isNull("netYuan") ? mid.optDouble("netYuan", 0) : 0;
            double closeNet = close != null && !close.isNull("netYuan") ? close.optDouble("netYuan", 0) : 0;
            if (openNet < 0 && openNet <= midNet && openNet <= closeNet) worstSlot = "早盘 09:30-10:00";
            else if (midNet < 0 && midNet <= openNet && midNet <= closeNet) worstSlot = "盘中 10:00-14:30";
            else if (closeNet < 0 && closeNet <= openNet && closeNet <= midNet) worstSlot = "尾盘 14:30-15:00";

            int openFills = open == null ? 0 : open.optInt("fills");
            int openWins = open == null ? 0 : open.optInt("wins");
            int openLosses = open == null ? 0 : open.optInt("losses");
            if (openFills >= 2 && openLosses > openWins && openNet < 0) {
                if (!"alert".equals(level)) level = "warn";
                findings.add(String.format(Locale.CHINA,
                        "早盘前 30 分钟（09:30–10:00）成交 %d 笔，已核验卖出 %d 盈 %d 亏（净 %+.2f 元），是%s主要亏损泄漏时段。",
                        openFills, openWins, openLosses, openNet, scope));
                corrections.add("封堵早盘冲动泄漏：09:30–10:00 波动最剧烈，仅处理预设止损/止盈单，新开仓推迟至 10:00 均价线走稳或 14:35 尾盘确认后再执行。");
            } else if (close != null && close.optInt("wins") >= 2 && close.optInt("wins") > close.optInt("losses") && closeNet > 0) {
                findings.add(String.format(Locale.CHINA,
                        "尾盘确认窗口（14:30–15:00）已核验卖出 %d 盈 %d 亏（净 +%.2f 元），尾盘决策胜率与稳定性较好。",
                        close.optInt("wins"), close.optInt("losses"), closeNet));
            }
        }

        // 6. Realized win/loss payoff asymmetry, Profit Factor & Mathematical Expectancy (TradeZella)
        int covered = overview == null ? 0 : overview.optInt("coveredFills");
        Object pfObj = beh != null && !beh.isNull("profitFactor") ? beh.opt("profitFactor") : JSONObject.NULL;
        Object expObj = beh != null && !beh.isNull("expectancyYuan") ? beh.opt("expectancyYuan") : JSONObject.NULL;
        Object wrObj = beh != null && !beh.isNull("winRatePct") ? beh.opt("winRatePct") : JSONObject.NULL;
        if (covered > 0 && overview != null && !overview.isNull("netYuan")) {
            int wins = overview.optInt("winningFills"), losses = overview.optInt("losingFills");
            double net = overview.optDouble("netYuan");
            double gp = overview.optDouble("grossProfitYuan", 0), gl = overview.optDouble("grossLossYuan", 0);
            double avgWin = wins > 0 ? gp / wins : 0, avgLoss = losses > 0 ? gl / losses : 0;
            String pfNote = pfObj != JSONObject.NULL && expObj != JSONObject.NULL
                    ? String.format(Locale.CHINA, "（盈亏因子 %.2f · 单笔期望 %+.2f 元）", ((Number) pfObj).doubleValue(), ((Number) expObj).doubleValue())
                    : expObj != JSONObject.NULL
                    ? String.format(Locale.CHINA, "（单笔期望 %+.2f 元）", ((Number) expObj).doubleValue()) : "";
            if (wins > 0 && losses > 0 && avgLoss > avgWin * 1.15) {
                if (!"alert".equals(level)) level = "warn";
                findings.add(String.format(Locale.CHINA, "已核验卖出均盈 %.2f 元、均亏 %.2f 元%s，单笔亏损大于单笔盈利（赚小亏大）。", avgWin, avgLoss, pfNote));
                corrections.add("扭转盈亏不对称：下单前把单笔止损严格锁在 ≤8%（结合亏损预算算股数），盈利单未跌破 5 日线或分时均价前让利润奔跑。");
            } else if (losses > wins && losses >= 2) {
                if (!"alert".equals(level)) level = "warn";
                findings.add(String.format(Locale.CHINA, "%s已核验卖出 %d 盈 %d 亏，净盈亏 %+.2f 元%s，短线胜率偏低。", scope, wins, losses, net, pfNote));
                corrections.add("提高买点标准：暂停左侧抄底与高位追涨（BIAS5 > 5% 不追），优先从「VCP口袋支点 / 多头缩量回踩」且盈亏比 ≥2∶1 的候选中选买点。");
            } else if (net > 0) {
                findings.add(String.format(Locale.CHINA, "%s已核验卖出 %d 笔（%d 盈 %d 亏），已实现净盈利 +%.2f 元%s。", scope, covered, wins, losses, net, pfNote));
            }
        }

        if (pendingExec > 0) {
            corrections.add("尚有 " + pendingExec + " 笔委托建议未标记实际成交结果，请在下方逐笔记录中选择「已成交 / 未成交」，便于精准追踪知行合一率。");
        }
        if (corrections.isEmpty() && judgedCount > 0 && "good".equals(level)) {
            corrections.add("继续保持当前节奏：坚持盘后选股定观察池、盘中等企稳确认后再按限价与亏损预算分步执行。");
        }

        String tiltState;
        String tiltLabel;
        if (curLossStreak >= 3 || revengeBuys > 0 || ignoredHold >= 2 || (downAdds > 0 && curLossStreak >= 2)) {
            tiltState = "tilt";
            tiltLabel = "上头预警·建议熔断";
            level = "alert";
        } else if (ignoredHold == 1 || overLimit > 0 || invalidTiming > 0 || downAdds > 0 || maxLossStreak >= 3 || rebuyHigh > 0 || sameDayT >= 2 || overDay || overWeek || overOther) {
            tiltState = "caution";
            tiltLabel = "轻度急躁·注意节奏";
        } else if (judgedCount == 0 && "good".equals(level)) {
            tiltState = "unknown";
            tiltLabel = "证据不足";
            level = "neutral";
        } else {
            tiltState = "calm";
            tiltLabel = "冷静受控";
        }

        JSONObject metrics = new JSONObject()
                .put("tiltState", tiltState)
                .put("tiltLabel", tiltLabel)
                .put("disciplinePct", disciplinePct != null ? disciplinePct : JSONObject.NULL)
                .put("judgedCount", judgedCount)
                .put("profitFactor", pfObj)
                .put("expectancyYuan", expObj)
                .put("winRatePct", wrObj)
                .put("currentLossStreak", curLossStreak)
                .put("maxLossStreak", maxLossStreak)
                .put("worstSlot", worstSlot);

        String headline = "neutral".equals(level) ? scope + "成交与委托执行情况待核"
                : "alert".equals(level) ? scope + "操作存在明显纪律偏差，建议立即修正"
                : "warn".equals(level) ? scope + "操作有可优化项，注意控制节奏与盈亏比"
                : scope + "操作节奏稳健，纪律执行良好";
        return pack(scope, level, headline, findings, corrections, metrics);
    }

    private static JSONObject pack(String scope, String level, String headline,
                                   List<String> findings, List<String> corrections, JSONObject metrics) throws JSONException {
        JSONArray f = new JSONArray(), c = new JSONArray();
        for (String s : findings) f.put(s);
        for (String s : corrections) c.put(s);
        return new JSONObject().put("scope", scope).put("level", level)
                .put("headline", headline).put("findings", f).put("corrections", c)
                .put("metrics", metrics);
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    static JSONObject body(JSONObject periodContext, String model) throws JSONException {
        boolean advanced = PhoneAdvice.ADVANCED_MODEL.equals(model);
        JSONObject props = new JSONObject()
                .put("headline", new JSONObject().put("type", "string"))
                .put("diagnosis", new JSONObject().put("type", "string"))
                .put("corrections", new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string")))
                .put("nextRule", new JSONObject().put("type", "string"));
        JSONObject schema = new JSONObject().put("type", "object").put("additionalProperties", false)
                .put("required", new JSONArray().put("headline").put("diagnosis").put("corrections").put("nextRule"))
                .put("properties", props);
        JSONObject format = new JSONObject().put("type", "json_schema").put("name", "period_trade_coach")
                .put("strict", true).put("schema", schema);
        String instructions = "你是专注A股交易纪律纠偏的复盘教练。仅根据给出的所选周期（单日/单周/单月/全部）真实成交记录与委托核对记录，"
                + "rangeState表明成交来源覆盖范围，covered仅表示查询覆盖。交易数量取已入账记录，缺少流水不能推断空仓、零成交或纪律表现。"
                + "当tradesSampled为true时，trades仅展示最近成交样本，全周期总笔数与统计以activity和behavior为准。"
                + "委托quantity是原拟委托股数，fillShares和fillTiming才是用户核对的实际成交证据；纪律只按decisionSummary中已核实的分类判读，unverifiedExecution不可算作遵守。uncertainSequenceDays表示当日成交先后待核。"
                + "对该周期的操作进行复盘诊断并给出具体修正方案。严禁跨周期泛泛而谈，严禁编造未提供的行情、价格或持仓。"
                + "输出简体中文JSON："
                + "headline（25字内一句话核心定性）；"
                + "diagnosis（120字内指出该周期买卖时机、仓位频次、止盈止损或知行不一的具体问题，引用具体代码与日期）；"
                + "corrections（2至4条可落地的操作修正动作，每条不超过60字）；"
                + "nextRule（下一交易时段必须执行的1条硬性铁律，不超过50字）。";
        return new JSONObject().put("model", model).put("store", false)
                .put("instructions", instructions)
                .put("input", periodContext.toString())
                .put("reasoning", new JSONObject().put("effort", advanced ? "medium" : "none"))
                .put("text", new JSONObject().put("format", format))
                .put("max_output_tokens", advanced ? 2200 : 900);
    }

    static JSONObject parse(JSONObject response) throws JSONException {
        JSONObject out = PhoneAdvice.outputObject(response);
        String headline = out.optString("headline").trim();
        String diagnosis = out.optString("diagnosis").trim();
        String nextRule = out.optString("nextRule").trim();
        JSONArray rawCorr = out.optJSONArray("corrections");
        if (headline.isEmpty() || diagnosis.isEmpty() || nextRule.isEmpty() || rawCorr == null || rawCorr.length() == 0)
            throw new JSONException("复盘回复字段缺失");
        JSONArray clean = new JSONArray();
        for (int i = 0; i < Math.min(5, rawCorr.length()); i++) {
            String item = rawCorr.optString(i).trim();
            if (!item.isEmpty()) clean.put(item);
        }
        if (clean.length() == 0) throw new JSONException("复盘建议为空");
        return new JSONObject().put("headline", headline).put("diagnosis", diagnosis)
                .put("corrections", clean).put("nextRule", nextRule);
    }
}
