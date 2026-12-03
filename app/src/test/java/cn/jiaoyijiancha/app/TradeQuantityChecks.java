package cn.jiaoyijiancha.app;

import org.json.JSONObject;

public final class TradeQuantityChecks {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JSONObject buy(String code) throws Exception {
        return new JSONObject().put("order",new JSONObject().put("side","买入").put("code",code).put("type","限价")
                .put("price","10").put("assets",200000).put("holding",0).put("quantity",1500))
                .put("strategyTerms",new JSONObject().put("availableCash",20000).put("lossBudget",525)
                        .put("invalidationPrice",9).put("entryCostReserve",10).put("lossCostReserve",20));
    }

    private static JSONObject sell(String code, long held, long sellable, long requested, String reason) throws Exception {
        return new JSONObject().put("order",new JSONObject().put("side","卖出").put("code",code).put("type","限价")
                .put("price",10).put("heldShares",held).put("sellableShares",sellable).put("quantity",requested))
                .put("plan",new JSONObject().put("sellReason",reason));
    }

    private static JSONObject expect(JSONObject input, boolean buy, String status, long quantity) throws Exception {
        JSONObject result = TradeQuantity.assess(input,buy,true);
        check(status.equals(result.getString("status")), result.toString());
        if ("pending".equals(status)) {
            check(!result.has("shares"), result.toString());
            check(result.optLong("upperBoundShares",-1) == quantity, result.toString());
        } else check(result.getLong("shares") == quantity, result.toString());
        return result;
    }

    public static void main(String[] args) throws Exception {
        JSONObject order = buy("600000");
        JSONObject result = expect(order,true,"conditional",500);
        check(result.getString("text").contains("失效价") && result.getLong("requestedShares")==1500, "loss budget and ticket");
        expect(buy("300750"),true,"conditional",500);
        expect(buy("688001"),true,"conditional",525);
        expect(buy("920001"),true,"conditional",525);
        expect(buy("832651"),true,"pending",-1);
        order.getJSONObject("strategyTerms").put("trialCapPct",99).put("availableCash",2520);
        expect(order,true,"conditional",200);
        order.getJSONObject("strategyTerms").put("availableCash",0);
        expect(order,true,"blocked",0);
        order = buy("600000");
        order.getJSONObject("order").put("quantity",143);
        expect(order,true,"conditional",100);
        order.getJSONObject("order").remove("quantity");
        order.getJSONObject("strategyTerms").remove("lossBudget");
        result = expect(order,true,"pending",1000);
        check(result.getString("text").contains("本笔亏损预算"),result.toString());
        order.getJSONObject("strategyTerms").remove("availableCash");
        order.getJSONObject("strategyTerms").remove("entryCostReserve");
        order.getJSONObject("strategyTerms").remove("lossCostReserve");
        order.getJSONObject("strategyTerms").remove("invalidationPrice");
        result = expect(order,true,"pending",1000);
        check(result.getString("text").contains("待核对上界 1000 股") && result.getString("text").contains("可用资金"), result.toString());
        order.getJSONObject("order").remove("holding");
        expect(order,true,"pending",1000);
        order.getJSONObject("order").put("holdingPct",4.2);
        expect(order,true,"pending",100);
        order.getJSONObject("order").put("type","市价").remove("price");
        order.getJSONObject("order").put("quantity",300);
        order.put("market",new JSONObject().put("last",0.01));
        result = expect(order,true,"pending",300);
        check(!result.getString("text").contains("0.01 元"),"no quote substituted for actual execution");
        order.getJSONObject("order").remove("quantity");
        expect(order,true,"pending",-1);
        order = buy("600000");
        order.getJSONObject("order").put("type","未确认");
        expect(order,true,"pending",500);
        order.getJSONObject("strategyTerms").put("invalidationPrice",11);
        result = expect(order,true,"pending",1000);
        check(result.getString("text").contains("低于买入价"), result.toString());
        order.getJSONObject("strategyTerms").put("lossBudget",0);
        expect(order,true,"blocked",0);
        order = buy("600000");
        order.getJSONObject("strategyTerms").put("trialCapPct",3);
        order.put("limits",new JSONObject().put("position",1).put("amount",1000));
        expect(order,true,"conditional",100);
        order.getJSONObject("limits").put("amount",999.999);
        expect(order,true,"blocked",0);
        check(TradeQuantity.assess(order,true,false).getLong("shares")==0,"no permission yields zero shares");

        String exit = "触发退出条件", reduce = "主动降低风险";
        expect(sell("600000",1000,150,200,exit),false,"conditional",100);
        expect(sell("000001",1050,150,150,exit),false,"conditional",150);
        expect(sell("000001",1050,150,120,exit),false,"conditional",100);
        expect(sell("000001",50,50,50,exit),false,"conditional",50);
        expect(sell("000001",50,50,49,exit),false,"blocked",0);
        expect(sell("688001",199,199,199,exit),false,"conditional",199);
        expect(sell("688001",199,199,100,exit),false,"blocked",0);
        expect(sell("920001",300,300,101,exit),false,"conditional",101);
        expect(sell("600000",1000,1000,1000,reduce),false,"conditional",200);
        expect(sell("600000",1000,1000,1000,exit),false,"conditional",1000);
        expect(sell("600000",1000,0,1000,exit),false,"blocked",0);
        order = sell("600000",1000,600,1000,exit);
        order.getJSONObject("order").remove("quantity");
        expect(order,false,"pending",600);
        order = sell("600000",1000,50,50,exit);
        expect(order,false,"pending",50);
        order = sell("300750",1000000,1000000,1000000,exit);
        expect(order,false,"conditional",300000);
        order.getJSONObject("order").put("type","市价").remove("price");
        expect(order,false,"conditional",150000);
        order.put("limits",new JSONObject().put("amount",10000));
        expect(order,false,"pending",150000);
        expect(sell("688001",300000,300000,200000,exit),false,"conditional",100000);
        expect(sell("600000",300,450,120,exit),false,"pending",-1);
        System.out.println("Trade quantity checks passed for risk, cash, limits, missing evidence, board lots, odd lots and protected exits.");
    }
}
