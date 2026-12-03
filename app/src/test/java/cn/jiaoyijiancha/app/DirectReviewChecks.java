package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Locale;
import java.util.TimeZone;
import javax.net.ssl.SSLHandshakeException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Run on a JVM with Android-compatible org.json. No network or credentials are used. */
public final class DirectReviewChecks {
    private static long time(String raw) throws Exception {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMddHHmmss", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return format.parse(raw).getTime();
    }

    private static String quote(String symbol, String time, String... book) {
        String[] fields = new String[31];
        Arrays.fill(fields, "");
        fields[1] = "测试";
        fields[2] = symbol.substring(2);
        fields[3] = "11";
        fields[4] = "10";
        if (book.length == 4) {
            fields[9] = book[0]; fields[10] = book[1];
            fields[19] = book[2]; fields[20] = book[3];
        }
        fields[30] = time;
        StringBuilder line = new StringBuilder("v_" + symbol + "=\"");
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) line.append("~");
            line.append(fields[i]);
        }
        return line.append("\";").toString();
    }

    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    private interface Action { void run() throws Exception; }
    private static void rejects(Action action) throws Exception {
        try { action.run(); } catch (IOException expected) { return; }
        throw new AssertionError("invalid data accepted");
    }

    private static void apiFailures() throws Exception {
        for (String stage : new String[]{"截图识别", "交易分析"}) {
            String network = DirectReview.transportMessage(stage, new UnknownHostException("private-host"));
            check(network.startsWith(stage) && network.contains("代理") && network.contains("已开启") && !network.contains("private-host"));
            check(DirectReview.transportMessage(stage, new SocketTimeoutException()).contains("超时"));
            check(DirectReview.transportMessage(stage, new SSLHandshakeException("private-certificate")).contains("安全连接"));
            check(DirectReview.httpMessage(stage, 401, null).contains("API Key"));
            check(DirectReview.httpMessage(stage, 403, null).contains("权限"));
            check(DirectReview.httpMessage(stage, 407, null).contains("代理要求身份验证"));
            check(DirectReview.httpMessage(stage, 429, "额度不足").contains("额度不足"));
            check(DirectReview.httpMessage(stage, 503, null).contains("服务暂时不可用"));
            for (int status : new int[]{401,403,404,429,500})
                check(!DirectReview.httpMessage(stage, status, "请求过于频繁").contains("代理"));
            for (String raw : new String[]{"private-html", "{\"status\":\"failed\",\"error\":{\"message\":\"private-error\"}}"}) {
                try {
                    DirectReview.modelReply(raw.getBytes(StandardCharsets.UTF_8), stage);
                    throw new AssertionError("Invalid model reply accepted");
                } catch (IOException e) {
                    check(e.getMessage().startsWith(stage) && !e.getMessage().contains("private") && !e.getMessage().contains("代理"));
                }
            }
        }
        check(!DirectReview.transportMessage(null, new IOException()).contains("代理"));
        check(DirectReview.transportMessage(null, new SocketTimeoutException()).contains("行情请求超时"));
        check(DirectReview.httpMessage(null, 503, null).contains("腾讯行情"));
    }

    private static void bookChecks(String symbol, long now) throws Exception {
        String at = "20261125100440";
        String[] prices = {"10.98", "3", "11.01", "24"};
        JSONObject q = PhoneMarket.read(quote(symbol, at, prices), symbol, now);
        JSONObject order = new JSONObject().put("code", "600000").put("type", "限价").put("side", "卖出");
        check(q.getDouble("bid1") == 10.98 && q.getDouble("ask1") == 11.01);
        for (double price : new double[]{10.95,10.98}) {
            String text = DirectReview.priceComparison(order.put("price", price), q, now).getString("description");
            check(text.contains("可与买盘匹配") && text.contains("以券商回报为准"));
        }
        check(DirectReview.priceComparison(order.put("price", 11.01), q, now).getString("description").contains("可能需要排队"));
        for (double price : new double[]{11, 11.02})
            check(DirectReview.priceComparison(order.put("price", price), q, now).getString("description").contains("暂没有可匹配的买盘"));
        check(!DirectReview.priceComparison(order, q, now + 160000).getString("description").contains("买一"));
        check(!DirectReview.priceComparison(order.put("type","未确认"), q, now).getString("description").contains("买一"));
        check(!DirectReview.priceComparison(order.put("type","限价").put("side","买入"), q, now).getString("description").contains("买一"));
        for (String[] invalid : new String[][]{{"11","1","10.99","1"},{"11","1","11","1"},{"","1","11","1"},
                {"0","1","11","1"},{"10.99","0","11","1"},{"10.99","1","11","0"},{"NaN","1","11","1"}})
            check(!PhoneMarket.read(quote(symbol, at, invalid), symbol, now).has("bid1"));
        for (String[] nonContinuous : new String[][]{{"20261125092000","20261125092010"},
                {"20261125113000","20261125123500"},{"20261125145800","20261125145810"},{"20261125150000","20261125160000"}}) {
            q = PhoneMarket.read(quote(symbol, nonContinuous[0], prices), symbol, time(nonContinuous[1]));
            check(!q.has("bid1") && !q.has("ask1"));
        }
        check(!PhoneMarket.read(quote(symbol, "20261125100505", prices), symbol, now).has("bid1"));
    }

    public static void main(String[] args) throws Exception {
        apiFailures();
        String symbol = PhoneMarket.symbol("600000"), index = PhoneMarket.benchmark(symbol);
        long now = time("20261125100500");
        bookChecks(symbol, now);
        String intra = quote(symbol, "20261125100440");
        JSONObject snapshot = PhoneMarket.read(intra + quote(index, "20261125100450"),symbol,now);
        check(snapshot.getString("freshness").equals("盘中快照") && snapshot.getDouble("changePct") == 10);
        check(snapshot.getJSONObject("benchmark").getString("code").equals("000001"));
        check(snapshot.getString("benchmarkComparison").contains("涨跌幅相同")
                && !PhoneMarket.read(intra + quote(index,"20261125100000"),symbol,now).has("benchmarkComparison"));
        String lower = intra.replace("~11~10", "~10.5~10");
        check(PhoneMarket.read(lower + quote(index,"20261125100450"),symbol,now).getString("benchmarkComparison").contains("跑输5.00个百分点"));
        check(PhoneMarket.read(intra + quote(index, "20261125100000"),symbol,now).isNull("benchmark"));
        rejects(() -> PhoneMarket.read(quote(symbol,"20261125100200"),symbol,now));
        rejects(() -> PhoneMarket.read(quote(symbol,"20261125100700"),symbol,now));
        rejects(() -> PhoneMarket.read(quote(symbol,"20260230100500"),symbol,now));
        long after = time("20261125160000");
        JSONObject close = PhoneMarket.read(quote(symbol,"20261125150000") + quote(index,"20261125102959"),symbol,after);
        check(close.getString("freshness").equals("收盘后快照") && close.isNull("benchmark"));
        check(!close.getBoolean("usableForCurrentMarket"));
        rejects(() -> PhoneMarket.read(quote(symbol,"20261117150000"),symbol,after));
        rejects(() -> PhoneMarket.read(quote("sh600001","20261125100500"),symbol,now));
        long lunch = time("20261125121300");
        JSONObject delayedLunch = new JSONObject().put("code","600000").put("asOf","2026-11-25T12:12:10+08:00")
                .put("last",11).put("previousClose",10).put("usableForReview",false).put("usableForCurrentMarket",false);
        JSONArray endpoints = new JSONArray().put("1130 11.00 200");
        JSONObject lunchTicks = new JSONObject().put("date","20261125").put("data",endpoints);
        JSONArray tickQuote = new JSONArray().put(2,"600000").put(3,"11.00").put(4,"10.00").put(30,"20261125121300");
        JSONObject feed = new JSONObject().put("code",0).put("data",new JSONObject().put(symbol,new JSONObject()
                .put("qt",new JSONObject().put(symbol,tickQuote)).put("data",lunchTicks)));
        for (String bad : new String[]{"1129 11.00 200","1130 10.99 200","1130 11.00 0"}) {
            endpoints.put(0,bad);
            PhoneMarket.verifyLunchClose(delayedLunch,symbol,feed,lunch);
            check(!delayedLunch.getBoolean("usableForReview"));
        }
        endpoints.put(0,"1130 11.00 200");
        lunchTicks.put("date","20261124");
        PhoneMarket.verifyLunchClose(delayedLunch,symbol,feed,lunch);
        check(!delayedLunch.getBoolean("usableForReview"));
        lunchTicks.put("date","20261125");
        PhoneMarket.verifyLunchClose(delayedLunch,symbol,feed,time("20261125130100"));
        check(!delayedLunch.getBoolean("usableForReview"));
        PhoneMarket.verifyLunchClose(delayedLunch,symbol,feed,lunch);
        check(delayedLunch.getBoolean("usableForReview") && !delayedLunch.getBoolean("usableForCurrentMarket")
                && delayedLunch.getString("asOf").equals("2026-11-25T11:30:00+08:00") && delayedLunch.getInt("ageMinutes") == 43);
        for (String[] sample : new String[][] {
                {"20261125092000", "20261125092010", "开盘集合竞价快照"},
                {"20261125092500", "20261125092959", "开盘集合竞价后快照"},
                {"20261125145800", "20261125145810", "收盘集合竞价快照"},
                {"20261125113000", "20261125123500", "午间快照"},
                {"20260213150000", "20260223102000", "往日快照"}}) {
            JSONObject q = PhoneMarket.read(quote(symbol,sample[0]) + quote(index,sample[0]), symbol, time(sample[1]));
            check(q.getString("freshness").equals(sample[2]) && q.getBoolean("usableForReview")
                    && !q.getBoolean("usableForCurrentMarket") && !q.isNull("benchmark"));
        }
        for (String[] pair : new String[][] {
                {"20261125092959", "20261125093010"}, {"20261125125959", "20261125130010"},
                {"20261125145659", "20261125145705"}, {"20261125145959", "20261125150010"},
                {"20261124150000", "20261125120000"}, {"20260212150000", "20260223102000"},
                {"20260223102000", "20260223102010"}}) {
            rejects(() -> PhoneMarket.read(quote(symbol,pair[0]), symbol, time(pair[1])));
        }
        check(PhoneMarket.read(quote(symbol,"20261125150001")+quote(index,"20261125150302"),symbol,after).isNull("benchmark"));
        String raw = "{\"order\":{\"code\":\"000001\",\"side\":\"买入\",\"type\":\"限价\",\"price\":\"11\",\"quantity\":100,\"account\":\"private\"},\"token\":\"private\"}";
        JSONObject ticket = PhoneAdvice.ticket(raw);
        check(!ticket.toString().contains("private"));
        rejects(() -> PhoneAdvice.ticket(raw.replace("100,", "0,")));
        rejects(() -> PhoneAdvice.ticket(raw.replace("限价","市价")));
        JSONObject body = PhoneAdvice.body(ticket, "gpt-5.4-mini");
        check(!body.getBoolean("store") && body.getJSONObject("text").getJSONObject("format").getBoolean("strict"));
        JSONObject advanced = PhoneAdvice.body(ticket, PhoneAdvice.ADVANCED_MODEL);
        check("gpt-6.2-astra".equals(advanced.getString("model")) && !advanced.getBoolean("store")
                && advanced.getJSONObject("text").getJSONObject("format").getBoolean("strict")
                && "medium".equals(advanced.getJSONObject("reasoning").getString("effort"))
                && advanced.getInt("max_output_tokens") == 6000
                && "none".equals(body.getJSONObject("reasoning").getString("effort"))
                && body.getInt("max_output_tokens") == 1600);
        JSONObject advice = new JSONObject().put("summary","摘要").put("history","历史").put("market","行情")
                .put("actions",new JSONArray().put("核对")).put("limitations",new JSONArray().put("局限"));
        JSONObject part = new JSONObject().put("type","output_text").put("text",advice.toString());
        JSONObject msg = new JSONObject().put("type","message").put("content",new JSONArray().put(part));
        JSONObject response = new JSONObject().put("status","completed").put("output",new JSONArray().put(msg));
        check(PhoneAdvice.parse(response).getString("market").equals("行情"));
        JSONObject visionBody = TicketVision.body("image/png", "fixture", "gpt-5.4-mini");
        JSONObject image = visionBody.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(1);
        check(!visionBody.getBoolean("store") && image.getString("image_url").equals("data:image/png;base64,fixture")
                && "high".equals(image.getString("detail")) && "none".equals(visionBody.getJSONObject("reasoning").getString("effort")));
        JSONObject form = new JSONObject().put("single_order_form", true).put("code", "000001").put("securityName", "平安银行")
                .put("side", "买入").put("orderType", "限价").put("price", "10.52").put("quantity", "300")
                .put("totalAssetsYuan","50000").put("availableCashYuan","1234.56").put("stockHoldingValueYuan","1250")
                .put("stockHeldShares","200").put("stockSellableShares","100").put("stockPositionPct","2.50");
        part.put("text", form.toString());
        JSONObject fields = TicketVision.fields(response);
        check(fields.getString("code").equals("000001") && fields.getString("quantity").equals("300")
                && fields.getString("availableCashYuan").equals("1234.56") && fields.getString("orderType").equals("限价")
                && fields.getString("stockPositionPct").equals("2.50") && fields.getString("securityName").equals("平安银行"));
        JSONObject observed = new JSONObject(fields.toString()).put("totalAssetsYuan", "200000")
                .put("stockHoldingValueYuan", "0").put("stockHeldShares", "0").put("stockSellableShares", "0").put("stockPositionPct", "0");
        JSONObject imageTicket = PhoneAdvice.screenshotTicket(observed);
        JSONObject terms = new JSONObject().put("availableCash", imageTicket.getJSONObject("order").getDouble("availableCashYuan"))
                .put("entryCostReserve", 10).put("lossCostReserve", 10).put("invalidationPrice", 9).put("lossBudget", 525);
        JSONObject quantity = TradeQuantity.assess(imageTicket.put("strategyTerms", terms), true, true);
        check(quantity.getString("status").equals("conditional") && quantity.getInt("shares") == 100);
        observed.remove("orderType");
        check(TradeQuantity.assess(PhoneAdvice.screenshotTicket(observed).put("strategyTerms", terms), true, true)
                .getString("status").equals("pending"));
        part.put("text", form.put("price", "4.7 万").put("quantity", "1手").put("totalAssetsYuan","5万")
                .put("stockPositionPct","1/4仓").put("stockSellableShares","25%").put("availableCashYuan", "1手").toString());
        fields = TicketVision.fields(response);
        check(fields.getString("price").isEmpty() && fields.getString("quantity").isEmpty()
                && fields.getString("totalAssetsYuan").isEmpty() && fields.getString("stockPositionPct").isEmpty()
                && fields.getString("stockSellableShares").isEmpty() && fields.getString("availableCashYuan").isEmpty());
        part.put("text", form.put("single_order_form", false).toString());
        check(TicketVision.fields(response).getString("code").isEmpty());
        part.put("text", advice.toString());
        rejects(() -> PhoneAdvice.parse(response.put("status","incomplete")));
        response.put("status","completed");
        rejects(() -> PhoneAdvice.parse(response.put("output",new JSONArray())));
        response.put("output",new JSONArray().put(msg));
        part.put("type","refusal");
        rejects(() -> PhoneAdvice.parse(response));
        System.out.println("Direct review quote timing, benchmark matching, payload filtering and response validation passed.");
    }
}
