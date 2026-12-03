package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 同花顺阶段强弱指标按同日开盘至收盘的方向计数。 */
final class CandleFactors {
    private static final int SESSIONS = 20;
    private static final String METHOD = "https://quant.10jqka.com.cn/view/dataplatform/detail/285";

    private CandleFactors() {}

    private static Integer direction(JSONArray bar) {
        BigDecimal open = TrendContext.number(bar.optString(1)), close = TrendContext.number(bar.optString(2));
        BigDecimal high = TrendContext.number(bar.optString(3)), low = TrendContext.number(bar.optString(4));
        BigDecimal volume = TrendContext.number(bar.optString(5));
        if (open == null || close == null || high == null || low == null || volume == null
                || volume.signum() <= 0 || low.signum() <= 0
                || low.compareTo(open.min(close)) > 0 || high.compareTo(open.max(close)) < 0) return null;
        return close.compareTo(open);
    }

    private static JSONObject rate(int hits, int denominator) throws JSONException {
        return new JSONObject().put("hits", hits).put("denominator", denominator)
                .put("pct", denominator == 0 ? JSONObject.NULL : Math.round(10000.0 * hits / denominator) / 100.0)
                .put("smallSample", denominator > 0 && denominator < 4);
    }

    private static String describe(String indicator, String indexDirection, String stockDirection, JSONObject rate)
            throws JSONException {
        int count = rate.getInt("denominator");
        if (count == 0) return indicator + " 缺少指数" + indexDirection + "样本";
        return String.format(Locale.CHINA, "%s %.2f%%（指数%s的%d天中，个股%s%d天%s）",
                indicator, rate.getDouble("pct"), indexDirection, count, stockDirection, rate.getInt("hits"),
                rate.getBoolean("smallSample") ? "，样本少" : "");
    }

    static JSONObject measure(JSONArray[] stock, JSONArray[] market, String asOf, String code, String name)
            throws JSONException {
        JSONObject out = new JSONObject().put("available", false).put("asOf", asOf)
                .put("benchmark", name).put("benchmarkCode", code).put("methodUrl", METHOD);
        if (stock.length < SESSIONS || market.length < SESSIONS) {
            return out.put("summary", "截至" + asOf + "，个股与" + name + "未取得20个对齐的完整交易日，阶段强弱待核实。");
        }
        int indexDown = 0, indexUp = 0, strong = 0, weak = 0;
        for (int i = 0; i < SESSIONS; i++) {
            Integer stockDirection = direction(stock[i]), indexDirection = direction(market[i]);
            if (stockDirection == null || indexDirection == null) {
                return out.put("summary", stock[i].optString(0) + "的个股或" + name + "日线缺少有效量价，阶段强弱待核实。");
            }
            if (indexDirection < 0) {
                indexDown++;
                if (stockDirection > 0) strong++;
            } else if (indexDirection > 0) {
                indexUp++;
                if (stockDirection < 0) weak++;
            }
        }
        JSONObject jdqs = rate(strong, indexDown), jdrs = rate(weak, indexUp);
        String from = stock[SESSIONS - 1].getString(0);
        return out.put("available", true).put("from", from).put("sessions", SESSIONS)
                .put("jdqs", jdqs).put("jdrs", jdrs)
                .put("summary", from + " 至 " + asOf + "，与" + name + "比较每日开盘和收盘。"
                        + describe("JDQS", "收阴", "收阳", jdqs) + "。"
                        + describe("JDRS", "收阳", "收阴", jdrs) + "。");
    }
}
