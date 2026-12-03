package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Six completed mainland sessions for the two overlapping MA5s and the prior-five volume baseline. */
final class TrendContext {
    private static final TimeZone CN = TimeZone.getTimeZone("Asia/Shanghai");
    private static final BigDecimal FIVE = BigDecimal.valueOf(5);
    private static final BigDecimal TEN = BigDecimal.valueOf(10);
    private static final BigDecimal TWENTY = BigDecimal.valueOf(20);
    private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,15}(\\.[0-9]{1,8})?");
    private static final String TX = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=";
    private static final String EM = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=";
    private static final String KLINE = "&klt=101&end=20500101&lmt=25&fields1=f1,f2,f3,f4,f5,f6"
            + "&fields2=f51,f52,f53,f54,f55,f56&fqt=";

    private TrendContext() {}

    private static SimpleDateFormat format(String pattern) {
        SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.ROOT);
        f.setTimeZone(CN);
        f.setLenient(false);
        return f;
    }

    static long parse(String value, String pattern) {
        ParsePosition pos = new ParsePosition(0);
        Date d = format(pattern).parse(value, pos);
        return d == null || pos.getIndex() != value.length() ? -1 : d.getTime();
    }

    static BigDecimal number(String text) {
        if (!DECIMAL.matcher(text).matches()) return null;
        return new BigDecimal(text);
    }

    static final class History {
        final JSONArray bars;
        final String source;
        History(JSONArray bars, String source) { this.bars = bars; this.source = source; }
    }

    static History east(JSONObject reply, String secid, String boardName) {
        return east(reply,secid,boardName,30);
    }
    static History east(JSONObject reply, String secid, String boardName, int maxBars) {
        JSONObject d = reply.optJSONObject("data");
        if (reply.optInt("rc", -1) != 0 || d == null
                || !secid.equals(d.optString("market") + "." + d.optString("code"))
                || (!boardName.isEmpty() && !boardName.equals(d.optString("name")))) return null;
        JSONArray lines = d.optJSONArray("klines"), rows = new JSONArray();
        if (lines == null || lines.length() < 6 || lines.length() > maxBars) return null;
        for (int i = 0; i < lines.length(); i++) {
            String[] fields = lines.optString(i).split(",", -1);
            if (fields.length != 6) return null;
            rows.put(new JSONArray(Arrays.asList(fields)));
        }
        return new History(rows, "东方财富日K线");
    }

    static History tencent(JSONObject reply, String symbol, boolean equity) {
        return tencent(reply,symbol,equity,30);
    }
    static History tencent(JSONObject reply, String symbol, boolean equity, int maxBars) {
        JSONObject d = reply.optJSONObject("data");
        JSONObject s = d == null ? null : d.optJSONObject(symbol);
        if (reply.optInt("code", -1) != 0 || s == null) return null;
        JSONArray bars = s.optJSONArray(equity ? "qfqday" : "day");
        return bars == null || bars.length() < 6 || bars.length() > maxBars ? null : new History(bars, "腾讯证券日K线");
    }

    private static History fetch(String symbol, String secid, String boardName, boolean stock, long deadline)
            throws InterruptedIOException {
        if (secid.isEmpty()) return null;
        if (!symbol.isEmpty() && !symbol.startsWith("bj")) {
            History result = tencent(SectorMembers.read(TX + symbol + ",day,,,25,qfq", deadline), symbol, stock);
            if (result != null) return result;
        }
        History rows = east(SectorMembers.read(EM + secid + KLINE + (stock ? "1" : "0"), deadline), secid, boardName);
        if (rows == null && secid.startsWith("90.")) {
            // A public history request can end without a response. A single retry shares the original deadline.
            rows = east(SectorMembers.read(EM + secid + KLINE + "0", deadline), secid, boardName);
        }
        return rows;
    }

    static JSONObject lookup(String code, JSONObject quote, JSONObject sector, long now)
            throws JSONException, InterruptedIOException {
        String symbol;
        try { symbol = PhoneMarket.symbol(code == null ? "" : code); }
        catch (IOException unsupported) { symbol = ""; }
        String benchmark = symbol.isEmpty() ? "" : PhoneMarket.benchmark(symbol);
        HistoricalQuoteCache.observe(symbol, quote.optDouble("last"), quote.optDouble("previousClose"),
                TradeTiming.timestamp(quote.optString("asOf")), now);
        String board = sector.optString("boardCode");
        if (!board.matches("BK[0-9]{4,6}") || sector.optString("name").isEmpty()) board = "";
        String[] symbols = {benchmark, "", symbol, "sh000300"};
        String[] ids = {id(benchmark), board.isEmpty() ? "" : "90." + board, id(symbol), "1.000300"};
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5600);
        ExecutorService pool = Executors.newFixedThreadPool(symbols.length);
        History[] rows = new History[symbols.length];
        try {
            List<Callable<History>> tasks = new ArrayList<>();
            for (int i = 0; i < rows.length; i++) {
                int k = i;
                tasks.add(() -> fetch(symbols[k], ids[k], k == 1 ? sector.optString("name") : "", k == 2, deadline));
            }
            List<Future<History>> result = pool.invokeAll(tasks, 5800, TimeUnit.MILLISECONDS);
            for (int i = 0; i < rows.length; i++) {
                if (result.get(i).isCancelled()) continue;
                try { rows[i] = result.get(i).get(); }
                catch (ExecutionException failed) { /* Individual gaps are reported below. */ }
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("本次分析已取消。");
        } finally {
            pool.shutdownNow();
        }
        return assemble(code, quote, sector, rows, now);
    }

    private static String id(String symbol) {
        return symbol.isEmpty() ? "" : (symbol.startsWith("sh") ? "1." : "0.") + symbol.substring(2);
    }

    private static JSONObject missing(String code, String name, String why) throws JSONException {
        return new JSONObject().put("available", false).put("code", code).put("name", name).put("reason", why)
                .put("volume", new JSONObject().put("available", false).put("reason", why));
    }

    static boolean samePrice(BigDecimal a, BigDecimal b) {
        // Quotes and adjusted bars may use different published decimal precision.
        return a != null && b != null && a.subtract(b).abs().compareTo(new BigDecimal("0.005")) <= 0;
    }

    private static String position(BigDecimal price, BigDecimal average) {
        int cmp = price.compareTo(average);
        return cmp > 0 ? "上方" : cmp < 0 ? "下方" : "持平";
    }

    private static JSONObject volume(BigDecimal[] volumes, String day) throws JSONException {
        BigDecimal prior = BigDecimal.ZERO;
        for (int i = 0; i < 6; i++) {
            if (volumes[i] == null || volumes[i].signum() <= 0) {
                return new JSONObject().put("available", false).put("reason", "六个完整交易日的成交量不齐。");
            }
            if (i < 5) prior = prior.add(volumes[i]);
        }
        BigDecimal mean = prior.divide(FIVE), last = volumes[5];
        int cmp = last.compareTo(mean);
        return new JSONObject().put("available", true).put("asOf", day).put("unit", "手")
                .put("value", last.doubleValue()).put("prior5Mean", mean.doubleValue())
                .put("ratio", last.divide(mean, 4, RoundingMode.HALF_UP).doubleValue())
                .put("state", cmp > 0 ? "高于前五日均量" : cmp < 0 ? "低于前五日均量" : "与前五日均量持平")
                .put("basis", "当日实际成交量与此前五个完整交易日的日均成交量比较");
    }

    private static String quoteTime(JSONObject q, String code, long now) {
        if (q == null || !code.equals(q.optString("code"))) return "";
        String stamp = q.optString("asOf");
        if (!stamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\+08:00")) return "";
        long epoch = parse(stamp, "yyyy-MM-dd'T'HH:mm:ss'+08:00'");
        return epoch >= 0 && epoch <= now + 90000 ? stamp : "";
    }

    private static boolean intraday(String stamp, long now) {
        return !stamp.isEmpty() && PhoneMarket.comparableSnapshot(parse(stamp, "yyyy-MM-dd'T'HH:mm:ss'+08:00'"), now, 180000);
    }

    private static JSONObject measure(String code, String name, History h, JSONObject quote, boolean equity,
                                      String expected, JSONArray marketDates, long now) throws JSONException {
        if (h == null) return missing(code, name, "未取得可核验的六个交易日行情。");
        String today = PhoneMarket.iso(now).substring(0, 10);
        String stamp = quoteTime(quote, code, now);
        String previous = "";
        int end = -1;
        Calendar cal = Calendar.getInstance(CN);
        for (int i = 0; i < h.bars.length(); i++) {
            JSONArray row = h.bars.optJSONArray(i);
            String date = row == null ? "" : row.optString(0);
            long dateMs = parse(date, "yyyy-MM-dd");
            cal.setTimeInMillis(dateMs);
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || dateMs < 0 || !PhoneMarket.session(cal)
                    || date.compareTo(previous) <= 0 || date.compareTo(today) > 0) {
                return missing(code, name, "日线含异常、重复或未到的交易日期。");
            }
            previous = date;
            if (expected.equals(date)) end = i;
        }
        if (end < 5) return missing(code, name, "最近完整交易日数据过期或六日样本不足，预期截至" + expected + "。");
        JSONArray dates = new JSONArray();
        BigDecimal[] closes = new BigDecimal[6], volumes = new BigDecimal[6];
        BigDecimal recent5High = null, recent5Low = null, trSum = BigDecimal.ZERO;
        boolean validRange = true;
        for (int i = 0; i < 6; i++) {
            JSONArray row = h.bars.getJSONArray(end - 5 + i);
            String date = row.getString(0);
            if (marketDates != null && !date.equals(marketDates.optString(i))) {
                return missing(code, name, "六日样本与大盘交易日期不一致，可能存在停牌或数据缺口。");
            }
            BigDecimal close = number(row.optString(2)), vol = number(row.optString(5));
            if (close == null || close.signum() <= 0 || (vol != null && vol.signum() == 0)) {
                return missing(code, name, "六日样本含无效收盘价或零成交日。");
            }
            if (i >= 1 && validRange) {
                BigDecimal high = number(row.optString(3)), low = number(row.optString(4));
                if (high != null && low != null && low.signum() > 0 && high.compareTo(low) >= 0
                        && high.compareTo(close) >= 0 && low.compareTo(close) <= 0) {
                    recent5High = recent5High == null || high.compareTo(recent5High) > 0 ? high : recent5High;
                    recent5Low = recent5Low == null || low.compareTo(recent5Low) < 0 ? low : recent5Low;
                    BigDecimal prevClose = closes[i - 1];
                    BigDecimal tr = high.subtract(low)
                            .max(high.subtract(prevClose).abs())
                            .max(low.subtract(prevClose).abs());
                    trSum = trSum.add(tr);
                } else {
                    validRange = false;
                }
            }
            closes[i] = close;
            volumes[i] = vol;
            dates.put(date);
        }
        // For the published calendar year, detect even a common feed gap across all three series.
        if (expected.startsWith("2026-")) {
            cal.setTimeInMillis(parse(expected, "yyyy-MM-dd"));
            for (int i = 5; i >= 0 && cal.get(Calendar.YEAR) == 2026; i--) {
                if (!dates.getString(i).equals(format("yyyy-MM-dd").format(cal.getTime()))) {
                    return missing(code, name, "六日样本缺少应有交易日。");
                }
                do { cal.add(Calendar.DAY_OF_MONTH, -1); } while (!PhoneMarket.session(cal));
            }
        }
        BigDecimal close = closes[5];
        BigDecimal last = quote == null ? null : number(quote.optString("last"));
        if (today.equals(expected) && (!stamp.startsWith(today) || stamp.substring(11, 19).compareTo("15:00:00") < 0
                || !samePrice(last, close))) return missing(code, name, "今日收盘时间或收盘点位尚未与行情快照核对。");
        BigDecimal current = BigDecimal.ZERO, prior = BigDecimal.ZERO;
        for (int i = 0; i < 5; i++) {
            prior = prior.add(closes[i]);
            current = current.add(closes[i + 1]);
        }
        current = current.divide(FIVE);
        prior = prior.divide(FIVE);
        int slope = current.compareTo(prior);
        JSONObject out = new JSONObject().put("available", true).put("code", code).put("name", name)
                .put("asOf", expected).put("dates", dates).put("source", h.source)
                .put("basis", equity ? "个股前复权收盘价" : "指数收盘点位")
                .put("close", close.doubleValue()).put("ma5", current.doubleValue()).put("previousMa5", prior.doubleValue())
                .put("previousAsOf", dates.getString(4)).put("previousClose", closes[4].doubleValue())
                .put("position", position(close, current)).put("direction", slope > 0 ? "向上" : slope < 0 ? "向下" : "走平")
                .put("volume", volume(volumes, expected));
        if (validRange && recent5High != null && recent5Low != null) {
            BigDecimal atr5 = trSum.divide(FIVE, 4, RoundingMode.HALF_UP);
            BigDecimal atr5Pct = atr5.multiply(BigDecimal.valueOf(100)).divide(close, 2, RoundingMode.HALF_UP);
            out.put("recent5High", recent5High.doubleValue()).put("recent5Low", recent5Low.doubleValue())
                    .put("atr5", atr5.doubleValue()).put("atr5Pct", atr5Pct.doubleValue());
        }
        enrichMultiPeriod(out, h.bars, end);
        if (!today.equals(expected) && intraday(stamp, now) && last != null && last.signum() > 0
                && samePrice(close, number(quote.optString("previousClose")))) {
            out.put("intraday", new JSONObject().put("asOf", stamp).put("price", last.doubleValue())
                    .put("referenceMa5", current.doubleValue()).put("referenceAsOf", expected)
                    .put("position", position(last, current)).put("basis", "盘中价格对上一完整交易日MA5，尚未收盘"));
        }
        return out;
    }

    private static void enrichMultiPeriod(JSONObject out, JSONArray bars, int end) throws JSONException {
        if (end >= 9) {
            BigDecimal sum10 = BigDecimal.ZERO;
            boolean ok10 = true;
            for (int i = end - 9; i <= end; i++) {
                BigDecimal c = number(bars.getJSONArray(i).optString(2));
                if (c == null || c.signum() <= 0) { ok10 = false; break; }
                sum10 = sum10.add(c);
            }
            if (ok10) out.put("ma10", sum10.divide(TEN, 4, RoundingMode.HALF_UP).doubleValue());
        }
        if (end >= 19) {
            BigDecimal sum20 = BigDecimal.ZERO, high20 = null, low20 = null;
            boolean ok20 = true, range20 = true;
            for (int i = end - 19; i <= end; i++) {
                JSONArray row = bars.getJSONArray(i);
                BigDecimal c = number(row.optString(2)), h = number(row.optString(3)), l = number(row.optString(4));
                if (c == null || c.signum() <= 0) { ok20 = false; break; }
                sum20 = sum20.add(c);
                if (range20 && h != null && l != null && l.signum() > 0 && h.compareTo(l) >= 0
                        && h.compareTo(c) >= 0 && l.compareTo(c) <= 0) {
                    high20 = high20 == null || h.compareTo(high20) > 0 ? h : high20;
                    low20 = low20 == null || l.compareTo(low20) < 0 ? l : low20;
                } else {
                    range20 = false;
                }
            }
            if (ok20) {
                out.put("ma20", sum20.divide(TWENTY, 4, RoundingMode.HALF_UP).doubleValue());
                if (range20 && high20 != null && low20 != null) {
                    out.put("recent20High", high20.doubleValue()).put("recent20Low", low20.doubleValue());
                }
            }
        }
    }

    /** Newest first. The extra session supplies the first close-to-close return's baseline. */
    private static String[] completedDates(String asOf) {
        Calendar day = Calendar.getInstance(CN);
        day.setTimeInMillis(parse(asOf, "yyyy-MM-dd"));
        SimpleDateFormat dateFormat = format("yyyy-MM-dd");
        String[] dates = new String[23];
        for (int i = 0; i < dates.length; i++) {
            dates[i] = dateFormat.format(day.getTime());
            do { day.add(Calendar.DAY_OF_MONTH, -1); } while (!PhoneMarket.session(day));
        }
        return dates;
    }

    /** Keep only the contiguous, date-matched suffix ending on the verified completed session. */
    private static JSONArray[] window(History history, JSONObject verified, String[] dates) {
        if (!verified.optBoolean("available") || history == null) return new JSONArray[0];
        JSONArray[] out = new JSONArray[dates.length];
        int end = history.bars.length() - 1, count = 0;
        while (end >= 0 && history.bars.optJSONArray(end).optString(0).compareTo(dates[0]) > 0) end--;
        while (count < dates.length && end >= 0) {
            JSONArray row = history.bars.optJSONArray(end--);
            if (row == null || !dates[count].equals(row.optString(0))) break;
            out[count++] = row;
        }
        return Arrays.copyOf(out, count);
    }

    /** Compare adjusted stock returns with one benchmark over twenty completed, consecutive sessions. */
    private static JSONObject relativeStrength(JSONArray[] stock, JSONArray[] benchmark, String asOf, String benchmarkName) throws JSONException {
        if (stock.length < 21 || benchmark.length < 21) return null;
        int up = 0, down = 0, lag = 0, follow = 0;
        double nextStock = 0, nextBoard = 0;
        for (int offset = 0; offset <= 20; offset++) {
            JSONArray sr = stock[offset], br = benchmark[offset];
            BigDecimal sc = number(sr.optString(2)), bc = number(br.optString(2));
            BigDecimal sv = number(sr.optString(5)), bv = number(br.optString(5));
            if (sc == null || bc == null || sc.signum() <= 0 || bc.signum() <= 0
                    || sv == null || bv == null || sv.signum() <= 0 || bv.signum() <= 0) return null;
            double stockClose = sc.doubleValue(), boardClose = bc.doubleValue();
            if (offset > 0) {
                double stockReturn = (nextStock / stockClose - 1) * 100;
                double boardReturn = (nextBoard / boardClose - 1) * 100;
                if (boardReturn > 0) {
                    up++;
                    if (boardReturn - stockReturn >= 0.5 - 1e-9) lag++;
                } else if (boardReturn < 0) {
                    down++;
                    if (stockReturn < 0) follow++;
                }
            }
            nextStock = stockClose;
            nextBoard = boardClose;
        }
        if (up < 4 || down < 4) return null;
        boolean weak = 3 * lag >= 2 * up && 3 * follow >= 2 * down;
        String from = stock[19].getString(0);
        String summary = from + " 至 " + asOf + " 的20个完整交易日，" + benchmarkName + "上涨" + up + "日，个股有"
                + lag + "日跑输至少0.5个百分点；该指数下跌" + down + "日，个股有" + follow + "日同跌。"
                + (weak ? "两项占比均达到三分之二，近期样本的相对表现偏弱。" : "两项占比尚未同时达到三分之二。");
        return new JSONObject().put("benchmark", benchmarkName).put("from", from).put("to", asOf).put("upDays", up).put("lagDays", lag)
                .put("downDays", down).put("followDownDays", follow)
                .put("lagOnRalliesAndFallsOnDeclines", weak).put("summary", summary);
    }

    static JSONObject assemble(String code, JSONObject quote, JSONObject sector, History[] history, long now)
            throws JSONException {
        String expected = PhoneMarket.lastCompletedDay(now);
        String symbol;
        try { symbol = PhoneMarket.symbol(code == null ? "" : code); }
        catch (IOException invalid) { symbol = ""; }
        String marketSymbol = symbol.isEmpty() ? "" : PhoneMarket.benchmark(symbol);
        String marketCode = marketSymbol.isEmpty() ? "" : marketSymbol.substring(2);
        String marketName = marketSymbol.startsWith("sh") ? "上证指数" : marketSymbol.startsWith("sz") ? "深证成指"
                : marketSymbol.startsWith("bj") ? "北证50" : "大盘指数";
        JSONObject market = measure(marketCode, marketName, history[0], quote.optJSONObject("benchmark"), false,
                expected, null, now);
        JSONArray dates = market.optJSONArray("dates");
        String boardCode = sector.optString("boardCode"), boardName = sector.optString("name", "行业板块");
        JSONObject boardQuote = new JSONObject().put("code", boardCode).put("asOf", sector.optString("asOf"))
                .put("last", sector.opt("boardLast")).put("previousClose", sector.opt("boardPreviousClose"));
        JSONObject board = boardCode.matches("BK[0-9]{4,6}") && !boardName.isEmpty()
                ? measure(boardCode, boardName, history[1], boardQuote, false, expected, dates, now)
                : missing("", boardName, "未核实行业指数代码。");
        JSONObject stock = measure(code, quote.optString("name", "个股"), history[2], quote, true, expected, dates, now);
        if (stock.optBoolean("available")) {
            long quoteMs = TradeTiming.timestamp(quote.optString("asOf"));
            stock.put("payoffLevels", ScreenerPayoff.levels(history[2], quote.optDouble("last"),
                    quote.optDouble("previousClose"), quoteMs, now));
        }
        if (!marketSymbol.isEmpty()) market.put("sourceUrl", "东方财富日K线".equals(market.optString("source"))
                ? "https://quote.eastmoney.com/zs" + marketCode + ".html" : "https://gu.qq.com/" + marketSymbol + "/zs");
        if (!symbol.isEmpty()) stock.put("sourceUrl", "东方财富日K线".equals(stock.optString("source"))
                ? "https://quote.eastmoney.com/" + symbol + ".html" : "https://gu.qq.com/" + symbol);
        if (boardCode.matches("BK[0-9]{4,6}")) board.put("sourceUrl", "https://quote.eastmoney.com/bk/90." + boardCode + ".html");
        JSONObject[] series = {market, board, stock};
        String[] labels = {"大盘", "板块", "个股"};
        boolean aligned = true;
        StringBuilder summary = new StringBuilder();
        for (int i = 0; i < series.length; i++) {
            JSONObject s = series[i];
            if (i > 0) summary.append("；");
            summary.append(labels[i]).append(" ").append(s.optString("name")).append(" ");
            if (!s.optBoolean("available")) {
                aligned = false;
                String reason = s.optString("reason");
                summary.append(reason.endsWith("。") ? reason.substring(0, reason.length() - 1) : reason);
                continue;
            }
            summary.append(s.optString("asOf")).append(" 收盘价")
                    .append("持平".equals(s.optString("position")) ? "与五日线持平" : "在五日线" + s.optString("position"))
                    .append("，MA5 ").append(s.optString("ma5")).append(" ").append(s.optString("direction"));
            JSONObject vol = s.optJSONObject("volume");
            if (vol.optBoolean("available")) summary.append("，成交量为前五日均量的").append(vol.optString("ratio")).append("倍");
            else summary.append("，成交量缺失");
        }
        String[] sessions = completedDates(expected);
        JSONArray[] stockDays = window(history[2], stock, sessions);
        JSONArray[] marketDays = window(history[0], market, sessions);
        JSONArray[] boardDays = window(history[1], board, sessions);
        JSONObject rebound = null, comparison = null;
        if (history.length > 3 && history[3] != null) {
            JSONObject csi = measure("000300", "沪深300", history[3], quote.optJSONObject("csi300"), false, expected, null, now);
            JSONArray[] csiDays = window(history[3], csi, sessions);
            comparison = OrderComparison.history(code,stock,stockDays,board,boardDays,csi,csiDays,now);
            rebound = ReboundContext.observe(stockDays, boardDays, csiDays, stock, board, csi, now);
            ReboundContext.addSectorSpot(rebound,sector,now);
        }
        return new JSONObject().put("market", market).put("sector", board).put("stock", stock)
                .put("reboundWindow", rebound).put("orderRecovery",comparison)
                .put("relativeStrength", relativeStrength(stockDays, boardDays, expected, "行业指数（" + boardName + "）"))
                .put("relativeToMarket", relativeStrength(stockDays, marketDays, expected, marketName))
                .put("candleFactors20", CandleFactors.measure(stockDays, marketDays, expected, marketCode, marketName))
                .put("aligned", aligned).put("asOf", expected).put("summary", summary.toString())
                .put("source", "腾讯证券、东方财富日K线").put("basis", "取六个完整交易日。MA5取末五日收盘均值，与前五日均值比较方向。量比取末日实际成交量除以前五日均量。");
    }
}
