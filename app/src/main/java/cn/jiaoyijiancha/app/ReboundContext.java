package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Prior twenty completed close-to-close returns and the following one or two CSI300 repair sessions. */
final class ReboundContext {
    private ReboundContext() {}

    private static double validClose(JSONArray bar) {
        if (bar == null) return Double.NaN;
        BigDecimal open = TrendContext.number(bar.optString(1)), close = TrendContext.number(bar.optString(2)),
                high = TrendContext.number(bar.optString(3)), low = TrendContext.number(bar.optString(4)),
                volume = TrendContext.number(bar.optString(5));
        if (open == null || close == null || high == null || low == null || volume == null ||
                volume.signum() <= 0 || low.signum() <= 0 || low.compareTo(open.min(close)) > 0 ||
                high.compareTo(open.max(close)) < 0) return Double.NaN;
        return close.doubleValue();
    }

    private static double change(double end, double start) { return (end / start - 1) * 100; }
    private static double rounded(double pct) { return Math.round(pct * 100) / 100.0; }
    private static String signed(double pct) { return String.format(Locale.ROOT,"%+.2f%%", pct); }

    private static long liveTime(JSONObject verified, long now) {
        JSONObject live = verified.optJSONObject("intraday");
        if (live == null || !(live.optDouble("price") > 0) || !verified.optString("asOf").equals(live.optString("referenceAsOf"))) return -1;
        long at = TradeTiming.timestamp(live.optString("asOf"));
        if (at > now || !PhoneMarket.comparableSnapshot(at, now, 180000) ||
                !PhoneMarket.iso(now).substring(0,10).equals(live.optString("asOf").substring(0,10))) return -1;
        return at;
    }

    /** All rows are aligned by their actual dates. Missing sector bars can only suppress the sector comparison. */
    private static double[] prices(JSONArray[] rows, String[] dates, int offset, JSONObject verified, boolean live) {
        double[] prices = new double[dates.length];
        java.util.Arrays.fill(prices, Double.NaN);
        if (offset == 1 && live) prices[0] = verified.optJSONObject("intraday").optDouble("price");
        for (int i = offset; i < dates.length && i-offset < rows.length; i++) {
            JSONArray row = rows[i-offset];
            if (row != null && dates[i].equals(row.optString(0))) prices[i] = validClose(row);
        }
        return prices;
    }

    private static JSONObject leg(double[] prices, int trigger) throws JSONException {
        int prior = trigger + 1, base = prior + 20;
        for (int i = 0; i <= base; i++) if (!(prices[i] > 0)) return null;
        JSONObject out = new JSONObject().put("prior20Pct", rounded(change(prices[prior],prices[base])))
                .put("repairPct", rounded(change(prices[0],prices[prior])));
        if (trigger == 1) out.put("triggerDayPct", rounded(change(prices[1],prices[prior])));
        return out;
    }

    /** A dated official index quote can still describe its own day if the full industry series failed. */
    static void addSectorSpot(JSONObject result, JSONObject sector, long now) throws JSONException {
        if (result == null || result.has("sector") || !sector.optString("boardCode").matches("BK[0-9]{4,6}")
                || sector.optString("name").isEmpty()) return;
        String stamp = sector.optString("asOf"), asOf = result.optString("asOf");
        long at = TradeTiming.timestamp(stamp);
        double last = sector.optDouble("boardLast"), prev = sector.optDouble("boardPreviousClose"), pct = sector.optDouble("boardChangePct");
        if (at != sector.optLong("quoteTimeMs") || !PhoneMarket.comparableSnapshot(at,now,180000) ||
                !asOf.substring(0,10).equals(stamp.substring(0,10)) || !(last > 0 && prev > 0 && Math.abs(change(last,prev)-pct) <= .08)) return;
        if (result.optBoolean("live") ? Math.abs(TradeTiming.timestamp(asOf)-at) >= 180000 : stamp.substring(11,19).compareTo("15:00:00") < 0) return;
        result.put("sectorName",sector.getString("name")).put("sectorDayPct",rounded(pct)).put("sectorDayAsOf",stamp);
        result.put("summary",summary(result));
    }

    static void addSectorHistory(JSONObject result, JSONObject flow, JSONObject sector, long now) throws JSONException {
        if (result == null || result.has("sector") || flow == null || sector == null ||
                !sector.optString("boardCode").matches("BK[0-9]{4,6}") || !sector.optString("boardCode").equals(flow.optString("boardCode")) ||
                sector.optString("name").isEmpty() || !sector.optString("name").equals(flow.optString("boardName"))) return;
        JSONObject closes = flow.optJSONObject("verifiedBoardCloses");
        if (closes == null) return;
        String end = result.getString("asOf").substring(0,10), triggerDay = result.getString("triggerDate");
        int trigger = end.equals(triggerDay) ? 0 : 1;
        String[] dates = new String[22+trigger];
        double[] prices = new double[dates.length];
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(TrendContext.parse(end,"yyyy-MM-dd"));
        for (int i=0; i<dates.length; i++) {
            dates[i] = PhoneMarket.iso(day.getTimeInMillis()).substring(0,10);
            prices[i] = closes.optDouble(dates[i]);
            do { day.add(Calendar.DAY_OF_MONTH,-1); } while (!PhoneMarket.session(day));
        }
        if (!dates[trigger].equals(triggerDay) || !dates[trigger+1].equals(result.getString("priorThrough"))
                || !dates[dates.length-1].equals(result.getString("priorBase"))) return;
        if (result.getBoolean("live") || !(prices[0] > 0)) {
            // Match the independent one-day quote to the preceding verified industry close.
            addSectorSpot(result,sector,now);
            if (!result.has("sectorDayPct") || !(prices[1] > 0) ||
                    !TrendContext.samePrice(TrendContext.number(sector.optString("boardPreviousClose")), BigDecimal.valueOf(prices[1]))) return;
            prices[0] = sector.getDouble("boardLast");
        }
        JSONObject board = leg(prices,trigger);
        if (board == null) return;
        result.remove("sectorDayPct");
        result.remove("sectorDayAsOf");
        result.put("sectorName",sector.getString("name")).put("sector",board);
        result.put("summary",summary(result));
    }

    private static String summary(JSONObject out) throws JSONException {
        JSONObject tape = out.getJSONObject("market"), target = out.getJSONObject("stock"), board = out.optJSONObject("sector");
        boolean live = out.getBoolean("live");
        String trigger = out.getString("triggerDate"), stamp = out.getString("asOf"), sector = out.optString("sectorName");
        String band = "5%".equals(out.getString("band")) ? "较深回落（5%档）" : "较浅回落（3%观察档）";
        String prior = "沪深300在" + out.getString("priorBase") + "至" + out.getString("priorThrough") + "的20个交易日累计"
                + signed(tape.getDouble("prior20Pct")) + "，属" + band + "。个股同期" + signed(target.getDouble("prior20Pct"));
        if (board != null) prior += "，" + sector + signed(board.getDouble("prior20Pct"));
        double rise = tape.optDouble("triggerDayPct",tape.getDouble("repairPct"));
        String repair = trigger + (live && stamp.startsWith(trigger) ? "盘中" : "收盘") + "沪深300" + signed(rise) + "。截至"
                + (live ? stamp.substring(0,16).replace('T',' ') + "（盘中）" : stamp + "收盘") + "，从匹配日前收盘起沪深300累计"
                + signed(tape.getDouble("repairPct")) + "、个股" + signed(target.getDouble("repairPct"))
                + (board == null ? "。行业区间涨跌待核。" : "、" + sector + signed(board.getDouble("repairPct")) + "。");
        String gap = String.format(Locale.ROOT,"个股相对指数的涨跌幅差由前期 %+.2f 个百分点变为修复期 %+.2f 个百分点。",
                target.getDouble("priorVsMarketPp"),target.getDouble("repairVsMarketPp"));
        if (out.has("sectorDayPct")) gap += out.getString("sectorDayAsOf").substring(0,16).replace('T',' ') + "，"
                + sector + "指数单日较昨收" + signed(out.getDouble("sectorDayPct")) + "。";
        return prior + "。" + repair + gap;
    }

    static JSONObject observe(JSONArray[] stockRows, JSONArray[] sectorRows, JSONArray[] marketRows,
                              JSONObject stock, JSONObject sector, JSONObject market, long now) throws JSONException {
        if (!"000300".equals(market.optString("code")) || !stock.optBoolean("available") || !market.optBoolean("available")) return null;
        long stockAt = liveTime(stock,now), boardAt = liveTime(sector,now), marketAt = liveTime(market,now);
        boolean live = marketAt > 0 && stockAt > 0 && Math.abs(stockAt-marketAt) < 180000;
        int offset = live ? 1 : 0;
        if (marketRows.length + offset < 22 || stockRows.length + offset < 22) return null;
        String[] dates = new String[marketRows.length + offset];
        if (live) dates[0] = PhoneMarket.iso(marketAt).substring(0,10);
        for (int i = offset; i < dates.length; i++) dates[i] = marketRows[i-offset].getString(0);
        if (live && dates[0].compareTo(dates[1]) <= 0) return null;
        double[] m = prices(marketRows,dates,offset,market,live), s = prices(stockRows,dates,offset,stock,live);
        boolean boardLive = live && boardAt > 0 && Math.abs(boardAt-stockAt) < 180000 && Math.abs(boardAt-marketAt) < 180000;
        double[] b = prices(sectorRows,dates,offset,sector,boardLive);
        // Check the preceding session first so day two keeps the original pre-rebound baseline.
        for (int trigger = 1; trigger >= 0; trigger--) {
            int prior = trigger + 1, base = prior + 20;
            if (base >= m.length) continue;
            double drop = change(m[prior],m[base]), rise = change(m[trigger],m[prior]);
            if (!(drop <= -3 + 1e-9 && rise >= 1 - 1e-9)) continue;
            JSONObject tape = leg(m,trigger), target = leg(s,trigger), board = leg(b,trigger);
            if (tape == null || target == null) return null;
            boolean deep = drop <= -5 + 1e-9;
            String stamp = live ? PhoneMarket.iso(Math.min(stockAt,marketAt)) : dates[0];
            String phase = trigger == 0 ? "匹配日" : "匹配日后第1个交易日";
            String sectorName = sector.optString("name");
            double preGap = rounded(change(s[prior],s[base]) - drop);
            double repairGap = rounded(change(s[0],s[prior]) - change(m[0],m[prior]));
            target.put("priorVsMarketPp",preGap).put("repairVsMarketPp",repairGap);
            JSONObject out = new JSONObject().put("benchmark","沪深300").put("benchmarkCode","000300")
                    .put("band",deep ? "5%" : "3%").put("phase",phase).put("live",live).put("triggerDate",dates[trigger])
                    .put("asOf",stamp).put("priorBase",dates[base]).put("priorThrough",dates[prior])
                    .put("market",tape).put("stock",target);
            if (board != null) out.put("sector",board).put("sectorName",sectorName);
            return out.put("summary",summary(out));
        }
        return null;
    }
}
