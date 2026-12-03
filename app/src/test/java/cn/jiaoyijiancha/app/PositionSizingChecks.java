package cn.jiaoyijiancha.app;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Regression checks for buy/sell denominators, partial screenshots and model choice rendering. */
public final class PositionSizingChecks {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static JSONObject trends() throws Exception {
        JSONObject trends = new JSONObject().put("aligned", true);
        for (String key : new String[]{"market", "sector", "stock"}) {
            trends.put(key, new JSONObject().put("available", true).put("position", "上方").put("direction", "向上")
                    .put("intraday",new JSONObject().put("position","上方"))
                    .put("volume", new JSONObject().put("available", true).put("ratio", 1.1)));
        }
        return trends;
    }

    private static JSONObject response(JSONObject report) throws Exception {
        JSONObject text = new JSONObject().put("type", "output_text").put("text", report.toString());
        JSONObject message = new JSONObject().put("type","message").put("content", new JSONArray().put(text));
        return new JSONObject().put("status","completed").put("output",new JSONArray().put(message));
    }

    public static void main(String[] args) throws Exception {
        JSONObject manual = PhoneAdvice.ticket(new JSONObject().put("order",new JSONObject().put("code","000001")
                .put("side","买入").put("type","限价").put("price","8.75").put("quantity",100))
                .put("limits",new JSONObject().put("amount","").put("position","")).toString());
        check(manual.getJSONObject("limits").isNull("position"), "an empty, optional rule from the manual form is supported");
        JSONObject image = new JSONObject().put("code","000001").put("side","买入").put("price","10").put("quantity","200")
                .put("totalAssetsYuan","100000").put("stockHoldingValueYuan","1000").put("stockPositionPct","1");
        JSONObject input = PhoneAdvice.screenshotTicket(image).put("trends", trends())
                .put("limits",new JSONObject().put("position", 2.5).put("amount", 800));
        JSONObject options = PositionSizing.assess(input);
        String active = options.getString("先调整买入委托");
        check(active.contains("当前该股占总资产 1%") && active.contains("本单 2000 元，占总资产 2%")
                && active.contains("买后约 3%"), "existing, proposed and projected weights retain their own bases");
        check(active.contains("不超过 2.5%") && active.contains("最多 800 元") && active.contains("本单超出"),
                "both user limits tighten the discipline example");
        check(options.length() == 1 && active.contains("暂不新增")
                && PositionSizing.decisionTitle(input,"先调整买入委托").equals("先调整买入委托"),
                "an over-limit order cannot be offered for staged execution");
        input.getJSONObject("order").put("quantity",80);
        check(!PositionSizing.assess(input).has("按条件分步执行"), "absent quote cannot make prior closes actionable");
        input.put("market",new JSONObject().put("usableForCurrentMarket",true));
        check(PositionSizing.assess(input).length() == 1, "unverified intraday volume cannot confirm strength");
        JSONObject minutes = new JSONObject();
        for (String layer : new String[]{"market", "sector", "stock"}) {
            minutes.put(layer, new JSONObject().put("available",true).put("cumulativeVolumeRatio",1.2)
                    .put("slotVolumeRatio",1.5).put("volumeTrend","增强").put("priceTrend","上涨"));
        }
        input.put("intradayVolume", minutes);
        active = PositionSizing.assess(input).getString("按条件分步执行");
        check(active.contains("毛价差") && active.contains("亏损是否在个人预算内"),
                "strong price/volume and an order exactly at the cap still require payoff and loss checks");
        input.getJSONObject("order").put("quantity",81);
        check(PositionSizing.assess(input).has("先调整买入委托"), "strong market evidence does not override the order amount cap");
        input.getJSONObject("limits").put("amount",3000);
        input.getJSONObject("order").put("quantity",151);
        check(PositionSizing.assess(input).has("先调整买入委托"), "the projected holding independently blocks an overweight order");
        input.getJSONObject("order").put("quantity",150);
        check(PositionSizing.assess(input).has("按条件分步执行"), "an order exactly at the position cap is retained");
        input.getJSONObject("plan").put("entry","还不确定");
        check(!PositionSizing.assess(input).has("按条件分步执行"), "explicitly uncertain entry overrides strong market evidence");
        input.getJSONObject("plan").remove("entry");
        input.getJSONObject("order").put("quantity",80);
        JSONObject fractional = new JSONObject(input.toString());
        fractional.getJSONObject("order").put("price", 0.1001).put("quantity", 100).put("assets", 333)
                .put("holding", 6.64).remove("holdingPct");
        fractional.getJSONObject("limits").put("position",5).put("amount",10.01);
        check(PositionSizing.assess(fractional).getString("按条件分步执行").contains("新增最多 10.01 元"),
                "fractional yuan at both decimal caps remain valid");
        fractional.getJSONObject("limits").put("amount",10.009);
        active = PositionSizing.assess(fractional).getString("先调整买入委托");
        check(active.contains("10.009 元内") && !active.contains("10.01 元内"), "do not round a binding three-decimal cap upward");
        JSONObject partial = new JSONObject(input.toString());
        partial.getJSONObject("order").remove("holding");
        partial.getJSONObject("order").remove("holdingPct");
        active = PositionSizing.assess(partial).getString("按条件分步执行");
        check(!active.contains("新增最多") && active.contains("先核对这只股票的现有仓位"),
                "missing holdings leave a conditional plan but no invented available capital");
        partial.getJSONObject("order").put("assets",1000);
        check(PositionSizing.assess(partial).has("先调整买入委托"),
                "the order alone can breach the allocation even with current holdings unknown");
        partial.getJSONObject("order").remove("price");
        active = PositionSizing.assess(partial).getString("按条件分步执行");
        check(active.contains("本单金额待定") && !active.contains("本单 800 元"), "missing price leaves the amount unverified");
        JSONObject dailyVolume = input.getJSONObject("trends").getJSONObject("stock").getJSONObject("volume");
        dailyVolume.put("ratio",1).put("state","低于前五日均量");
        check(!PositionSizing.assess(input).has("按条件分步执行"), "a ratio rounded to 1 cannot override actual below-average volume");
        dailyVolume.put("ratio",1.1).remove("state");
        JSONObject stockMa = input.getJSONObject("trends").getJSONObject("stock").getJSONObject("intraday");
        stockMa.put("position","下方");
        check(PositionSizing.assess(input).length() == 1 && PositionSizing.assess(input).toString().contains("个股盘中价格已在"),
                "a break of MA5 forbids new exposure even when the 15-minute window is recovering");
        stockMa.put("position","上方");
        minutes.getJSONObject("stock").put("priceTrend","下跌");
        check(PositionSizing.assess(input).length() == 1, "price falling on stronger volume cannot justify increased size");
        minutes.getJSONObject("stock").put("volumeTrend","减弱");
        check(PositionSizing.assess(input).getString("核对后再决定").contains("近十五分钟价格下跌、相对量能减弱"),
                "weakening recent volume and price overrule strong prior closes");
        input.put("market",new JSONObject().put("usableForCurrentMarket",false).put("freshness","午间快照"));
        check(PositionSizing.assess(input).getString("核对后再决定").contains("近十五分钟价格下跌"),
                "midday reversals cannot be discarded in favor of yesterday's close");
        input.remove("market");
        input.getJSONObject("trends").getJSONObject("sector").put("position","下方").put("direction","向下");
        check(PositionSizing.assess(input).length() == 1 && PositionSizing.assess(input).toString().contains("暂不新增"),
                "weak sector lowers the actionable increment to zero");
        image.remove("stockPositionPct");
        image.remove("stockHoldingValueYuan");
        image.remove("totalAssetsYuan");
        input = PhoneAdvice.screenshotTicket(image);
        String unknown = PositionSizing.assess(input).getString("核对后再决定");
        check(!unknown.contains("当前该股占总资产") && !unknown.contains("买后约") && !unknown.contains("新增最多")
                && unknown.contains("不超过 3%"), "missing account fields allow a conditional ceiling only");
        image.put("side","卖出").put("stockHeldShares","1000").put("stockSellableShares","150")
                .put("stockPositionPct","20");
        input = PhoneAdvice.screenshotTicket(image);
        options = PositionSizing.assess(input);
        active = options.getString("核对后再决定");
        check(options.length() == 1 && active.contains("拟卖该股现有持股的 20%") && !active.contains("卖后占总资产约")
                && active.contains("超过本股可卖"), "an unsellable order cannot be staged or projected as filled");
        input.getJSONObject("order").put("quantity",150);
        active = PositionSizing.assess(input).getString("按条件分步执行");
        check(active.contains("卖后占总资产约 17%") && active.contains("10–15%"), "a feasible sale retains its denominators and range");
        JSONObject falling = trends();
        for (String layer : new String[]{"market", "sector", "stock"}) {
            falling.getJSONObject(layer).put("position","下方").put("direction","向下")
                    .put("intraday",new JSONObject().put("position","下方"));
            minutes.getJSONObject(layer).put("priceTrend","下跌").put("volumeTrend","增强");
        }
        input.put("market",new JSONObject().put("usableForCurrentMarket",true)).put("trends",falling).put("intradayVolume",minutes);
        check(PositionSizing.assess(input).getString("按条件分步执行").contains("盘中三者均在线下"),
                "confirmed three-layer weakness can support a measured reduction");
        input.getJSONObject("order").put("quantity",200);
        check(!PositionSizing.assess(input).has("按条件分步执行") && PositionSizing.decisionTitle(input,"核对后再决定").equals("先调整卖出股数"),
                "an oversized sell remains blocked during a confirmed decline");
        input.getJSONObject("order").put("quantity",100);
        check(PositionSizing.decisionTitle(input,"按条件分步执行").equals("考虑分批减仓")
                && PositionSizing.assess(input).getString("按条件分步执行").contains("不超过现有持股的 10%"),
                "even in a confirmed decline the suggested sale cannot exceed the ticket quantity");
        JSONObject stale = new JSONObject(input.toString()).put("market",new JSONObject().put("freshness","往日快照"));
        check(PositionSizing.decisionTitle(stale,"按条件分步执行").equals("先核对减仓理由"),
                "stale quotes cannot turn declining closes into a current sell signal");
        minutes.getJSONObject("stock").put("priceTrend","上涨");
        check(PositionSizing.assess(input).getString("按条件分步执行").contains("有独立的降风险依据时"),
                "conflicting intraday direction makes reduction conditional");
        input.put("plan",new JSONObject().put("sellReason","触发退出条件")).remove("intradayVolume");
        options = PositionSizing.assess(input);
        check(options.length() == 1 && options.getString("核对退出计划与可卖数量").contains("按原计划的退出比例执行"),
                "missing market evidence cannot delay a declared protective exit");
        check(PositionSizing.decisionTitle(input,"核对退出计划与可卖数量").equals("按已触发的退出计划核对"), "triggered exit has a distinct title");
        input.getJSONObject("limits").put("amount",999);
        active = PositionSizing.assess(input).getString("核对退出计划与可卖数量");
        check(active.contains("退出条件触发") && active.contains("调整股数") && !active.contains("卖后占总资产约"),
                "a triggered exit retains its reason when the order exceeds the amount cap");
        input.getJSONObject("limits").put("amount",9.999);
        active = PositionSizing.assess(input).getString("核对退出计划与可卖数量");
        check(active.contains("可执行卖出量为 0") && PositionSizing.decisionTitle(input,"核对退出计划与可卖数量").contains("不足一股"),
                "an amount cap below the input price allows zero whole shares");
        input.getJSONObject("limits").put("amount",1000);
        input.put("stockNotes",new JSONObject().put("plan",new JSONObject().put("手记操作状态","停卖")));
        active = PositionSizing.assess(input).getString("核对退出计划与可卖数量");
        check(active.contains("退出条件触发") && active.contains("停卖") && !active.contains("按原计划的退出比例执行"),
                "a triggered exit and a conflicting sell restriction must be reconciled");
        image.put("quantity","100");
        image.remove("stockHeldShares");
        input = PhoneAdvice.screenshotTicket(image);
        active = PositionSizing.assess(input).getString("按条件分步执行");
        check(!active.contains("拟卖该股现有持股的") && !active.contains("卖后占总资产约"), "sellable shares cannot stand in for all holdings");
        image.put("stockSellableShares","0");
        check(PositionSizing.assess(PhoneAdvice.screenshotTicket(image)).toString().contains("可执行卖出量为 0"), "zero sellable");
        image.put("totalAssetsYuan","100").put("stockHoldingValueYuan","200");
        JSONObject bad = PhoneAdvice.screenshotTicket(image).getJSONObject("order");
        check(bad.isNull("holding") && bad.isNull("holdingPct"), "inconsistent holding and total are not used");
        input.put("sector",new JSONObject()).put("backdrop",new JSONObject());
        JSONObject body = PhoneAdvice.body(input, "fixture");
        JSONObject schema = body.getJSONObject("text").getJSONObject("format").getJSONObject("schema");
        check(schema.getJSONObject("properties").length() == 11 && !schema.getJSONObject("properties").has("decisionTitle")
                && schema.getJSONObject("properties").has("marketOutlook")
                && schema.getJSONObject("properties").has("priceLevels")
                && schema.getJSONObject("properties").has("nextDayPlan"),
                "decision title is computed locally and outlook sections are required in GPT response schema");
        check("-".equals(schema.getJSONObject("properties").getJSONObject("history").getJSONArray("enum").getString(0))
                && "none".equals(body.getJSONObject("reasoning").getString("effort")),
                "unavailable history uses only a short marker and review does not request extra reasoning");
        JSONArray choices = schema.getJSONObject("properties").getJSONObject("sizing").getJSONArray("enum");
        check(choices.length() == 1 && new JSONObject(body.getString("input")).has("positionSizing"), "missing live timing restricts the model to holding");
        JSONObject report = new JSONObject().put("summary","示例").put("history","历史").put("market","行情")
                .put("sector","行业").put("backdrop","外围").put("actions",new JSONArray().put("核对"))
                .put("limitations",new JSONArray());
        check(!PhoneAdvice.parse(response(report),true).has("sizing"), "legacy seven-section reports still parse");
        report.put("sizing",choices.getString(0)).put("history","-")
                .put("marketOutlook","大盘短线沿5日线震荡，关注量能配合。")
                .put("priceLevels","回踩5日线企稳观察买入，跌破失效价止损。")
                .put("nextDayPlan","次日09:45确认三层量价，放量站稳再分批试仓，弱势继续观望。");
        JSONObject rendered = PhoneAdvice.parse(response(report), input);
        check(rendered.getJSONObject("strategy").getLong("shares") == 0 && rendered.getString("decisionTitle").contains("暂缓")
                && rendered.getString("history").contains("没有可用的成交记录")
                && rendered.getString("marketOutlook").contains("大盘")
                && rendered.getString("priceLevels").contains("买入")
                && rendered.getString("nextDayPlan").contains("09:45"),
                "compact schema choice expands into grounded text, title and outlook sections on device");
        JSONObject ambiguous = PhoneAdvice.screenshotTicket(new JSONObject().put("code","000001"));
        check(PositionSizing.decisionTitle(ambiguous,"核对后再决定").equals("先确认买卖方向"), "missing side cannot imply a trade decision");
        ambiguous.put("sector", new JSONObject()).put("backdrop", new JSONObject());
        JSONObject fixedSchema = PhoneAdvice.body(ambiguous, "test").getJSONObject("text").getJSONObject("format")
                .getJSONObject("schema").getJSONObject("properties");
        check(fixedSchema.getJSONObject("summary").has("enum"), "do not request a competing decision");
        report.put("sizing","核对后再决定").put("summary","立即买入").put("actions", new JSONArray().put("立即买入"));
        JSONObject fixed = PhoneAdvice.parse(response(report), ambiguous);
        check(!fixed.getString("summary").contains("立即买入") && !fixed.getJSONArray("actions").toString().contains("立即买入"),
                "one permissible action stays authoritative even when model prose contradicts it");
        JSONObject risk = PhoneAdvice.screenshotTicket(new JSONObject().put("code","000001").put("side","买入"))
                .put("sector",new JSONObject()).put("backdrop",new JSONObject()).put("marketRadar",new JSONObject().put("state","risk"));
        PhoneAdvice.body(risk, "fixture");
        JSONObject riskReport = PhoneAdvice.parse(response(report), risk);
        check(riskReport.getJSONObject("strategy").getInt("shares") == 0 && riskReport.getString("summary").contains("暂停原买单")
                && riskReport.getJSONArray("actions").toString().contains("如有持仓") && !riskReport.getString("priceLevels").contains("企稳观察买入"),
                "risk response enforces zero shares and verifies sellable holdings even with conflicting prose");
        report.put("sizing","满仓");
        try {
            PhoneAdvice.parse(response(report), input);
            throw new AssertionError("model-invented size was accepted");
        } catch (IOException expected) { /* Unlisted options cannot reach the report. */ }
        System.out.println("Position sizing, order exposure, limits and grounded schema choices passed.");
    }
}
