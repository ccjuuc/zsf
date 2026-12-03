package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONException;
import org.json.JSONObject;

/** Timing of the trend-following setup, independent of order size and expected net reward. */
final class TradeTiming {
    private static final TimeZone CN = TimeZone.getTimeZone("Asia/Shanghai");
    private static final String[] LAYERS = {"stock", "sector", "market"};
    private static final String[] NAMES = {"个股", "行业", "大盘"};
    private static final String LIVE = "连续竞价";
    private TradeTiming() {}

    private static JSONObject child(JSONObject obj, String key) {
        JSONObject value = obj.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    static long timestamp(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\+08:00")) return -1;
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'+08:00'", Locale.ROOT);
        f.setTimeZone(CN);
        f.setLenient(false);
        try { return f.parse(value).getTime(); }
        catch (ParseException invalid) { return -1; }
    }

    private static String phase(JSONObject quote, long at, int minute) {
        if (at < 0 || !quote.optBoolean("usableForReview")) return "时段未核实";
        PhoneMarket.Phase reported = PhoneMarket.phase(minute);
        switch (quote.optString("freshness")) {
            case "盘中快照":
                if (quote.optBoolean("usableForCurrentMarket") &&
                        (reported == PhoneMarket.Phase.MORNING || reported == PhoneMarket.Phase.AFTERNOON)) return LIVE;
                break;
            case "开盘集合竞价快照": return "开盘集合竞价";
            case "开盘集合竞价后快照": return "竞价后待开盘";
            case "收盘集合竞价快照": return "收盘集合竞价";
            case "午间快照": return "午休";
            case "收盘后快照": return "收盘后";
            case "往日快照": return "往日快照";
            default: break;
        }
        return "时段未核实";
    }

    /** Recheck a formerly actionable snapshot against Shanghai time after waiting for the model. */
    static boolean expiredRadar(JSONObject snapshot, long now) {
        if (snapshot == null || !(snapshot.optBoolean("live") || snapshot.optBoolean("alertable"))) return false;
        if (now >= snapshot.optLong("validUntilMs", Long.MAX_VALUE)) return true;
        long at = timestamp(snapshot.optString("asOf"));
        Calendar clock = Calendar.getInstance(CN);
        clock.setTimeInMillis(now);
        PhoneMarket.Phase phase = PhoneMarket.phase(PhoneMarket.minutes(clock));
        return (phase != PhoneMarket.Phase.MORNING && phase != PhoneMarket.Phase.AFTERNOON)
                || !PhoneMarket.comparableSnapshot(at, now, 180000);
    }

    static boolean orderExpired(boolean buy, JSONObject market, JSONObject radar, long now) {
        return expired(market, now) || (buy && radar != null && (radar.optBoolean("expired") || expiredRadar(radar, now)));
    }

    static boolean expired(JSONObject market, long now) {
        if (market == null || !market.optBoolean("usableForReview")) return false;
        String label = market.optString("freshness");
        if (!"盘中快照".equals(label) && !"开盘集合竞价快照".equals(label) && !"收盘集合竞价快照".equals(label)) return false;
        long at = timestamp(market.optString("asOf"));
        if (at < 0 || at > now + 90000L || now - at >= 180000L) return true;
        Calendar captured = Calendar.getInstance(CN), returned = Calendar.getInstance(CN);
        captured.setTimeInMillis(at);
        returned.setTimeInMillis(now);
        return !PhoneMarket.session(returned) || captured.get(Calendar.YEAR) != returned.get(Calendar.YEAR)
                || captured.get(Calendar.DAY_OF_YEAR) != returned.get(Calendar.DAY_OF_YEAR)
                || PhoneMarket.phase(PhoneMarket.minutes(captured)) != PhoneMarket.phase(PhoneMarket.minutes(returned));
    }

    private static String hhmm(int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }

    private static String recheck(String phase, int minute) {
        if (LIVE.equals(phase)) {
            int opens = minute < 690 ? 570 : 780;
            int next = Math.max(opens + 15, (minute - 1) / 5 * 5 + 5);
            if (next == 690) return "上午即将休市，午后 13:15 时段数据齐备后再复核，午前分时不能确认午后方向。";
            if (next == 900) return "收盘后先核对日线，下一交易日 09:45 时段数据齐备后再复核。";
            return "等 " + hhmm(next) + " 截止的完整五分钟数据发布，再核对同一时段的三层价量。";
        }
        if ("午休".equals(phase)) return "午后 13:15 时段数据齐备后复核，午前分时不能确认午后方向。";
        if ("开盘集合竞价".equals(phase) || "竞价后待开盘".equals(phase))
            return "等今日 09:45 时段数据齐备，再核对开盘后十五分钟的价量。";
        if ("时段未核实".equals(phase)) return "先更新个股报价及其交易时点，再核对最近完整五分钟的数据。";
        return "下一交易日 09:45 首个十五分钟价量数据齐备后，再核对大盘、板块和个股。";
    }

    private static String marketGap(JSONObject input, boolean buy, String quoteDay, long at, int minute) {
        JSONObject trends = child(input, "trends"), bars = child(input, "intradayVolume");
        JSONObject quote = child(input, "market"), stock = child(trends, "stock");
        String code = child(input, "order").optString("code");
        if (!code.matches("[0-9]{6}") || !code.equals(quote.optString("code")) || !code.equals(stock.optString("code")))
            return "个股报价、日线与委托代码尚未核对一致";
        String prior = PhoneMarket.lastCompletedDay(at);
        if (!prior.equals(trends.optString("asOf")) || !trends.optBoolean("aligned"))
            return "大盘、行业和个股缺少截至 " + prior + " 的同期完整日线";
        int end = (minute - 1) / 5 * 5, open = minute < 690 ? 570 : 780;
        if (end - open < 15) return "本段连续竞价尚无完整十五分钟价量";
        String expected = quoteDay + " " + hhmm(end);
        String position = buy ? "上方" : "下方", direction = buy ? "向上" : "向下", movement = buy ? "上涨" : "下跌";
        for (int i = 0; i < LAYERS.length; i++) {
            JSONObject row = child(trends, LAYERS[i]), vol = child(row, "volume");
            JSONObject intra = child(row, "intraday"), bar = child(bars, LAYERS[i]);
            String name = NAMES[i];
            if (!row.optBoolean("available") || !prior.equals(row.optString("asOf"))) return name + "缺少上一交易日的收盘确认";
            if (!position.equals(row.optString("position")) || !direction.equals(row.optString("direction")))
                return name + "收盘在五日线" + position + "、且均线" + direction + "的条件未同时成立";
            if (!vol.optBoolean("available") || !(vol.optDouble("ratio") >= 1) || "低于前五日均量".equals(vol.optString("state")))
                return name + "上一完整日成交量未确认达到此前五日均量";
            long quoteAt = timestamp(intra.optString("asOf"));
            double average = row.optDouble("ma5"), price = intra.optDouble("price");
            if (!prior.equals(intra.optString("referenceAsOf")) || quoteAt < 0 || Math.abs(at - quoteAt) >= 180000
                    || !(average > 0 && average == intra.optDouble("referenceMa5") && price > 0)
                    || (i == 0 && price != quote.optDouble("last"))
                    || !(buy ? price > average : price < average)
                    || !position.equals(intra.optString("position"))) return name + "同期报价尚未确认在上一收盘五日线" + position;
            if (!bar.optBoolean("available") || !expected.equals(bar.optString("asOf")))
                return name + "缺少截至 " + hhmm(end) + " 的同期完整五分钟数据";
            if (!(bar.optDouble("slotVolumeRatio") >= 1 && bar.optDouble("cumulativeVolumeRatio") >= 1))
                return name + "最近五分钟或开盘以来成交量尚未确认达到历史同时段均量";
            String volumeTrend = bar.optString("volumeTrend");
            if (!movement.equals(bar.optString("priceTrend"))
                    || !("增强".equals(volumeTrend) || buy && "持平".equals(volumeTrend)))
                return name + "十五分钟价格" + movement + "、末段相对量" + (buy ? "未减弱" : "增强") + "的条件未同时成立";
        }
        return "";
    }

    /** A fixed prior-session MA5 may be used only on a verified comparable price basis. */
    private static double reference(JSONObject input, JSONObject order, JSONObject quote, String phase, long at, int minute) {
        JSONObject stock = child(child(input, "trends"), "stock"), intra = child(stock, "intraday");
        String code = order.optString("code"), day = stock.optString("asOf"), stamp = quote.optString("asOf");
        double ma = stock.optDouble("ma5"), last = quote.optDouble("last");
        if (at < 0 || !code.matches("[0-9]{6}") || !code.equals(stock.optString("code")) || !code.equals(quote.optString("code"))
                || !stock.optBoolean("available") || !(last > ma && ma > 0) || Double.isInfinite(last)) return Double.NaN;
        if (("收盘后".equals(phase) || "往日快照".equals(phase)) && minute >= 900 && stamp.startsWith(day + "T")
                && Math.abs(last - stock.optDouble("close")) <= 0.005) return ma;
        if ((LIVE.equals(phase) || "午休".equals(phase)) && PhoneMarket.lastCompletedDay(at).equals(day)
                && day.equals(intra.optString("referenceAsOf")) && stamp.equals(intra.optString("asOf"))
                && ma == intra.optDouble("referenceMa5") && last == intra.optDouble("price")) return ma;
        return Double.NaN;
    }

    static JSONObject assess(JSONObject input) throws JSONException {
        JSONObject order = child(input, "order"), quote = child(input, "market"), plan = child(input, "plan");
        String side = order.optString("side"), stamp = quote.optString("asOf");
        long at = timestamp(stamp);
        Calendar clock = Calendar.getInstance(CN);
        clock.setTimeInMillis(at);
        int minute = PhoneMarket.minutes(clock);
        String phase = phase(quote, at, minute);
        JSONObject out = new JSONObject().put("phase", phase).put("buyReady", false).put("sellReady", false);
        boolean buy = "买入".equals(side);
        if (!buy && !"卖出".equals(side)) return out.put("timing", "先核对委托方向，再判断买卖时机。")
                .put("invalidation", "买卖方向确认前，本单没有可执行的入场或退出条件。");
        String state = PositionSizing.noteRestriction(input, order);
        boolean restricted = "锁仓".equals(state) || (buy ? "停买" : "停卖").equals(state);
        String reason = plan.optString("sellReason");
        boolean protect = !buy && "触发退出条件".equals(reason), reduce = !buy && "主动降低风险".equals(reason);
        String invalid = buy ? "下一次复核若个股回到上一完整交易日五日线或以下，或近十五分钟涨势中断，停止后续新增。"
                : protect ? "先核对原退出条件的标的、触发值与可卖股数；若触发记录有误，撤销这次按计划退出的依据。"
                : reduce ? "实际剩余仓位已达到降风险目标时，停止追加减仓。"
                : "若复核时个股回到上一收盘五日线或以上，或近十五分钟下跌且相对量增强的条件消失，停止按此弱势信号追加卖出。";
        double ref = buy ? reference(input, order, quote, phase, at, minute) : Double.NaN;
        if (ref > 0) {
            String day = child(child(input, "trends"), "stock").optString("asOf");
            invalid += "以 " + day + " 的五日线 " + BigDecimal.valueOf(ref).stripTrailingZeros().toPlainString()
                    + " 元为固定观察值。下一交易日收盘若回到该值或以下，本次趋势入场依据失效。该值用于复核收盘，实际退出价取决于成交。";
            out.put("invalidationPrice", ref);
        }
        out.put("invalidation", invalid);
        String timing, next;
        if (restricted || !buy && (order.optDouble("heldShares") == 0 || order.optDouble("sellableShares") == 0)) {
            String restriction = restricted ? "笔记标有" + state + "，先核对现行限制" : "本股当前可卖股数为零";
            next = restricted ? "先核对笔记中的交易限制是否已解除。" : "先查询券商显示的可卖股数。";
            timing = (protect ? "已标记保护性退出。" : reduce ? "已选择主动降风险。" : "") + restriction + "，当前委托先不提交。";
        } else if (protect || reduce) {
            boolean open = LIVE.equals(phase) || "开盘集合竞价".equals(phase) || "收盘集合竞价".equals(phase);
            out.put("sellReady", open);
            next = open ? "向券商核对可卖股数和拟卖数量，再按退出计划处理。" : "在下一可申报时段核对可卖股数和拟卖数量。";
            timing = (protect ? "已标记退出条件触发，按原计划核对拟退及可卖股数。" : "已选择主动降风险，按目标剩余仓位核对拟减及可卖股数。")
                    + (open ? "当前可核对券商允许的申报方式后处理。" : "现在核对可卖额度，在券商允许申报的时段处理。")
                    + "无需等待下一根五分钟线。";
        } else if (buy && ("未满足".equals(plan.optString("entry")) || "还不确定".equals(plan.optString("entry"))
                || "还没定".equals(plan.optString("exit")))) {
            next = "核对入场和退出条件后再评估这笔委托。";
            timing = "本次先不新增，先确认入场条件已满足并写明退出条件。" + recheck(phase, minute);
        } else if (!LIVE.equals(phase)) {
            next = recheck(phase, minute);
            timing = phase + "仅作时点参考，" + (buy ? "现在不新增。" : "暂不据此作技术性减仓。") + next;
        } else {
            String gap = marketGap(input, buy, stamp.substring(0, 10), at, minute);
            next = recheck(phase, minute);
            if (gap.isEmpty()) {
                out.put(buy ? "buyReady" : "sellReady", true);
                next = buy ? "核对入场价、可用资金和风险预算。" : "核对减仓理由和券商显示的可卖股数。";
                String time = hhmm((minute - 1) / 5 * 5);
                timing = "截至 " + time + " 的三层价量已确认" + (buy ? "同向走强。现在可核对入场计划、收益风险比与试仓额度，均满足后再考虑首笔。"
                        : "同向走弱。现在可核对减仓理由与可卖股数，按计划分批处理。");
            } else timing = gap + "，" + (buy ? "现在不新增。" : "暂不据此减仓。") + recheck(phase, minute);
        }
        return out.put("timing", timing).put("nextCheck", next);
    }
}
