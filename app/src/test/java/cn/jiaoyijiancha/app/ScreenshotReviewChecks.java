package cn.jiaoyijiancha.app;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** JVM regression checks for advice from an incomplete screenshot without a manual ticket. */
public final class ScreenshotReviewChecks {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static JSONObject historySchema(JSONObject body) throws Exception {
        return body.getJSONObject("text").getJSONObject("format").getJSONObject("schema")
                .getJSONObject("properties").getJSONObject("history");
    }

    public static void main(String[] args) throws Exception {
        JSONObject image = new JSONObject().put("code", "000001").put("side", "").put("price", "")
                .put("quantity", JSONObject.NULL).put("account", "private").put("holding", 900000)
                .put("plan", new JSONObject().put("entry", "private")).put("type", "市价");
        JSONObject ticket = PhoneAdvice.screenshotTicket(image);
        JSONObject order = ticket.getJSONObject("order");
        check("000001".equals(order.getString("code")), "preserve leading zeros");
        for (String key : new String[]{"side", "price", "quantity", "assets", "holding"}) {
            check(order.has(key) && order.isNull(key), "missing value must be explicit JSON null: " + key);
        }
        check("未确认".equals(order.getString("type")), "missing price cannot imply a market order");
        check(ticket.getJSONObject("plan").length() == 0 && ticket.getJSONObject("limits").isNull("amount")
                && ticket.getJSONObject("limits").isNull("position") && ticket.getJSONObject("limits").isNull("lossBudget")
                && ticket.getJSONObject("limits").isNull("lossCostReserve"), "no invented plan or limits");
        JSONObject funds = new JSONObject().put("code", "600000").put("withdrawableCashYuan", "100")
                .put("accountBalanceYuan", "500");
        check(PhoneAdvice.screenshotTicket(funds).getJSONObject("order").isNull("availableCashYuan"), "other cash fields cannot fund a purchase");
        funds.put("availableCashYuan", "0");
        check(PhoneAdvice.screenshotTicket(funds).getJSONObject("order").getDouble("availableCashYuan") == 0, "zero usable cash is known");
        funds.put("availableCashYuan", "1234.56");
        check(PhoneAdvice.screenshotTicket(funds).getJSONObject("order").getDouble("availableCashYuan") == 1234.56, "usable cash does not require total assets");
        funds.put("totalAssetsYuan", "200");
        check(PhoneAdvice.screenshotTicket(funds).getJSONObject("order").isNull("availableCashYuan"), "internally inconsistent cash");
        JSONObject budgeted = PhoneAdvice.ticket(new JSONObject().put("order", new JSONObject().put("code", "600000")
                .put("side", "买入").put("type", "限价").put("price", "11").put("quantity", 100))
                .put("limits", new JSONObject().put("lossBudget", "100.25").put("lossCostReserve", "0")).toString());
        check(budgeted.getJSONObject("limits").getDouble("lossBudget") == 100.25 && budgeted.getJSONObject("limits").getDouble("lossCostReserve") == 0,
                "saved yuan amounts retain precision and intentional zero");
        for (String invalidMoney : new String[]{"-0.01", "1手", "1.111", "100000000000"}) {
            try {
                PhoneAdvice.riskMoney(invalidMoney);
                throw new AssertionError("invalid budget passed native validation");
            } catch (org.json.JSONException expected) { }
        }
        check(!ticket.toString().contains("private"), "only whitelisted fields may reach the advice model");
        JSONObject quote = new JSONObject().put("name", "平安 银行");
        PhoneAdvice.verifyOrderName(order, quote);
        image.put("securityName", JSONObject.NULL);
        PhoneAdvice.verifyOrderName(PhoneAdvice.screenshotTicket(image).getJSONObject("order"), quote);
        image.put("securityName", "平安银行");
        JSONObject named = PhoneAdvice.screenshotTicket(image).getJSONObject("order");
        PhoneAdvice.verifyOrderName(named, quote);
        JSONObject spaced = PhoneAdvice.screenshotTicket(new JSONObject().put("code","000002").put("securityName","万 科Ａ"));
        check("万科A".equals(spaced.getJSONObject("order").getString("securityName")), "normalized ticker abbreviation");
        PhoneAdvice.verifyOrderName(spaced.getJSONObject("order"), new JSONObject().put("name","万 科Ａ"));
        try {
            PhoneAdvice.verifyOrderName(named, new JSONObject().put("name", "国信证券"));
            throw new AssertionError("different ticker and name accepted");
        } catch (IOException expected) { check(expected.getMessage().contains("核对标的"), "explain identity conflict"); }

        image.put("side", "卖出").put("price", "10.25").put("quantity", "200");
        order = PhoneAdvice.screenshotTicket(image).getJSONObject("order");
        check("卖出".equals(order.getString("side")) && order.getDouble("price") == 10.25
                && order.getInt("quantity") == 200, "observed order fields");
        check("未确认".equals(order.getString("type")), "a visible input price does not establish order type");
        image.put("orderType", "限价");
        order = PhoneAdvice.screenshotTicket(image).getJSONObject("order");
        check(order.getString("type").equals("限价") && order.getDouble("price") == 10.25, "explicit limit type keeps its price");
        image.put("orderType", "市价");
        order = PhoneAdvice.screenshotTicket(image).getJSONObject("order");
        check(order.getString("type").equals("市价") && order.isNull("price"), "market protection price is not an execution price");
        image.put("orderType", "最优五档剩余转限价");
        check(PhoneAdvice.screenshotTicket(image).getJSONObject("order").getString("type").equals("未确认"),
                "compound or unsupported types cannot be mapped to ordinary limit orders");
        image.put("side", "private").put("quantity", "2手").put("price", "0");
        order = PhoneAdvice.screenshotTicket(image).getJSONObject("order");
        check(order.isNull("side") && order.isNull("price") && order.isNull("quantity"), "unusable OCR values");

        for (Object bad : new Object[]{"", "12ABCD", "123456", 1234, JSONObject.NULL}) {
            try {
                PhoneAdvice.screenshotTicket(new JSONObject().put("code", bad));
                throw new AssertionError("unsupported or missing symbol was accepted");
            } catch (IOException expected) {
                check(expected.getMessage().contains("裁剪") && expected.getMessage().contains("六位代码"),
                        "unknown symbols need actionable fixed guidance");
            }
        }

        ticket.put("history", new JSONObject().put("tradeCount", 0));
        JSONObject body = PhoneAdvice.body(ticket, "test-model");
        JSONArray allowed = historySchema(body).getJSONArray("enum");
        check(allowed.length() == 1 && allowed.getString(0).contains("没有可用的成交记录"),
                "zero records can only produce the unavailable-history statement");
        check(body.getString("instructions").contains("方向未知") && body.getString("instructions").contains("不报委托金额"),
                "incomplete order guidance is present");
        JSONObject transmitted = new JSONObject(body.getString("input"));
        check(transmitted.getJSONObject("history").getInt("tradeCount") == 0
                && transmitted.getJSONObject("order").isNull("quantity"), "known facts survive serialization");
        ticket.remove("history");
        check(historySchema(PhoneAdvice.body(ticket, "test-model")).has("enum"), "no history bundle");
        ticket.put("history", new JSONObject().put("tradeCount", 4).put("symbolTradeCount", 0));
        body = PhoneAdvice.body(ticket, "test-model");
        check(!historySchema(body).has("enum") && body.getString("instructions").contains("同股成交为零"),
                "imported history without a matching stock has different meaning");
        JSONObject sector = new JSONObject().put("name", "示例板块").put("coverage", "当次可得样本");
        ticket.put("sector", sector);
        JSONObject manual = PhoneAdvice.ticket("{\"order\":{\"code\":\"000001\",\"side\":\"卖出\","
                + "\"type\":\"限价\",\"price\":10.25,\"quantity\":200}}");
        for (JSONObject adviceInput : new JSONObject[]{ticket, manual.put("sector", sector)}) {
            body = PhoneAdvice.body(adviceInput, "test-model");
            String instructions = body.getString("instructions");
            check(instructions.contains("买入") && instructions.contains("最大回撤") && instructions.contains("共同观察期")
                    && instructions.contains("实测指标") && instructions.contains("减仓") && instructions.contains("退出计划"),
                    "buy comparisons and sell decisions apply to both entry points");
            check(new JSONObject(body.getString("input")).getJSONObject("sector").getString("name").equals("示例板块"),
                    "sector evidence reaches the model");
        }
        System.out.println("Screenshot advice, missing fields, unsupported symbols and history checks passed.");
    }
}
