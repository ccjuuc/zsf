package cn.jiaoyijiancha.app;

import java.io.InputStream;
import java.net.URL;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;
import java.util.Scanner;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

public final class TrendContextChecks {
    private static final String[] DAYS = {"2026-11-17", "2026-11-18", "2026-11-19", "2026-11-20",
            "2026-11-23", "2026-11-24", "2026-11-25"};
    private static final double[] PRICES = {9, 10.11, 10.12, 10.14, 10.16, 10.17, 15};

    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }

    private static long time(String str) throws Exception {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return fmt.parse(str).getTime();
    }

    private static TrendContext.History bars(String[] days) {
        JSONArray values = new JSONArray();
        for (int i = 0; i < days.length; i++) {
            values.put(new JSONArray().put(days[i]).put("1").put(String.valueOf(PRICES[i])).put("1").put("1")
                    .put(i == 5 ? 3000 : i == 6 ? 1 : 1000));
        }
        return new TrendContext.History(values, "测试日K线");
    }

    private static JSONObject snapshot(String code, long now, double last) throws Exception {
        return new JSONObject().put("code", code).put("asOf", PhoneMarket.iso(now))
                .put("name", "样本").put("last", last).put("previousClose", 10.17);
    }

    private static TrendContext.History twentyReturns(long asOf, boolean stock) {
        JSONArray bars = new JSONArray();
        Calendar date = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        date.setTimeInMillis(asOf);
        for (int i = 0; i < 20; i++) {
            do { date.add(Calendar.DAY_OF_MONTH, -1); } while (!PhoneMarket.session(date));
        }
        for (int i = 0; i <= 20; i++) {
            int close = stock ? (100 - i / 2) : (i % 2 == 0 ? 100 : 102);
            bars.put(new JSONArray().put(PhoneMarket.iso(date.getTimeInMillis()).substring(0, 10))
                    .put(close).put(close).put(close).put(close).put("100"));
            do { date.add(Calendar.DAY_OF_MONTH, 1); } while (!PhoneMarket.session(date));
        }
        return new TrendContext.History(bars, "样本");
    }

    private static TrendContext.History candles(long asOf, boolean stock) throws Exception {
        TrendContext.History h = twentyReturns(asOf, stock);
        h.bars.remove(0); // A 20-day candle count needs exactly 20 rows, even without an earlier close.
        for (int i = 0; i < 20; i++) {
            int open = stock ? (i < 3 ? 99 : i == 7 || i == 8 ? 101 : 100)
                    : (i < 7 ? 101 : i < 16 ? 99 : 100);
            h.bars.getJSONArray(i).put(1, open).put(2, 100).put(3, 101).put(4, 99);
        }
        return h;
    }

    private static void candleChecks(String code, JSONObject quote, JSONObject board, long now, long asOf) throws Exception {
        TrendContext.History index = candles(asOf, false), stock = candles(asOf, true);
        TrendContext.History[] history = {index, null, stock};
        JSONObject f = TrendContext.assemble(code, quote, board, history, now).getJSONObject("candleFactors20");
        check(f.getBoolean("available") && f.getInt("sessions") == 20 && f.getString("benchmarkCode").equals("000001")
                && f.getString("from").equals(stock.bars.getJSONArray(0).getString(0)), "twenty complete sessions, sector independent");
        JSONObject strength = f.getJSONObject("jdqs"), weakness = f.getJSONObject("jdrs");
        check(strength.getInt("hits") == 3 && strength.getInt("denominator") == 7 && strength.getDouble("pct") == 42.86
                && weakness.getInt("hits") == 2 && weakness.getInt("denominator") == 9 && weakness.getDouble("pct") == 22.22,
                "strict open-to-close counts even with unchanged closes; index flat excluded, stock flat remains in denominator");
        index.bars.put(new JSONArray().put("2026-11-25").put(0).put(200).put(1).put(1).put(0));
        stock.bars.put(new JSONArray().put("2026-11-25").put(0).put(200).put(1).put(1).put(0));
        JSONObject live = TrendContext.assemble(code, quote, board, history, now).getJSONObject("candleFactors20");
        check(f.toString().equals(live.toString()), "partial day cannot change completed candles");
        for (int i = 0; i < 20; i++) index.bars.getJSONArray(i).put(1, i == 0 ? 101 : 100);
        f = TrendContext.assemble(code, quote, board, history, now).getJSONObject("candleFactors20");
        check(f.getJSONObject("jdqs").getBoolean("smallSample") && f.getJSONObject("jdqs").getDouble("pct") == 100.0
                && f.getJSONObject("jdrs").getInt("denominator") == 0 && f.getJSONObject("jdrs").isNull("pct")
                && f.getString("summary").contains("样本少"), "one weak index candle and zero strong index candles reported separately");
        stock.bars.getJSONArray(1).put(1, 500);
        check(!TrendContext.assemble(code, quote, board, history, now).getJSONObject("candleFactors20").getBoolean("available"),
                "open outside daily range invalidates the factor");
        stock.bars.getJSONArray(1).put(1, 100).put(5, 0);
        check(!TrendContext.assemble(code, quote, board, history, now).getJSONObject("candleFactors20").getBoolean("available"),
                "an older suspension invalidates the factor");
        history[0] = candles(asOf, false);
        history[2] = candles(asOf, true);
        for (int side : new int[]{0, 2}) {
            history[side].bars.getJSONArray(0).put(0, "2026-10-26");
        }
        check(!TrendContext.assemble(code, quote, board, history, now).getJSONObject("candleFactors20").getBoolean("available"),
                "a common gap older than the MA5 window cannot be counted as twenty consecutive sessions");
    }

    public static void main(String[] args) throws Exception {
        String code = "600000";
        long now = time("2026-11-25 10:10:01");
        JSONObject quote = snapshot(code, now, 14).put("benchmark", snapshot("000001", now, 14));
        JSONObject board = new JSONObject().put("boardCode", "BK0475").put("name", "银行Ⅱ")
                .put("asOf", PhoneMarket.iso(now)).put("boardLast", 14).put("boardPreviousClose", 10.17);
        TrendContext.History[] data = {bars(DAYS), bars(DAYS), bars(DAYS)};
        JSONObject result = TrendContext.assemble(code, quote, board, data, now);
        check(result.getBoolean("aligned"), "three aligned series");
        check(!result.has("relativeStrength"), "six-day MA evidence alone cannot characterize asymmetric response");
        long asOf = time("2026-11-24 12:00:00");
        candleChecks(code, quote, board, now, asOf);
        TrendContext.History stockDays = twentyReturns(asOf,true), boardDays = twentyReturns(asOf,false);
        TrendContext.History[] aligned = {boardDays,boardDays,stockDays};
        JSONObject pattern = TrendContext.assemble(code, quote, board, aligned, now).getJSONObject("relativeStrength");
        check(pattern.getInt("upDays") == 10 && pattern.getInt("downDays") == 10 && pattern.getInt("lagDays") == 10
                && pattern.getInt("followDownDays") == 10 && pattern.getBoolean("lagOnRalliesAndFallsOnDeclines"),
                "twenty completed synchronized daily returns split by board direction");
        aligned[1] = stockDays;
        JSONObject separate = TrendContext.assemble(code, quote, board, aligned, now);
        check(separate.getJSONObject("relativeToMarket").getString("benchmark").equals("上证指数")
                && separate.getJSONObject("relativeToMarket").getBoolean("lagOnRalliesAndFallsOnDeclines")
                && !separate.has("relativeStrength"), "market lag remains observable with an insufficient industry split");
        aligned[1] = boardDays;
        aligned[2] = boardDays;
        check(!TrendContext.assemble(code, quote, board, aligned, now).getJSONObject("relativeStrength")
                .getBoolean("lagOnRalliesAndFallsOnDeclines"), "a stock matching the board is not a rally laggard");
        aligned[2] = stockDays;
        stockDays.bars.getJSONArray(3).put(5, "0");
        check(!TrendContext.assemble(code, quote, board, aligned, now).has("relativeStrength"), "old suspension invalidates full 20-day window");
        stockDays.bars.getJSONArray(3).put(5, "100");
        for (int i = 0; i < boardDays.bars.length(); i++) boardDays.bars.getJSONArray(i).put(2, 100 + i);
        check(!TrendContext.assemble(code, quote, board, aligned, now).has("relativeStrength"), "no declining board sample leaves the result unset");
        for (String key : new String[]{"market", "sector", "stock"}) {
            JSONObject r = result.getJSONObject(key);
            check(r.getString("asOf").equals("2026-11-24") && r.getDouble("close") == 10.17, "exclude partial day");
            check(r.getDouble("ma5") == 10.14 && r.getDouble("previousMa5") == 9.906, "overlapping rolling means");
            check(r.getString("position").equals("上方") && r.getString("direction").equals("向上"), "price and slope");
            check(r.getJSONObject("intraday").getDouble("referenceMa5") == 10.14, "intraday independent");
            JSONObject v = r.getJSONObject("volume");
            check(v.getDouble("ratio") == 3 && v.getDouble("prior5Mean") == 1000 && v.getDouble("value") == 3000
                    && v.getString("unit").equals("手"), "exclude partial and comparison-day volume from denominator");
        }
        data[2].bars.getJSONArray(5).put(2, "10.1325");
        check(TrendContext.assemble(code, quote, board, data, now).getJSONObject("stock").getString("position").equals("持平"),
                "exact decimal equality without binary rounding");
        data[2] = bars(DAYS);
        quote.put("previousClose", 20);
        check(!TrendContext.assemble(code, quote, board, data, now).getJSONObject("stock").has("intraday"), "ex-date basis mismatch");
        quote.put("previousClose", 10.17);
        check(!TrendContext.assemble(code, quote, board, data, now + 181000).getJSONObject("stock").has("intraday"), "stale quote");
        data[2].bars.getJSONArray(1).put(5, "-");
        JSONObject incomplete = TrendContext.assemble(code, quote, board, data, now).getJSONObject("stock");
        check(incomplete.getBoolean("available") && !incomplete.getJSONObject("volume").getBoolean("available"), "unknown turnover");
        data[2].bars.getJSONArray(1).put(5, 0);
        check(!TrendContext.assemble(code, quote, board, data, now).getJSONObject("stock").getBoolean("available"), "suspension");
        data[2] = bars(DAYS);
        for (int i = 1; i <= 5; i++) {
            data[2].bars.getJSONArray(i).put(3, String.valueOf(PRICES[i] + 0.5)).put(4, String.valueOf(PRICES[i] - 0.5));
        }
        JSONObject ranged = TrendContext.assemble(code, quote, board, data, now).getJSONObject("stock");
        check(ranged.getDouble("recent5High") == 10.67 && ranged.getDouble("recent5Low") == 9.61
                && ranged.getDouble("atr5") > 0.9 && ranged.getDouble("atr5Pct") > 8,
                "5-day high/low range anchors and ATR5 computed from valid bars");
        data[2] = bars(DAYS);
        data[2].bars.getJSONArray(0).put(0, "2026-11-16");
        result = TrendContext.assemble(code, quote, board, data, now);
        check(!result.getBoolean("aligned") && !result.getJSONObject("stock").getBoolean("available"), "misaligned windows");
        data[2] = bars(DAYS);
        long close = time("2026-11-25 15:10:00");
        check(!TrendContext.assemble(code, quote, board, data, close).getJSONObject("stock").getBoolean("available"),
                "a cached midday price cannot certify the close");
        quote = snapshot(code, close, 15).put("benchmark", snapshot("000001", close, 15));
        board.put("asOf", PhoneMarket.iso(close)).put("boardLast", 15);
        result = TrendContext.assemble(code, quote, board, data, close);
        check(result.getBoolean("aligned") && result.getJSONObject("stock").getDouble("close") == 15
                && !result.getJSONObject("stock").has("intraday"), "confirmed latest close");
        check(!TrendContext.assemble(code, quote, board, data, time("2026-11-30 10:00:00")).getBoolean("aligned"), "stale dates");
        String[] holiday = {"2026-09-22", "2026-09-23", "2026-09-24", "2026-09-28", "2026-09-29", "2026-09-30"};
        TrendContext.History[] holidayData = {bars(holiday), bars(holiday), bars(holiday)};
        check(TrendContext.assemble(code, quote, board, holidayData, time("2026-10-06 15:10:00")).getBoolean("aligned"),
                "actual completed session across Mid-Autumn and National Day closures");

        JSONObject fields = new JSONObject().put("code", 0).put("data", new JSONObject()
                .put("sh600000", new JSONObject().put("day", bars(DAYS).bars)));
        check(TrendContext.tencent(fields, "sh600000", true) == null, "never substitute unadjusted stock prices");
        JSONObject em = new JSONObject().put("rc", 0).put("data", new JSONObject().put("code", "BK0475")
                .put("market", 90).put("name", "银行Ⅱ").put("klines", new JSONArray()));
        check(TrendContext.east(em, "90.BK0475", "其他行业") == null, "validate board identity");
        JSONArray memberships = new JSONArray().put(new JSONObject().put("SECURITY_CODE", code).put("BOARD_NAME", "银行Ⅱ").put("BOARD_CODE", "475"));
        check(SectorMembers.memberBoard(memberships, code, "银行Ⅱ").equals("BK0475")
                && SectorMembers.memberBoard(memberships, "000001", "银行Ⅱ").isEmpty()
                && SectorMembers.memberBoard(memberships, code, "银行").isEmpty(), "current F10 exact membership");
        System.out.println("Trend and trading volume checks passed.");

        if (args.length == 2 && args[0].equals("--live")) {
            String liveCode = args[1], symbol = PhoneMarket.symbol(liveCode);
            String raw;
            try (InputStream in = new URL("https://qt.gtimg.cn/q=" + symbol + "," + PhoneMarket.benchmark(symbol)).openStream();
                 Scanner reader = new Scanner(in, Charset.forName("GB18030").name()).useDelimiter("\\A")) {
                raw = reader.next();
            }
            long at = System.currentTimeMillis();
            JSONObject q = PhoneMarket.read(raw, symbol, at);
            JSONObject industry = SectorMembers.lookup(liveCode, at);
            JSONObject seen = TrendContext.lookup(liveCode, q, industry, at);
            System.out.println(seen.toString());
        }
    }
}
