package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Evidence for a replacement stock, kept separate from the screenshot's price and position. */
final class AlternativeEntryChecks {
    private AlternativeEntryChecks() {}

    private static JSONObject check(String label, String status, String detail) throws JSONException {
        return new JSONObject().put("label",label).put("status",status).put("detail",detail);
    }

    private static JSONObject review(boolean eligible, JSONArray checks, String next) throws JSONException {
        return new JSONObject().put("entryEligible",eligible).put("entryChecks",checks).put("nextCheck",next);
    }

    static JSONObject live(JSONObject stock, String day) throws JSONException {
        BigDecimal last = TrendContext.number(stock.optString("entryPrice"));
        TradePoint.BuyRange range = range(stock.optJSONObject("payoff"),stock.optString("code"),last,day);
        JSONObject price = priceCheck(range,last);
        String priceState = price.getString("status");
        JSONArray checks = new JSONArray()
                .put(check("板块企稳","pass","板块先于大盘企稳，成交覆盖通过。"))
                .put(check("同行领先","pass","该股同分钟跑赢原股和所属行业，行业内量价排名通过。"))
                .put(price)
                .put(check("新单价格和股数","unknown","需用该股自己的限价、风险预算和账户余额核对。"));
        String next = "按该股最新报价核对限价、可买股数和退出条件。";
        if (range == null) next = "先补核该股五日线、目标位和风险位，再判断当前是否有买点。";
        else if ("fail".equals(priceState)) next = priceNext(range);
        JSONObject result = review("pass".equals(priceState),checks,next).put("priceState",priceState);
        result.put("entryPrice",stock.opt("entryPrice")).put("volumeRatio",stock.opt("volumeRatio"))
                .put("leaderEvidence",stock.opt("leaderEvidence"));
        if (range != null && !range.empty()) result.put("minimum",range.minimum).put("maximum",range.maximum);
        return result;
    }

    static JSONObject close(double ratio) throws JSONException {
        JSONArray checks = new JSONArray()
                .put(check("收盘相对强度","pass","同日涨幅高于原股和所属行业。"))
                .put(check("收盘盈亏空间","pass",String.format(Locale.ROOT,"按收盘价测算 %.2f∶1。",ratio)))
                .put(check("新时段量价","unknown","开盘后的三层趋势和该股买价待核。"));
        return review(false,checks,"下一交易日首个连续15分钟结束后，核对三层量价和该股最新价格空间。");
    }

    static JSONObject history() throws JSONException {
        JSONArray checks = new JSONArray()
                .put(check("60日同业风险","pass","波动和最大回撤至少一项较低，另一项未增加。"))
                .put(check("盘中三层量价","unknown","本次比较只覆盖过去60个交易日。"))
                .put(check("观察价区间","unknown","缺少该股同期的买价与风险空间核验。"));
        return review(false,checks,"用该股的新报价核对五日线、同刻量比和至少2∶1的盈亏空间。");
    }

    private static TradePoint.BuyRange range(JSONObject basis, String code, BigDecimal last, String day) {
        if (basis == null || last == null || last.signum() <= 0 || !code.equals(basis.optString("code"))
                || !day.equals(basis.optString("asOf"))) return null;
        BigDecimal entry = TrendContext.number(basis.optString("entry"));
        BigDecimal stop = TrendContext.number(basis.optString("stop"));
        if (entry == null || last.compareTo(entry) != 0 || stop == null || stop.signum() <= 0) return null;
        // (entry - stop) / entry must stay at or below the existing 12% candidate risk limit.
        BigDecimal riskCap = stop.divide(new BigDecimal("0.88"),2,RoundingMode.DOWN);
        return TradePoint.buyRange(TrendContext.number(basis.optString("target")),stop,
                TrendContext.number(basis.optString("ma5")),riskCap);
    }

    private static JSONObject priceCheck(TradePoint.BuyRange range, BigDecimal last) throws JSONException {
        if (range == null) return check("观察价区间","unknown","同股同日的五日线、目标位和风险位待核。");
        if (range.empty()) return check("观察价区间","fail","趋势最低 " + range.minimum + " 元，空间最高 " + range.maximum + " 元。")
                .put("priority","blocking");
        boolean inside = last.compareTo(range.minimum) >= 0 && last.compareTo(range.maximum) <= 0;
        return check("观察价区间",inside ? "pass" : "fail",range.minimum + "–" + range.maximum
                + " 元，现价 " + last.stripTrailingZeros().toPlainString() + " 元。区间按五日线、2∶1空间和12%风险上限计算。");
    }

    private static String priceNext(TradePoint.BuyRange range) {
        return range.empty() ? "当前无合适买价。等五日线、目标位或风险位更新后再算。" : "等该股价格进入观察区间，再复核三层趋势和分时量。";
    }

    static JSONObject watch(JSONObject row, boolean alignedIndustry, double volume, String marketState, String day) throws JSONException {
        JSONArray checks = new JSONArray();
        checks.put(check("板块相对强度",alignedIndustry ? "pass" : "unknown",
                alignedIndustry ? "同期涨幅高于原股和板块。" : "已强于原股，板块的同期报价待核。"));
        boolean active = "pass".equals(row.optString("activity"));
        checks.put(check("历史活跃度",active ? "pass" : "unknown",active ? "双窗口活跃度通过。" : "待核该股近6个月和近2个月的涨幅。"));
        boolean measured = !Double.isInfinite(volume) && !Double.isNaN(volume) && volume >= 0;
        String volumeState = measured ? (volume >= 1 ? "pass" : "fail") : "unknown";
        checks.put(check("同刻5分钟量比",volumeState,measured ? String.format(Locale.ROOT,"%.2f 倍，门槛 1 倍。",volume) : "最新完整5分钟同刻量比待核。"));
        String next = "等连续15分钟的大盘、板块、个股量价同时确认，再按该股单独核价。";
        if (!"rebound".equals(marketState)) next = "先复核大盘与板块是否企稳，再核对该股的分时走势。";
        if (!active) next = "先补核该股的双窗口活跃度，再查分时量价。";
        if (!alignedIndustry) next = "先取同一分钟的板块与个股报价，再比较相对强度。";
        if (measured && volume < 1) next = "下一根完整5分钟线到齐后，复核同刻量比能否达到1倍。";
        BigDecimal last = TrendContext.number(row.optString("last"));
        TradePoint.BuyRange range = range(row.optJSONObject("priceBasis"),row.optString("code"),last,day);
        JSONObject price = priceCheck(range,last);
        checks.put(price);
        if ("fail".equals(price.getString("status"))) next = priceNext(range);
        checks.put(check("三层入场趋势","unknown","该股的大盘、板块、个股入场条件仍需一起核对。"));
        return review(false,checks,next);
    }
}
