package cn.jiaoyijiancha.app;

import org.json.JSONException;
import org.json.JSONObject;

/** Combines the market clock, local position rules and the model's bounded decision. */
final class TradeStrategy {
    private static final String STAGED = "按条件分步执行";
    private static final String EXIT = "核对退出计划与可卖数量";
    private static final String WAIT = "核对后再决定";
    static final String REVIEW_HOLDINGS = "如有持仓，先核对券商显示的可卖股数、持仓集中度和原定退出条件，再决定是否分批降低风险。";

    private TradeStrategy() {}

    static void prepare(JSONObject input, JSONObject options) throws JSONException {
        input.remove("strategyHold");
        JSONObject order = input.getJSONObject("order"), limits = input.optJSONObject("limits");
        JSONObject timing = TradeTiming.assess(input);
        input.put("tradeTiming", timing);
        JSONObject payoff = orderPayoff(input);
        input.put("orderPayoff", payoff);
        JSONObject terms = new JSONObject().put("availableCash", order.opt("availableCashYuan"))
                .put("invalidationPrice", payoff == null ? null : payoff.opt("stop"))
                .put("trialCapPct", PositionSizing.buyCapPct(input));
        if (limits != null) terms.put("lossBudget", limits.opt("lossBudget"));
        input.put("strategyTerms", terms);
        boolean buy = "买入".equals(order.optString("side"));
        boolean sell = "卖出".equals(order.optString("side"));
        String independentHold = buy ? entryHold(input) : "";
        if (!independentHold.isEmpty()) {
            java.util.Iterator<String> old = options.keys();
            while (old.hasNext()) { old.next(); old.remove(); }
            options.put(WAIT, independentHold + " 本次暂不新增（0%）。");
            input.put("strategyHold", independentHold)
                    .put("quantityCandidate", TradeQuantity.assess(input, true, false));
            return;
        }
        boolean timed = buy ? timing.optBoolean("buyReady") : sell && timing.optBoolean("sellReady");
        boolean exit = options.has(EXIT) && "按已触发的退出计划核对".equals(PositionSizing.decisionTitle(input, EXIT));
        boolean allowed = timed && (options.has(STAGED) || exit);
        JSONObject quantity = TradeQuantity.assess(input, buy, allowed);
        input.put("quantityCandidate", quantity);
        String hold = "";
        if (buy && allowed && (payoff == null || !payoff.optBoolean("qualified") || payoff.optBoolean("observationOnly"))) {
            hold = payoff == null ? "待核实本单的收益风险比。" : payoff.optString("observationOnlyReason", payoff.optString("summary"));
        }
        if ("blocked".equals(quantity.optString("status")) && allowed) hold = quantity.getString("text");
        if ((!timed || !hold.isEmpty()) && options.has(STAGED)) {
            options.remove(STAGED);
            String why = hold.isEmpty() ? timing.getString("timing") : hold;
            options.put(WAIT, why + (buy ? " 本次暂不新增（0%）。" : " 本次暂不按原单卖出。"));
        }
        if (!hold.isEmpty()) input.put("strategyHold", hold);
    }

    static boolean marketRisk(JSONObject input) {
        JSONObject radar = input.optJSONObject("marketRadar");
        return radar != null && "risk".equals(radar.optString("state"));
    }

    static String entryHold(JSONObject input) {
        if (marketRisk(input)) return "独立市场扫描提示大盘风险，暂停原买单。";
        JSONObject radar = input.optJSONObject("marketRadar");
        if (radar != null && radar.optBoolean("expired")) return "市场扫描已经过期，更新大盘行情后重新核对。";
        String activity = activityHold(input);
        if (!activity.isEmpty()) return activity;
        return ReboundCandidates.missing(radar, input.optJSONObject("order")) ? ReboundCandidates.HOLD : "";
    }

    static String activityHold(JSONObject input) {
        JSONObject order = input.optJSONObject("order");
        if (order == null || !"买入".equals(order.optString("side"))) return "";
        String code = order.optString("code");
        String state = activityState(input, code);
        if ("pass".equals(state)) return "";
        if ("block".equals(state)) return code + " 触发你的买入排除规则。近6个月无单日收盘涨幅超过8%，近2个月也无超过5%的交易日。";
        return code + " 的双窗口收盘涨幅记录待核实，按你的买入规则暂不新开仓或加仓。";
    }

    private static String activityState(JSONObject input, String code) {
        JSONObject activity = input.optJSONObject("activityScreen"), quote = input.optJSONObject("market");
        long at = quote == null ? -1 : TradeTiming.timestamp(quote.optString("asOf"));
        if (activity != null && at > 0 && code.equals(quote.optString("code")) && code.equals(activity.optString("code"))
                && PhoneMarket.lastCompletedDay(at).equals(activity.optString("asOf"))) return activity.optString("state","unknown");
        return "unknown";
    }

    private static JSONObject orderPayoff(JSONObject input) throws JSONException {
        JSONObject order = input.getJSONObject("order");
        String side = order.optString("side"), code = order.optString("code");
        if ("卖出".equals(side)) return null;
        if (!"买入".equals(side)) return new JSONObject().put("available",false).put("qualified",false)
                .put("summary","先确认委托方向，再核对买入收益与风险。");
        JSONObject market = input.optJSONObject("market"), trends = input.optJSONObject("trends");
        JSONObject stock = trends == null ? null : trends.optJSONObject("stock");
        long quoteAt = market == null ? -1 : TradeTiming.timestamp(market.optString("asOf"));
        boolean matched = market != null && code.equals(market.optString("code")) && market.optBoolean("usableForReview") && quoteAt > 0;
        JSONObject levels = matched && stock != null && stock.optBoolean("available") && code.equals(stock.optString("code"))
                ? stock.optJSONObject("payoffLevels") : null;
        if (levels != null && (!stock.optString("asOf").equals(levels.optString("asOf"))
                || !PhoneMarket.lastCompletedDay(quoteAt).equals(levels.optString("asOf")))) levels = null;
        JSONObject notes = input.optJSONObject("stockNotes");
        JSONObject plan = notes != null && code.equals(notes.optString("code")) ? notes.optJSONObject("plan") : null;
        double target = plan == null ? Double.NaN : plan.optDouble("计划卖出价");
        boolean limit = "限价".equals(order.optString("type"));
        double entry = "市价".equals(order.optString("type")) ? Double.NaN : order.optDouble("price");
        boolean priced = entry > 0 && !Double.isInfinite(entry);
        if (!priced && matched) entry = market.optDouble("last");
        JSONObject payoff = ScreenerPayoff.fromLevels(levels, entry, target);
        payoff.put("priceBasis", priced ? (limit ? "委托限价" : "截图输入价，委托类型待核对") : "行情观察价")
                .put("priceAsOf", matched ? market.optString("asOf") : null).put("observationOnly", !limit || !priced);
        if (!limit || !priced) payoff.put("observationOnlyReason","按可核实价格作情景观察，先确认可控制入场价格的限价委托再核对股数。");
        return payoff;
    }

    static JSONObject decision(JSONObject input, String choice) throws JSONException {
        JSONObject timing = input.getJSONObject("tradeTiming"), order = input.getJSONObject("order");
        boolean buy = "买入".equals(order.optString("side")), sell = "卖出".equals(order.optString("side"));
        String localTitle = PositionSizing.decisionTitle(input, choice);
        boolean timed = buy ? timing.optBoolean("buyReady") : sell && timing.optBoolean("sellReady");
        boolean exit = EXIT.equals(choice) && "按已触发的退出计划核对".equals(localTitle);
        boolean active = timed && (STAGED.equals(choice) || exit) && !input.has("strategyHold");
        JSONObject qty = active ? input.getJSONObject("quantityCandidate") : TradeQuantity.assess(input, buy, false);
        String status = qty.optString("status");
        String title = localTitle, when = timing.getString("timing"), quantity = qty.getString("text");
        if (!buy && !sell) {
            title = "先确认买卖方向";
            quantity = "方向待核对，当前无法给出股数。";
        } else if (!active && timed && (localTitle.contains("暂缓") || WAIT.equals(choice) || input.has("strategyHold"))) {
            when = "本次先不提交。当前约束解除或出现下一根完整五分钟行情后，再用新报价复核。";
        } else if (!active && timed) {
            when = "先核对本单限制，委托调整后再以最新报价复核。";
        }
        if (active) {
            if ("conditional".equals(status)) title = buy ? "可按条件试买" : exit ? "按已触发的计划卖出" : "可按条件减仓";
            else if ("pending".equals(status)) title = buy ? "入场情景达标，股数待核对" : "达到卖出条件，股数待核对";
            else title = buy ? "本次暂缓买入" : "本次暂缓卖出";
        } else if (exit && !timed) title = "退出条件已触发，等待可交易时段";
        else if (input.has("strategyHold")) title = buy ? "本次暂缓买入" : "本次暂缓卖出";
        else if (sell && !timed && !exit && (WAIT.equals(choice) && localTitle.startsWith("暂缓"))) title = "本次暂缓卖出";
        if (input.has("strategyHold")) when = input.getString("strategyHold") + " 调整后用新报价复核。";
        String activity = buy ? activityHold(input) : "";
        if (buy && marketRisk(input)) when = "等独立市场风险信号解除，再用同一时段的指数、板块和个股量价重新核对。";
        else if (!activity.isEmpty() && activity.equals(input.optString("strategyHold"))) {
            title = "block".equals(activityState(input, order.optString("code"))) ? "排除买入及加仓" : "历史待核实，暂不买入";
            when = activity + "等后续交易日收盘达到条件或缺失历史补齐后重新核对。";
        }
        JSONObject payoff = input.optJSONObject("orderPayoff");
        JSONObject rotation = ReboundCandidates.rotation(input.optJSONObject("marketRadar"), order);
        OrderComparison.holdingContext(rotation,input.optJSONObject("orderComparison"));
        JSONObject notes = input.optJSONObject("stockNotes");
        if (rotation != null && !"flat".equals(rotation.optString("holdingState")) && notes != null
                && order.optString("code").equals(notes.optString("code")) && notes.optJSONObject("plan") != null) {
            String restriction = notes.optJSONObject("plan").optString("手记操作状态");
            if ("锁仓".equals(restriction) || "停卖".equals(restriction))
                rotation.put("holdingPlan","同股笔记标有“" + restriction + "”。若持有原股，核实限制解除、退出条件和可卖股数后再评估换出。");
        }
        if (rotation != null && ReboundCandidates.HOLD.equals(input.optString("strategyHold"))) {
            title = ReboundCandidates.title(rotation);
        }
        boolean canResize = !buy || payoff != null && payoff.optBoolean("qualified") && !payoff.optBoolean("observationOnly");
        if (canResize && !active && !input.has("strategyHold") && ("先调整买入委托".equals(localTitle) || localTitle.startsWith("先调整卖出") || localTitle.startsWith("先调整单笔"))) {
            JSONObject adjusted = TradeQuantity.assess(input, buy, true);
            long cap = adjusted.optLong("shares", adjusted.optLong("upperBoundShares", -1));
            if (cap > 0 && cap < order.optLong("quantity", 0)) {
                qty.put("upperBoundShares", cap);
                quantity += " 若调整原单，按已知条件估算最多 " + cap + " 股，调整后需重新核对。";
            }
        }
        String invalidation = timing.optString("invalidation");
        if (buy && payoff != null && payoff.optDouble("stop") > 0)
            invalidation += " 本笔股数测算按风险参考位 " + payoff.optString("stop") + " 元核对承受金额。";
        return new JSONObject().put("decision", title).put("quantity", quantity).put("timing", when).put("rotation",rotation)
                .put("invalidation", invalidation).put("phase", timing.opt("phase"))
                .put("buyReady", timing.opt("buyReady")).put("sellReady", timing.opt("sellReady"))
                .put("nextCheck", when.equals(timing.optString("timing")) ? timing.opt("nextCheck") : null)
                .put("shares", (buy || sell) ? qty.opt("shares") : null)
                .put("upperBoundShares", (buy || sell) ? qty.opt("upperBoundShares") : null);
    }

    static JSONObject payoffForReport(JSONObject input, JSONObject advice, boolean expired) throws JSONException {
        JSONObject payoff = input.optJSONObject("orderPayoff");
        if (payoff == null) return null;
        JSONObject report = new JSONObject(payoff.toString());
        if (expired) return report.put("available",false).put("qualified",false)
                .put("summary","行情已过期，刷新后重新估算入场价、潜在收益和风险。");
        JSONObject strategy = advice.optJSONObject("strategy");
        long shares = strategy == null ? 0 : strategy.optLong("shares");
        if (payoff.optBoolean("qualified") && !payoff.optBoolean("observationOnly") && shares > 0) {
            report.put("shares", shares).put("grossRewardYuan", gross(payoff.getDouble("reward"), shares))
                    .put("riskYuan", gross(payoff.getDouble("risk"), shares));
        }
        return report;
    }

    private static double gross(double perShare, long shares) {
        return java.math.BigDecimal.valueOf(perShare).multiply(java.math.BigDecimal.valueOf(shares))
                .setScale(2, java.math.RoundingMode.HALF_UP).doubleValue();
    }

    static void expire(JSONObject advice) throws JSONException {
        JSONObject strategy = advice.optJSONObject("strategy");
        if (strategy == null) return;
        String title = "行情时点已过，先刷新再决定";
        String message = "原报价已超时或交易阶段已切换。重新分析以核对最新盘口、股数与执行时机。";
        strategy.put("decision", title).put("quantity", "按原快照可操作 0 股。").put("shares", 0)
                .put("timing", message).put("expired", true).put("buyReady", false).put("sellReady", false).remove("upperBoundShares");
        if (strategy.has("rotation") && advice.has("sector")) advice.put("sector","此前的行业及替代标的快照已过期，刷新后重新核实。");
        strategy.remove("rotation");
        strategy.remove("nextCheck");
        advice.remove("rotation");
        advice.put("decisionTitle", title).put("summary", message).put("sizing", message)
                .put("actions", new org.json.JSONArray().put("用新报价重新核对。"));
        if (advice.has("priceLevels")) advice.put("priceLevels", "当前快照已过期，执行价位需用新报价复核。");
        if (advice.has("nextDayPlan")) advice.put("nextDayPlan", "待下一交易时段的指数、板块和个股价量更新后，再评估原计划。");
    }
}
