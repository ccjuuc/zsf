package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Conditional discipline examples. Amounts use yuan and portfolio weights use total account assets. */
final class PositionSizing {
    private static final String RESIZE_BUY = "先调整买入委托";
    private PositionSizing() {}

    static String noteRestriction(JSONObject input, JSONObject order) {
        JSONObject notes = child(input, "stockNotes");
        String symbol = notes.optString("code");
        if (!symbol.isEmpty() && !symbol.equals(order.optString("code"))) return "";
        return child(notes, "plan").optString("手记操作状态");
    }

    static String decisionTitle(JSONObject input, String choice) {
        JSONObject order = child(input, "order");
        String side = order.optString("side");
        boolean staged = "按条件分步执行".equals(choice);
        if ("买入".equals(side)) {
            if (RESIZE_BUY.equals(choice)) return RESIZE_BUY;
            return staged ? "先核对试仓额度" : "本次暂缓买入";
        }
        if (!"卖出".equals(side)) return "先确认买卖方向";
        double qty = order.optDouble("quantity"), sellable = order.optDouble("sellableShares");
        double shares = order.optDouble("heldShares");
        if (shares == 0 || sellable == 0) return "本次暂无可卖股数";
        if (qty > sellable || qty > shares) return "先调整卖出股数";
        JSONObject limits = child(input, "limits");
        double cap = limits.optDouble("amount"), price = order.optDouble("price");
        if (cap == 0) return "单笔限额为零，暂缓卖出";
        if (cap > 0 && price > cap) return "按输入价单笔限额不足一股";
        if (price > 0 && qty > 0 && cap >= 0 && orderAmount(price, qty) > cap) return "先调整单笔卖出金额";
        String status = noteRestriction(input, order);
        if ("锁仓".equals(status) || "停卖".equals(status)) return "先核对笔记中的卖出限制";
        if ("核对退出计划与可卖数量".equals(choice)) return "按已触发的退出计划核对";
        String reason = child(input, "plan").optString("sellReason");
        if (!staged) return "主动降低风险".equals(reason) ? "先核对拟减股数" : "暂缓卖出，复核退出条件";
        if ("主动降低风险".equals(reason) || new MarketEvidence(input).sellingPressure) return "考虑分批减仓";
        return "先核对减仓理由";
    }

    static double buyCapPct(JSONObject input) {
        return new MarketEvidence(input).buyWait.isEmpty() ? 5 : 3;
    }

    private static double orderAmount(double price, double qty) {
        return BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(qty)).doubleValue();
    }

    private static String amountRule(double cap) {
        return cap >= 0 ? "每笔还须控制在 " + BigDecimal.valueOf(cap).stripTrailingZeros().toPlainString() + " 元内。" : "";
    }

    static JSONObject assess(JSONObject input) throws JSONException {
        JSONObject order = input.getJSONObject("order");
        JSONObject plan = child(input, "plan"), limits = child(input, "limits");
        MarketEvidence evidence = new MarketEvidence(input);
        String status = noteRestriction(input, order);
        double assets = order.optDouble("assets"), value = order.optDouble("holding");
        double weight = assets > 0 && value >= 0 ? value / assets * 100 : order.optDouble("holdingPct");
        double price = order.optDouble("price"), qty = order.optDouble("quantity");
        double amount = price > 0 && qty > 0 ? orderAmount(price, qty) : Double.NaN;
        double amountCap = limits.optDouble("amount");
        double shares = order.optDouble("heldShares"), sellable = order.optDouble("sellableShares");
        String side = order.optString("side");
        JSONArray choices = new JSONArray();
        StringBuilder facts = new StringBuilder();
        if (weight >= 0) facts.append("当前该股占总资产 ").append(fmt(weight)).append("%。");
        if (amount > 0) {
            facts.append("按委托输入价估算，本单 ").append(fmt(amount)).append(" 元");
            if (assets > 0) facts.append("，占总资产 ").append(fmt(amount / assets * 100)).append("%");
            facts.append("。");
        }
        if (amountCap >= 0 && amount > amountCap) facts.append("本单超出已设单笔金额上限。");
        if ("买入".equals(side)) {
            double after = weight + amount / assets * 100;
            if (assets > 0 && after >= 0) facts.append("按输入价全额成交、不计费用估算，买后约 ")
                    .append(fmt(after)).append("%。");
            return buy(facts.toString(), weight, assets, value, amount, amountCap, limits.optDouble("position"),
                    status, plan, evidence);
        } else if ("卖出".equals(side)) {
            boolean oversized = qty > shares || qty > sellable || (amountCap >= 0 && amount > amountCap);
            if (qty > 0 && shares > 0) {
                facts.append("拟卖该股现有持股的 ").append(fmt(qty / shares * 100)).append("%。");
                if (qty > shares) facts.append("委托股数超过现有持股。");
                else if (!oversized && weight >= 0 && amountCap != 0) facts.append("若全部成交，按现有市值等比例估算，卖后占总资产约 ")
                        .append(fmt(weight * (1 - qty / shares))).append("%。");
            }
            if (qty > sellable) facts.append("委托股数超过本股可卖数量。");
            sell(choices, facts.toString(), shares, sellable, qty, price, amountCap, oversized, plan, status, evidence);
        } else {
            choices.put(facts + "委托方向未确认，先核对买卖方向。若买入，暂缓新增；若卖出，先核对退出条件和本股可卖数量。");
        }
        JSONObject options = new JSONObject();
        if (choices.length() == 1 && "卖出".equals(side) && "触发退出条件".equals(plan.optString("sellReason")))
            return options.put("核对退出计划与可卖数量", choices.getString(0));
        if (choices.length() > 1) options.put("按条件分步执行", choices.getString(0));
        return options.put("核对后再决定", choices.getString(choices.length() - 1));
    }

    private static final class MarketEvidence {
        final String buyWait, sellBasis;
        final boolean sellingPressure;

        MarketEvidence(JSONObject input) {
            JSONObject trends = child(input, "trends");
            boolean allUp = trends.optBoolean("aligned"), allDown = allUp;
            boolean anyDown = false, dailyVolume = true, intradayUp = true, intradayDown = true;
            JSONObject quote = child(input, "market");
            boolean live = quote.optBoolean("usableForCurrentMarket");
            boolean midday = "午间快照".equals(quote.optString("freshness"));
            String closeDay = trends.optString("asOf");
            boolean verifiedClose = "收盘后快照".equals(quote.optString("freshness")) && !closeDay.isEmpty()
                    && quote.optString("asOf").startsWith(closeDay + "T");
            String underMa = "", reversal = "";
            for (String layer : new String[]{"market", "sector", "stock"}) {
                JSONObject row = child(trends, layer);
                boolean available = row.optBoolean("available");
                boolean down = available && "下方".equals(row.optString("position")) && "向下".equals(row.optString("direction"));
                allUp &= available && "上方".equals(row.optString("position")) && "向上".equals(row.optString("direction"));
                anyDown |= down;
                allDown &= down;
                JSONObject volume = child(row, "volume");
                dailyVolume &= volume.optBoolean("available") && volume.optDouble("ratio") >= 1
                        && !"低于前五日均量".equals(volume.optString("state"));
                if (!live && !midday) continue;
                String label = layer.equals("stock") ? "个股" : layer.equals("market") ? "大盘" : "板块";
                String position = child(row, "intraday").optString("position");
                if ("下方".equals(position)) underMa = label + "盘中价格已在上一收盘五日线下方";
                JSONObject minutes = child(child(input, "intradayVolume"), layer);
                String priceTrend = minutes.optString("priceTrend"), volumeTrend = minutes.optString("volumeTrend");
                if (minutes.optBoolean("available") && "下跌".equals(priceTrend) && "减弱".equals(volumeTrend))
                    reversal = label + "近十五分钟价格下跌、相对量能减弱";
                boolean active = minutes.optBoolean("available") && minutes.optDouble("slotVolumeRatio") >= 1
                        && minutes.optDouble("cumulativeVolumeRatio") >= 1;
                intradayUp &= active && "上方".equals(position) && "上涨".equals(priceTrend)
                        && ("增强".equals(volumeTrend) || "持平".equals(volumeTrend));
                intradayDown &= active && "下方".equals(position) && "下跌".equals(priceTrend) && "增强".equals(volumeTrend);
            }
            if (!underMa.isEmpty()) buyWait = underMa;
            else if (!reversal.isEmpty()) buyWait = reversal;
            else if (anyDown) buyWait = "已有层级收在五日线下且均线向下";
            else if (!allUp) buyWait = "三层收盘趋势尚未确认同步走强";
            else if (!live) buyWait = verifiedClose ? "收盘数据仅用于规划，下一交易时段需复核价量"
                    : "缺少当前交易时段的同步价量";
            else if (!(dailyVolume && intradayUp)) buyWait = "三层价格与成交量尚未共同确认";
            else buyWait = "";
            sellingPressure = allDown && dailyVolume && (live && intradayDown || verifiedClose);
            if (sellingPressure) sellBasis = live ? "大盘、行业和个股同步偏弱，盘中三者均在线下且近十五分钟价跌、相对量增强。"
                    : "大盘、行业和个股均收在下行五日线下，三者成交量均达到或超过前五日均量。";
            else if (allUp) sellBasis = "三层收盘趋势偏强，仍须核对盘中变化与原退出条件。";
            else sellBasis = "三层价量尚未共同确认走弱。";
        }
    }

    private static JSONObject buy(String facts, double weight, double assets, double value, double amount,
                                  double amountCap, double userCap, String status, JSONObject plan,
                                  MarketEvidence evidence) throws JSONException {
        JSONObject options = new JSONObject();
        double cap = evidence.buyWait.isEmpty() ? 5 : 3;
        if (userCap >= 0) cap = Math.min(cap, userCap);
        String ceiling = "试仓参考为买后该股占总资产不超过 " + fmt(cap) + "%，含已有持仓。"
                + "本次按毛价差比较收益与风险，按参考失效价核对预计亏损是否在个人预算内。";
        if (weight >= 0 && weight < cap && !(assets > 0)) ceiling += "最多还可新增总资产的 " + floor(cap - weight) + "%。";
        if (userCap >= 0) ceiling += "你设置的买后上限为 " + fmt(userCap) + "%。";
        ceiling += amountRule(amountCap);
        if (!(weight >= 0)) ceiling += "先核对这只股票的现有仓位，再计算可新增额度。";
        if (!(amount > 0)) ceiling += "本单金额待定，须核对价格和股数后再比较额度。";
        // With no known holding, the entire allocation is only a necessary upper bound.
        // Derive the room in yuan before rounding so equality at a decimal cap stays valid.
        BigDecimal room = null;
        if (assets >= 0) {
            BigDecimal total = BigDecimal.valueOf(assets);
            room = total.multiply(BigDecimal.valueOf(cap)).movePointLeft(2);
            if (value >= 0) room = room.subtract(BigDecimal.valueOf(value));
            else if (weight >= 0) room = room.subtract(total.multiply(BigDecimal.valueOf(weight)).movePointLeft(2));
            if (room.signum() > 0 && weight >= 0) {
                BigDecimal budget = amountCap >= 0 ? room.min(BigDecimal.valueOf(amountCap)) : room;
                ceiling += "按现有资产与上限估算，可新增最多 " + budget.setScale(2, RoundingMode.DOWN).stripTrailingZeros().toPlainString()
                        + " 元，还须核对可用资金。";
            }
        }
        if ((room != null ? room.signum() <= 0 : weight >= cap) || cap == 0 || amountCap == 0) {
            return options.put("核对后再决定", facts + "当前已无新增额度，本次暂不新增（0%）。" + ceiling);
        }
        boolean overPosition = room != null && amount > 0 && BigDecimal.valueOf(amount).compareTo(room) > 0;
        if (overPosition || amountCap >= 0 && amount > amountCap) {
            String why = overPosition ? "按输入价本单超出单股仓位参考上限" : "当前委托须调低金额";
            if ("锁仓".equals(status) || "停买".equals(status)) facts += "笔记标有" + status + "，须先核对这项限制。";
            return options.put(RESIZE_BUY, facts + why + "，本次暂不新增（0%），调整委托后再核对。" + ceiling);
        }
        String wait;
        if ("锁仓".equals(status) || "停买".equals(status)) wait = "笔记标有" + status;
        else if ("未满足".equals(plan.optString("entry")) || "还不确定".equals(plan.optString("entry"))
                || "还没定".equals(plan.optString("exit"))) wait = "入场或退出计划尚未就绪";
        else wait = evidence.buyWait;
        if (wait.isEmpty()) {
            options.put("按条件分步执行", facts + "仅在入场、退出、收益风险比与亏损预算核实后核对试仓额度。" + ceiling);
            wait = "入场依据或个人风险预算仍需核实";
        }
        return options.put("核对后再决定", facts + wait + "，本次暂不新增（0%）。" + ceiling);
    }

    private static void sell(JSONArray out, String facts, double shares, double sellable, double qty, double price,
                             double amountCap, boolean oversized, JSONObject plan, String status, MarketEvidence evidence) {
        String reason = plan.optString("sellReason");
        boolean exitTriggered = "触发退出条件".equals(reason);
        boolean reduceRisk = "主动降低风险".equals(reason);
        String remaining = sellable >= 0 ? "本股当前可卖 " + fmt(sellable) + " 股。" : "实际股数须受本股可卖数量约束。";
        remaining += amountRule(amountCap);
        if (Double.isNaN(shares) && qty > 0) remaining += "核对总持股后再折算比例，各批合计须在拟卖的 " + fmt(qty) + " 股内。";
        String trigger = exitTriggered ? "你已标记退出条件触发。" : "";
        boolean restricted = "锁仓".equals(status) || "停卖".equals(status);
        if (restricted) facts += "笔记标有" + status + "，须核对现行退出计划与卖出限制。";
        if (shares == 0 || sellable == 0 || amountCap == 0 || amountCap >= 0 && price > amountCap) {
            out.put(facts + trigger + "本次可执行卖出量为 0。" + remaining);
            return;
        }
        if (oversized) {
            out.put(facts + trigger + "当前委托超出可卖股数或单笔金额上限，调整股数后再核对。" + remaining);
            return;
        }
        if (restricted) {
            out.put(facts + trigger + "先确认本单是否符合现行计划。" + remaining);
            return;
        }
        if (exitTriggered) {
            out.put(facts + "你已标记退出条件触发，按原计划的退出比例执行。若计划仅规定减仓，先核对拟减股数。"
                    + "计划要求全部退出时，核对当前可卖部分及剩余仓位的处理。" + remaining);
            return;
        }
        double max = shares > 0 && qty > 0 ? Math.min(25, qty / shares * 100) : 25;
        if (shares > 0 && sellable >= 0) max = Math.min(max, sellable / shares * 100);
        if (shares > 0 && price > 0 && amountCap >= 0) max = Math.min(max, amountCap / (shares * price) * 100);
        String portion = max > 10 ? "现有持股的 10–" + floor(max) + "%"
                : max >= 0.01 ? "不超过现有持股的 " + floor(max) + "%"
                : "不超过拟卖且可卖的股数，具体数量须核对";
        if (reduceRisk) {
            out.put(facts + evidence.sellBasis + "已选择主动降低风险，首笔参考卖出" + portion + "，余仓按退出条件复核。" + remaining);
            out.put(facts + "已选择主动降低风险，先核对拟减股数、可卖额度与余仓的退出条件。" + remaining);
            return;
        } else if (evidence.sellingPressure) {
            out.put(facts + evidence.sellBasis + "可考虑分批降低风险，首笔参考卖出" + portion + "，余仓按退出条件复核。" + remaining);
        } else {
            out.put(facts + evidence.sellBasis + "有独立的降风险依据时，首笔参考卖出" + portion + "，余仓待退出条件确认。" + remaining);
        }
        out.put(facts + evidence.sellBasis + "若退出条件与降风险理由均未确认，暂卖现有持股的 0%。" + remaining);
    }

    private static JSONObject child(JSONObject obj, String key) {
        JSONObject value = obj.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private static String fmt(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String floor(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }
}
