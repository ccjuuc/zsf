package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONException;
import org.json.JSONObject;

/** Dated price and time references for the original order. Runs after the final strategy is known. */
final class TradePoint {
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private TradePoint() {}

    private static JSONObject child(JSONObject parent, String key) {
        JSONObject value = parent == null ? null : parent.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private static String clock(int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }

    private static long at(Calendar date, int minute) {
        Calendar stamp = (Calendar) date.clone();
        stamp.set(Calendar.HOUR_OF_DAY, minute / 60);
        stamp.set(Calendar.MINUTE, minute % 60);
        stamp.set(Calendar.SECOND, 0);
        stamp.set(Calendar.MILLISECOND, 0);
        return stamp.getTimeInMillis();
    }

    private static boolean continuous(PhoneMarket.Phase phase) {
        return phase == PhoneMarket.Phase.MORNING || phase == PhoneMarket.Phase.AFTERNOON;
    }

    private static String nextCheck(Calendar day, boolean protective) {
        int m = PhoneMarket.minutes(day);
        if (!PhoneMarket.session(day) || m >= 900) return protective ? "下一交易日 09:15 起核对券商可申报时段与退出计划。"
                : "下一交易日 09:45 首个十五分钟数据齐备后复核。";
        if (protective) {
            if (m < 555) return "今日 09:15 起核对券商可申报时段。";
            if (m >= 565 && m < 570) return "今日 09:30 起复核盘口与可卖余额。";
            if (m >= 690 && m < 780) return "今日 13:00 连续竞价恢复后复核盘口与可卖余额。";
            return "当前交易时段用最新报价核对原计划与可卖余额。";
        }
        if (m <= 585) return "今日 09:45 首个十五分钟数据齐备后复核。";
        if (m >= 686 && m <= 795) return "今日 13:15 午后首个十五分钟数据齐备后复核。";
        if (m >= 896) return "下一交易日 09:45 首个十五分钟数据齐备后复核。";
        return "今日 " + clock((m + 4) / 5 * 5) + " 的完整五分钟数据齐备后复核。";
    }

    private static BigDecimal price(JSONObject row, String key) {
        BigDecimal value = TrendContext.number(row.optString(key));
        return value != null && value.signum() > 0 ? value : null;
    }

    private static String yuan(BigDecimal n) {
        return n.stripTrailingZeros().toPlainString() + " 元";
    }

    private static boolean controlled(JSONObject order, JSONObject payoff) {
        return "限价".equals(order.optString("type")) && price(order,"price") != null && !payoff.optBoolean("observationOnly");
    }

    static final class BuyRange {
        final BigDecimal minimum, maximum;
        final String description;
        BuyRange(BigDecimal minimum, BigDecimal maximum, String description) {
            this.minimum = minimum;
            this.maximum = maximum;
            this.description = description;
        }
        boolean empty() { return minimum.compareTo(maximum) > 0; }
        String gap() { return "站稳五日线并高于风险参考位的最低价 " + yuan(minimum) + "，已高于风险收益比或原限价允许的最高价 " + yuan(maximum) + "。"; }
    }

    private static BuyRange buyRange(JSONObject payoff, JSONObject stock, JSONObject order) {
        if (!payoff.optBoolean("available")) return null;
        return buyRange(price(payoff,"target"), price(payoff,"stop"), price(stock,"ma5"),
                controlled(order,payoff) ? price(order,"price") : null);
    }

    static BuyRange buyRange(BigDecimal target, BigDecimal stop, BigDecimal ma5, BigDecimal limit) {
        if (target == null || stop == null || ma5 == null || target.signum() <= 0 || stop.signum() <= 0
                || ma5.signum() <= 0 || (limit != null && limit.signum() <= 0)) return null;
        BigDecimal minimum = ma5.max(stop).setScale(2,RoundingMode.DOWN).add(new BigDecimal("0.01"));
        BigDecimal cap = target.add(stop.multiply(BigDecimal.valueOf(2))).divide(BigDecimal.valueOf(3),2,RoundingMode.DOWN);
        if (limit != null) cap = cap.min(limit).setScale(2,RoundingMode.DOWN);
        return new BuyRange(minimum,cap,yuan(minimum) + " 至 " + yuan(cap) + "（五日线 " + yuan(ma5) + "，目标 " + yuan(target)
                + "，风险参考 " + yuan(stop) + "，保留至少 2∶1 空间）。");
    }

    private static long nextOpen(Calendar day) {
        int m = PhoneMarket.minutes(day);
        if (PhoneMarket.session(day)) {
            if (m < 555) return at(day,555);
            if (m < 570) return at(day,570);
            if (m >= 690 && m < 780) return at(day,780);
            if (m >= 897 && m < 900) return at(day,900);
        }
        Calendar next = (Calendar) day.clone();
        do { next.add(Calendar.DATE,1); } while (!PhoneMarket.session(next));
        return at(next,555);
    }

    private static String trends(JSONObject rows, String day, String code) {
        StringBuilder out = new StringBuilder(day).append(" 收盘　");
        String[] layers = {"market", "sector", "stock"}, names = {"大盘", "板块", "个股"};
        for (int i = 0; i < layers.length; i++) {
            JSONObject r = child(rows, layers[i]);
            if (i > 0) out.append("；");
            out.append(names[i]);
            String pos = r.optString("position"), dir = r.optString("direction");
            if (!r.optBoolean("available") || !day.equals(r.optString("asOf")) || (i == 2 && !code.equals(r.optString("code")))
                    || pos.isEmpty() || dir.isEmpty()) out.append("趋势待核");
            else out.append("在五日线").append(pos).append("，均线").append(dir);
        }
        return out.toString();
    }

    private static JSONObject result(JSONObject out, String state, String headline, String trigger) throws JSONException {
        return out.put("state", state).put("headline", headline).put("trigger", trigger);
    }

    private static JSONObject observe(JSONObject out, boolean buy, boolean protective, JSONObject stock, boolean datedStock,
                                      JSONObject rows, JSONObject payoff, JSONObject order, String daily, long until,
                                      String headline, String reason, boolean laterSession) throws JSONException {
        if (buy && datedStock && rows.optBoolean("aligned") && daily.equals(rows.optString("asOf")) && daily.equals(payoff.optString("asOf"))) {
            BuyRange range = buyRange(payoff,stock,order);
            if (range != null && range.empty()) return result(out.put("validUntilMs",until),"watch","当前无合适买价",range.gap() + reason);
            if (range != null) out.put("price",(laterSession ? "下一时段观察区间 " : "等待三层确认的观察区间 ") + range.description)
                    .put("validUntilMs",until);
        } else if (!buy && !protective && datedStock && price(stock,"ma5") != null) {
            out.put("price",daily + " 五日线 " + yuan(price(stock,"ma5")) + "，仅作跌破与收回的复核参考。").put("validUntilMs",until);
        }
        return result(out,"watch",headline,reason);
    }

    static JSONObject evaluate(JSONObject input, JSONObject strategy, long now, boolean expired) throws JSONException {
        JSONObject order = child(input,"order"), quote = child(input,"market"), rows = child(input,"trends");
        JSONObject stock = child(rows,"stock"), timing = child(input,"tradeTiming"), plan = child(input,"plan");
        String code = order.optString("code"), side = order.optString("side"), stamp = quote.optString("asOf");
        boolean buy = "买入".equals(side), sell = "卖出".equals(side);
        String reason = plan.optString("sellReason");
        boolean exit = sell && "触发退出条件".equals(reason), reduce = sell && "主动降低风险".equals(reason);
        boolean protective = exit || reduce;
        Calendar day = Calendar.getInstance(SHANGHAI);
        day.setTimeInMillis(now);
        int minute = PhoneMarket.minutes(day);
        PhoneMarket.Phase phase = PhoneMarket.phase(minute);
        String daily = PhoneMarket.lastCompletedDay(now);
        JSONObject out = new JSONObject().put("code",code).put("side",side).put("trend",trends(rows,daily,code))
                .put("timing",nextCheck(day,protective)).put("invalidation", buy ? "更新后若三层价量转弱或风险预算失效，重新评估。"
                        : exit ? "原退出条件未实际触发或可卖余额变化时，重新核对。"
                        : reduce ? "剩余持仓已达到降风险目标时，停止追加减仓。"
                        : "放量下跌中断或价格收回五日线时，重新核对减仓依据。");
        long quoteAt = TradeTiming.timestamp(stamp);
        if (quoteAt > 0 && code.equals(quote.optString("code"))) out.put("asOf",stamp);
        if (!(buy || sell) || !code.matches("[0-9]{6}") || !code.equals(quote.optString("code"))
                || quoteAt <= 0 || quoteAt > now || !quote.optBoolean("usableForReview") || strategy == null)
            return result(out,"unknown","买卖点待核","先核对原委托、有效报价与当时建议。");
        JSONObject radar = child(input,"marketRadar");
        if (expired || strategy.optBoolean("expired") || TradeTiming.orderExpired(buy,quote,radar,now))
            return result(out,"unknown",buy ? "报价失效，当前无买点" : "报价失效，卖点待复核","以当前交易时段的新行情重新核对。");
        if (buy) {
            String blocked = TradeStrategy.entryHold(input);
            if (!blocked.isEmpty()) return result(out,blocked.contains("待核实") ? "unknown" : "blocked","当前无原股买点",blocked);
        }
        String noteState = PositionSizing.noteRestriction(input, order);
        if ("锁仓".equals(noteState) || (buy ? "停买" : "停卖").equals(noteState)
                || (sell && (order.optDouble("heldShares") == 0 || order.optDouble("sellableShares") == 0)))
            return result(out,"blocked",buy ? "当前无原股买点" : "当前原单不可卖", "先核对交易限制或券商可卖余额。");

        boolean live = PhoneMarket.session(day) && continuous(phase) && quote.optBoolean("usableForCurrentMarket")
                && PhoneMarket.comparableSnapshot(quoteAt,now,180000);
        boolean auction = protective && PhoneMarket.session(day) && (phase == PhoneMarket.Phase.OPEN_AUCTION || phase == PhoneMarket.Phase.CLOSE_AUCTION)
                && ("开盘集合竞价快照".equals(quote.optString("freshness")) || "收盘集合竞价快照".equals(quote.optString("freshness")));
        String conditions = buy ? "大盘、板块和个股均站在上行五日线上，连续十五分钟同向走强并获同刻成交量确认。"
                : exit ? "你已标记退出条件触发，向券商核对原触发记录与可卖股数。"
                : reduce ? "按目标剩余仓位核对拟减股数与券商可卖余额。"
                : "大盘、板块和个股均弱于各自五日线，十五分钟下跌且同刻相对量增强，再核对减仓。";
        JSONObject payoff = child(input,"orderPayoff");
        boolean datedStock = stock.optBoolean("available") && code.equals(stock.optString("code")) && daily.equals(stock.optString("asOf"));
        if (!live && !auction) {
            if (PhoneMarket.session(day) && continuous(phase)) return result(out,"unknown","当前时段报价待更新","先刷新连续竞价报价和三层分时数据。");
            return observe(out,buy,protective,stock,datedStock,rows,payoff,order,daily,nextOpen(day),
                    buy ? "等待下一时段确认买点" : "等待下一时段核对卖点",conditions,true);
        }
        long deadline = quoteAt + 180000;
        deadline = Math.min(deadline,at(day,phase == PhoneMarket.Phase.MORNING ? 690 : phase == PhoneMarket.Phase.AFTERNOON ? 897
                : phase == PhoneMarket.Phase.OPEN_AUCTION ? 565 : 900));
        if (buy) deadline = Math.min(deadline,radar.optLong("validUntilMs",Long.MAX_VALUE));
        boolean ready = strategy.optBoolean(buy ? "buyReady" : "sellReady") && timing.optBoolean(buy ? "buyReady" : "sellReady");
        if (ready && !protective) {
            // The three-layer rule consumes the bar ending at floor((minute-1)/5)*5.
            // Once the next bar is expected, this synchronized proof is no longer current.
            Calendar captured = Calendar.getInstance(SHANGHAI);
            captured.setTimeInMillis(quoteAt);
            int observed = PhoneMarket.minutes(captured);
            deadline = Math.min(deadline,at(captured,(observed - 1) / 5 * 5 + 6));
            for (String key : new String[]{"market","sector","stock"}) {
                long layerAt = TradeTiming.timestamp(child(child(rows,key),"intraday").optString("asOf"));
                if (layerAt > 0) deadline = Math.min(deadline,layerAt + 180000);
            }
        }
        if (deadline <= now) return result(out,"unknown",buy ? "原股买点需更新" : "卖点需更新","所用行情或同步分时已过期，重新核对。");
        if (!ready) return observe(out,buy,protective,stock,datedStock,rows,payoff,order,daily,deadline,
                buy ? "买点尚未确认" : "卖点尚未确认",timing.optString("timing",conditions),false);
        if (!protective && !rows.optBoolean("aligned")) return result(out,"unknown","三层趋势待核",conditions);
        if (buy) {
            BuyRange range = datedStock && daily.equals(payoff.optString("asOf")) ? buyRange(payoff,stock,order) : null;
            if (range == null)
                return result(out,"unknown","买点价格待核","先核对同股目标参考位和失效位，再测算买入上限。");
            if (range.empty())
                return result(out.put("validUntilMs",deadline),"watch","当前无合适买价",range.gap());
            boolean permitted = strategy.optLong("shares",0) > 0 && controlled(order,payoff) && payoff.optBoolean("qualified") && !input.has("strategyHold");
            String label = permitted ? "本单条件限价区间 " : "重新核单的观察区间 ";
            out.put("price",label + range.description)
                    .put("validUntilMs",deadline);
            if (permitted) out.put("timing","当前连续竞价可复核，最迟 " + PhoneMarket.iso(deadline).substring(11,19) + " 前更新报价。");
            return result(out,permitted ? "conditional" : "watch",permitted ? "三层趋势确认，限价试买待核" : "观察买价，原单暂不新增",
                    permitted ? conditions + "核对实时卖一、可用资金和有效股数。" : "复核委托类型、建议股数及原单限制后，再判断能否按上限试买。");
        }
        long shares = strategy.optLong("shares",0);
        if (shares <= 0 || order.optLong("heldShares",-1) < shares || order.optLong("sellableShares",-1) < shares)
            return result(out,"watch",exit ? "退出计划待核" : reduce ? "降风险股数待核" : "技术减仓待核",conditions + "本次可提交股数尚未确认。");
        BigDecimal bid = price(quote,"bid1"), ask = price(quote,"ask1"), limit = price(order,"price");
        if (auction || bid == null || ask == null || ask.compareTo(bid) <= 0)
            return result(out,"watch",exit ? "核对已标记的退出计划" : reduce ? "核对保护性减仓" : "技术减仓价格待核",conditions + "等待可核实的连续竞价盘口，再核对卖出价格。");
        String quotePrice = "快照买一 " + yuan(bid);
        if ("限价".equals(order.optString("type")) && limit != null)
            quotePrice += "；原单最低卖价 " + yuan(limit) + (limit.compareTo(bid) > 0 ? "，当时买一低于限价。" : "，当时买一达到限价。");
        else quotePrice += "，只用于核对买盘与订单类型。";
        out.put("price",quotePrice).put("validUntilMs",deadline)
                .put("timing","当前连续竞价可复核，最迟 " + PhoneMarket.iso(deadline).substring(11,19) + " 前更新盘口。");
        if (!protective && datedStock && price(stock,"ma5") != null)
            conditions = "股价在 " + daily + " 五日线 " + yuan(price(stock,"ma5")) + " 下方。" + conditions;
        return result(out,"conditional",exit ? "按原退出计划核对卖点" : reduce ? "按降风险目标核对减仓" : "三层放量走弱，核对减仓",conditions);
    }
}
