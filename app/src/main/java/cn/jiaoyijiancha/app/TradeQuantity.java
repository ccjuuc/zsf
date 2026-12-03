package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.json.JSONException;
import org.json.JSONObject;

/** Conditional share counts for ordinary A-share auction orders. Monetary inputs are yuan. */
final class TradeQuantity {
    private TradeQuantity() {}

    private static final class Lot {
        final int minimum, step, maximum;
        Lot(int minimum, int step, int maximum) {
            this.minimum = minimum;
            this.step = step;
            this.maximum = maximum;
        }

        // SSE/SZSE/BSE Trading Rules effective 2026-07-06; old or unrecognised codes need broker verification.
        static Lot forOrder(String code, String type) {
            boolean limit = "限价".equals(type);
            if (code.matches("688[0-9]{3}")) return new Lot(200, 1, limit ? 100000 : 50000);
            if (code.matches("920[0-9]{3}")) return new Lot(100, 1, 1000000);
            if (code.matches("30[01][0-9]{3}")) return new Lot(100, 100, limit ? 300000 : 150000);
            if (code.matches("(?:60[0135][0-9]{3}|00[0-9]{4})")) return new Lot(100, 100, 1000000);
            return null;
        }

        long round(long max, boolean buy, Long held, Long sellable) {
            if (step == 1) {
                if (max >= minimum) return max;
                return !buy && held != null && held.equals(sellable) && max >= held ? held : 0;
            }
            long whole = max / step * step;
            if (buy || held == null || sellable == null) return whole;
            long odd = held % step;
            if (odd == 0 || sellable % step != odd || max < odd) return whole;
            // An entire odd balance may be sold on its own or together with whole lots.
            return Math.max(whole, (max - odd) / step * step + odd);
        }
    }

    private static final class Bound {
        final StringBuilder missing = new StringBuilder();
        long max;
        String reason = "单笔申报数量上限";
        boolean known;
        Bound(int maximum) { max = maximum; }
        void need(String field) {
            if (missing.length() > 0) missing.append("、");
            missing.append(field);
        }
        void cap(long value, String basis) {
            known = true;
            if (value <= max) {
                max = Math.max(0, value);
                reason = basis;
            }
        }
        void budget(BigDecimal funds, BigDecimal price, String basis) {
            if (funds == null) return;
            if (funds.signum() <= 0) cap(0, basis);
            else if (price != null && price.signum() > 0) {
                cap(funds.divide(price, 0, RoundingMode.DOWN).min(BigDecimal.valueOf(Long.MAX_VALUE)).longValue(), basis);
            }
        }
    }

    static JSONObject assess(JSONObject input, boolean buy, boolean permitted) throws JSONException {
        JSONObject order = child(input, "order"), limits = child(input, "limits");
        Long requested = shares(order, "quantity"), held = shares(order, "heldShares"), sellable = shares(order, "sellableShares");
        String side = buy ? "买入" : "卖出";
        String prefix = requested == null ? "" : "原委托拟" + side + " " + requested + " 股。";
        JSONObject result = new JSONObject();
        if (requested != null) result.put("requestedShares", requested);
        if (!side.equals(order.optString("side"))) return result.put("status", "pending").put("text", "先核对买卖方向和拟委托股数。");
        if (!permitted) return blocked(result, prefix + "当前条件下本次" + side + " 0 股。");

        String code = order.optString("code"), type = order.optString("type");
        BigDecimal price = "市价".equals(type) ? null : number(order, "price");
        if (price != null && price.signum() == 0) price = null;
        Lot lot = Lot.forOrder(code, type);
        JSONObject quote = child(input, "market");
        String name = quote.optString("name", "").toUpperCase(java.util.Locale.ROOT);
        if (lot == null || name.contains("ST") || name.contains("退")) {
            return result.put("status","pending").put("text",prefix + "先在券商核对该证券的申报单位、交易状态和数量限制。");
        }
        Bound bound = new Bound(lot.maximum);
        if (requested != null) bound.cap(requested, "原委托股数");
        BigDecimal amount = number(limits, "amount");
        bound.budget(amount, price, "单笔金额上限");
        if (amount != null && price == null) bound.need("核对单笔金额的委托价格");
        if (buy) {
            buyBounds(order, limits, child(input, "strategyTerms"), price, held, bound);
            if (!"限价".equals(type)) bound.need("可控制买入价格的限价委托");
        } else {
            if (held != null && sellable != null && sellable > held) {
                return result.put("status","pending").put("text",prefix + "可卖股数大于总持股，两项需在同一时点重新核对。");
            }
            if (held == null) bound.need("本股总持股");
            else bound.cap(held, "本股持仓");
            if (sellable == null) bound.need("本股可卖股数");
            else bound.cap(sellable, "本股可卖股数");
            boolean protective = "触发退出条件".equals(child(input, "plan").optString("sellReason"));
            if (protective && requested == null) bound.need("原退出计划拟卖股数");
            if (!protective && held != null) bound.cap(held / 4, "主动分批减仓首笔的 25% 持股上限");
        }
        long count = lot.round(bound.max, buy, held, sellable);
        boolean uncertainOdd = !buy && count == 0 && bound.max > 0 && (held == null || sellable == null
                || sellable < lot.minimum && !sellable.equals(held));
        if (uncertainOdd) bound.need("券商认定的可一次卖出零股余额");
        if (bound.known && count == 0 && !uncertainOdd) {
            return blocked(result, prefix + "受" + bound.reason + "和申报数量规则限制，本次" + side + " 0 股。");
        }
        String priceBasis = price == null ? "" : "按委托输入价 " + plain(price) + " 元，";
        if (bound.missing.length() > 0 || !bound.known) {
            String upper = "";
            if (bound.known) {
                long theoretical = uncertainOdd ? bound.max : count;
                result.put("upperBoundShares", theoretical);
                upper = priceBasis + "依" + bound.reason + "估算，待核对上界 " + theoretical + " 股。";
            }
            return result.put("status","pending").put("text", prefix + upper + "可提交股数待核对"
                    + (bound.missing.length() == 0 ? "。" : "，还缺" + bound.missing + "。"));
        }
        return result.put("status","conditional").put("shares", count).put("upperBoundShares", count)
                .put("text", prefix + priceBasis + "依" + bound.reason + "和申报单位，本次可核对" + side + " " + count
                        + " 股。" + (buy ? "失效价用于估算本笔损失，跳空或滑点扩大可能使实际损失超出预算。" : "提交前复核可卖余额和原退出计划。"));
    }

    private static void buyBounds(JSONObject order, JSONObject limits, JSONObject terms, BigDecimal price, Long held, Bound bound) {
        BigDecimal assets = number(order, "assets"), holding = number(order, "holding"), pct = number(order,"holdingPct");
        BigDecimal cap = BigDecimal.valueOf(5);
        BigDecimal trial = number(terms, "trialCapPct"), user = number(limits, "position");
        if (trial != null) cap = cap.min(trial);
        if (user != null) cap = cap.min(user);
        if (assets == null) bound.need("总资产");
        if (holding == null && pct != null && assets != null) holding = assets.multiply(pct).movePointLeft(2);
        if (holding == null && held != null && held == 0) holding = BigDecimal.ZERO;
        if (holding == null) bound.need("当前单股仓位");
        if (cap.signum() == 0 || pct != null && pct.compareTo(cap) >= 0 && holding == null) bound.cap(0, "单股仓位上限");
        if (assets != null) {
            BigDecimal room = assets.multiply(cap).movePointLeft(2);
            bound.budget(holding == null ? room : room.subtract(holding), price, "买后单股仓位上限 " + plain(cap) + "%");
        }
        if (price == null) bound.need("买入委托价");
        BigDecimal cash = number(terms, "availableCash");
        if (cash == null) bound.need("可用资金");
        else bound.budget(cash, price, "可用资金");
        BigDecimal lossBudget = number(terms, "lossBudget"), stop = number(terms, "invalidationPrice");
        if (lossBudget == null) bound.need("本笔亏损预算");
        if (stop == null || stop.signum() == 0 || price != null && stop.compareTo(price) >= 0) {
            bound.need("有依据且低于买入价的风险失效价");
            stop = null;
        }
        if (lossBudget != null)
            bound.budget(lossBudget, price != null && stop != null ? price.subtract(stop) : null, "失效价情景下的亏损预算");
    }

    private static JSONObject blocked(JSONObject result, String text) throws JSONException {
        return result.put("status","blocked").put("shares",0).put("text",text);
    }

    private static JSONObject child(JSONObject value, String key) {
        JSONObject child = value.optJSONObject(key);
        return child == null ? new JSONObject() : child;
    }

    private static String plain(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }

    private static BigDecimal number(JSONObject data, String key) {
        Object raw = data.opt(key);
        if (!(raw instanceof Number || raw instanceof String)) return null;
        String text = raw.toString().trim();
        if (text.isEmpty() || text.length() > 32) return null;
        try {
            BigDecimal n = new BigDecimal(text);
            return n.signum() >= 0 && n.scale() >= -12 && n.scale() <= 16 ? n : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    private static Long shares(JSONObject order, String key) {
        BigDecimal n = number(order, key);
        if (n == null) return null;
        try { return n.longValueExact(); }
        catch (ArithmeticException invalid) { return null; }
    }
}
