package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class PhoneMarket {
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static final Pattern BOOK_PRICE = Pattern.compile("[0-9]{1,6}(?:\\.[0-9]{1,2}0{0,4})?");
    private static final Pattern BOOK_LOTS = Pattern.compile("[1-9][0-9]{0,10}");
    // Official 2026 closures: https://www.sse.com.cn/disclosure/dealinstruc/closed/c/c_20251222_10802510.shtml
    private static final int[][] CLOSED_2026 = {{101,103}, {215,223}, {404,406}, {501,505},
            {619,621}, {925,927}, {1001,1007}};

    static boolean session(Calendar day) {
        int wd = day.get(Calendar.DAY_OF_WEEK);
        if (wd == Calendar.SATURDAY || wd == Calendar.SUNDAY) return false;
        if (day.get(Calendar.YEAR) == 2026) {
            int md = 100 * (day.get(Calendar.MONTH) + 1) + day.get(Calendar.DAY_OF_MONTH);
            for (int[] range : CLOSED_2026) if (md >= range[0] && md <= range[1]) return false;
        }
        return true;
    }

    static String lastCompletedDay(long now) {
        Calendar day = Calendar.getInstance(SHANGHAI);
        day.setTimeInMillis(now);
        if (minutes(day) < 900) day.add(Calendar.DAY_OF_MONTH, -1);
        while (!session(day)) day.add(Calendar.DAY_OF_MONTH, -1);
        return clock("yyyy-MM-dd").format(day.getTime());
    }

    enum Phase { PREOPEN, OPEN_AUCTION, BEFORE_CONTINUOUS, MORNING, LUNCH, AFTERNOON, CLOSE_AUCTION, CLOSED }

    static Phase phase(int minute) {
        if (minute < 555) return Phase.PREOPEN;
        if (minute < 565) return Phase.OPEN_AUCTION;
        if (minute < 570) return Phase.BEFORE_CONTINUOUS;
        if (minute < 690) return Phase.MORNING;
        if (minute < 780) return Phase.LUNCH;
        if (minute < 897) return Phase.AFTERNOON;
        if (minute < 900) return Phase.CLOSE_AUCTION;
        return Phase.CLOSED;
    }

    /** Same-session stock/sector comparison, including the completed morning or daily close. */
    static boolean comparableSnapshot(long stamp, long now, long maxAge) {
        if (stamp <= 0 || stamp > now) return false;
        Calendar current = Calendar.getInstance(SHANGHAI), quote = Calendar.getInstance(SHANGHAI);
        current.setTimeInMillis(now);
        quote.setTimeInMillis(stamp);
        if (!session(current) || current.get(Calendar.YEAR) != quote.get(Calendar.YEAR)
                || current.get(Calendar.DAY_OF_YEAR) != quote.get(Calendar.DAY_OF_YEAR)) return false;
        Phase during = phase(minutes(current));
        int quoted = minutes(quote);
        if (during == Phase.CLOSED) return quoted >= 900;
        if (during == Phase.LUNCH) return quoted >= 689 && quoted <= 690;
        return (during == Phase.MORNING || during == Phase.AFTERNOON)
                && phase(quoted) == during && now - stamp < maxAge;
    }

    static String symbol(String code) throws IOException {
        if (code.matches("6[0-9]{5}")) return "sh" + code;
        if (code.matches("(00|30)[0-9]{4}")) return "sz" + code;
        if (code.matches("([48][0-9]{5}|920[0-9]{3})")) return "bj" + code;
        throw new IOException("暂支持沪深北 A 股，请核对六位股票代码。");
    }

    static String benchmark(String symbol) {
        if (symbol.startsWith("sh")) return "sh000001";
        if (symbol.startsWith("sz")) return "sz399001";
        return "bj899050";
    }

    private static SimpleDateFormat clock(String pattern) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
        format.setTimeZone(SHANGHAI);
        format.setLenient(false);
        return format;
    }

    static String iso(long time) {
        return clock("yyyy-MM-dd'T'HH:mm:ss'+08:00'").format(new Date(time));
    }

    static int minutes(Calendar value) {
        return value.get(Calendar.HOUR_OF_DAY) * 60 + value.get(Calendar.MINUTE);
    }

    static JSONObject quote(String data, String symbol, long now) throws JSONException {
        String prefix = "v_" + symbol + "=\"";
        for (String statement : data.split(";")) {
            String line = statement.trim();
            if (!line.startsWith(prefix) || !line.endsWith("\"")) continue;
            String[] f = line.substring(prefix.length(), line.length() - 1).split("~", -1);
            return quoteFields(f,symbol,now);
        }
        return null;
    }

    static JSONObject fromMinuteFeed(JSONObject feed,String symbol,long now) throws JSONException {
        JSONObject data=feed==null || feed.optInt("code",-1)!=0 ? null : feed.optJSONObject("data");
        JSONObject series=data==null ? null : data.optJSONObject(symbol);
        JSONObject qt=series==null ? null : series.optJSONObject("qt");
        JSONArray row=qt==null ? null : qt.optJSONArray(symbol);
        if (row==null || row.length()<=30 || row.length()>256) return null;
        String[] fields=new String[row.length()];
        for(int i=0;i<fields.length;i++) fields[i]=row.isNull(i) ? "" : row.optString(i);
        return quoteFields(fields,symbol,now);
    }

    private static JSONObject quoteFields(String[] f,String symbol,long now) throws JSONException {
        if (f.length <= 30 || !symbol.substring(2).equals(f[2]) || f[1].isEmpty() || f[1].length() > 32
                || f[1].matches(".*\\p{Cntrl}.*") || !f[30].matches("[0-9]{14}")) return null;
        final double last, previous;
        final long captured;
        try {
            last = Double.parseDouble(f[3]);
            previous = Double.parseDouble(f[4]);
            captured = clock("yyyyMMddHHmmss").parse(f[30]).getTime();
        } catch (NumberFormatException | ParseException e) { return null; }
        if (!(last > 0 && previous > 0) || Double.isInfinite(last + previous) || captured > now + 90000L) return null;
        Calendar today = Calendar.getInstance(SHANGHAI);
        today.setTimeInMillis(now);
        Calendar reported = Calendar.getInstance(SHANGHAI);
        reported.setTimeInMillis(captured);
        boolean sameDay = today.get(Calendar.YEAR) == reported.get(Calendar.YEAR)
                && today.get(Calendar.DAY_OF_YEAR) == reported.get(Calendar.DAY_OF_YEAR);
        int reportedMinute = minutes(reported);
        if (!session(reported)) return null;
        Phase phase = phase(minutes(today)), reportedPhase = phase(reportedMinute);
        boolean tradingDay = session(today);
        boolean continuous = tradingDay && (phase == Phase.MORNING || phase == Phase.AFTERNOON);
        boolean auction = tradingDay && (phase == Phase.OPEN_AUCTION || phase == Phase.CLOSE_AUCTION);
        long age = Math.max(0, (now - captured) / 60000L);
        boolean recent = sameDay && age < 3 && phase == reportedPhase;
        boolean current = continuous && recent;
        String asOf = iso(captured);
        boolean reviewable = false;
        String freshness = sameDay ? "较早快照" : "往日快照";
        if (current) freshness = "盘中快照";
        if (continuous || auction) {
            reviewable = recent;
            if (auction && recent) freshness = phase == Phase.OPEN_AUCTION ? "开盘集合竞价快照" : "收盘集合竞价快照";
        } else if (sameDay && phase == Phase.BEFORE_CONTINUOUS && reportedPhase == phase) {
            reviewable = true;
            freshness = "开盘集合竞价后快照";
        } else if (sameDay && phase == Phase.LUNCH && reportedMinute >= 689 && reportedMinute <= 690) {
            reviewable = true;
            freshness = "午间快照";
        } else if ((!tradingDay || phase == Phase.PREOPEN || phase == Phase.CLOSED)
                && reportedPhase == Phase.CLOSED && asOf.startsWith(lastCompletedDay(now))) {
            reviewable = true;
            if (sameDay) freshness = "收盘后快照";
        }
        JSONObject snapshot = enrichIntraday(new JSONObject().put("code", f[2]).put("name", f[1]).put("last", last)
                .put("previousClose", previous).put("changePct", Math.round((last / previous - 1) * 10000) / 100.0)
                .put("asOf", asOf).put("ageMinutes", age).put("freshness", freshness)
                .put("requiresFreshQuote", continuous || auction).put("usableForReview", reviewable)
                .put("usableForCurrentMarket", current)
                .put("source", "腾讯自选股").put("sourceUrl", "https://gu.qq.com/" + symbol), f, last, previous);
        if (current && captured <= now && !symbol.equals(benchmark(symbol))) addBook(snapshot, f);
        return snapshot;
    }

    private static void addBook(JSONObject snapshot, String[] fields) throws JSONException {
        if (!BOOK_PRICE.matcher(fields[9]).matches() || !BOOK_PRICE.matcher(fields[19]).matches()
                || !BOOK_LOTS.matcher(fields[10]).matches() || !BOOK_LOTS.matcher(fields[20]).matches()) return;
        double bid = Double.parseDouble(fields[9]), ask = Double.parseDouble(fields[19]);
        if (bid > 0 && bid < ask) snapshot.put("bid1", bid).put("ask1", ask);
    }

    private static JSONObject enrichIntraday(JSONObject out, String[] f, double last, double previous) throws JSONException {
        try {
            if (f.length > 5 && !f[5].isEmpty()) {
                double open = Double.parseDouble(f[5]);
                if (open > 0 && !Double.isInfinite(open)) {
                    out.put("open", open).put("openGapPct", Math.round((open / previous - 1) * 10000) / 100.0);
                }
            }
            if (f.length > 34 && !f[33].isEmpty() && !f[34].isEmpty()) {
                double high = Double.parseDouble(f[33]), low = Double.parseDouble(f[34]);
                if (low > 0 && high >= low && last <= high + 0.005 && last >= low - 0.005) {
                    out.put("high", high).put("low", low);
                    if (high > low) {
                        out.put("dayRangePosPct", Math.round((last - low) / (high - low) * 1000) / 10.0);
                    }
                }
            }
            if (f.length > 38 && !f[38].isEmpty()) {
                double turnover = Double.parseDouble(f[38]);
                if (turnover >= 0 && turnover <= 100) out.put("turnoverPct", turnover);
            }
        } catch (NumberFormatException ignored) { }
        return out;
    }

    static JSONObject read(String data, String symbol, long now) throws JSONException, IOException {
        return combine(quote(data, symbol, now), quote(data, benchmark(symbol), now));
    }

    static JSONObject readForReview(String data, String symbol) throws JSONException, IOException {
        long now = System.currentTimeMillis(), deadline = System.nanoTime() + 4_000_000_000L;
        String indexSymbol = benchmark(symbol);
        JSONObject stock = quote(data, symbol, now), index = quote(data, indexSymbol, now);
        Calendar local = Calendar.getInstance(SHANGHAI);
        local.setTimeInMillis(now);
        if (session(local) && phase(minutes(local)) == Phase.LUNCH) {
            for (JSONObject candidate : new JSONObject[]{stock, index}) {
                if (!lunchRepublication(candidate, now)) continue;
                String requested = candidate == stock ? symbol : indexSymbol;
                JSONObject minutes = SectorMembers.read("https://web.ifzq.gtimg.cn/appstock/app/minute/query?code=" + requested, deadline);
                verifyLunchClose(candidate, requested, minutes, now);
            }
            long completed = System.currentTimeMillis();
            local.setTimeInMillis(completed);
            if (phase(minutes(local)) != Phase.LUNCH || !iso(now).substring(0,10).equals(iso(completed).substring(0,10)))
                return read(data, symbol, completed);
        }
        return combine(stock, index);
    }

    private static boolean lunchRepublication(JSONObject q, long now) throws JSONException {
        if (q == null || q.optBoolean("usableForReview")) return false;
        Calendar nowLocal = Calendar.getInstance(SHANGHAI), feedLocal = Calendar.getInstance(SHANGHAI);
        nowLocal.setTimeInMillis(now);
        feedLocal.setTimeInMillis(quoteMillis(q));
        return session(nowLocal) && phase(minutes(nowLocal)) == Phase.LUNCH && phase(minutes(feedLocal)) == Phase.LUNCH
                && nowLocal.get(Calendar.YEAR) == feedLocal.get(Calendar.YEAR)
                && nowLocal.get(Calendar.DAY_OF_YEAR) == feedLocal.get(Calendar.DAY_OF_YEAR);
    }

    static void verifyLunchClose(JSONObject q, String symbol, JSONObject reply, long now) throws JSONException {
        if (!lunchRepublication(q, now) || reply == null || reply.optInt("code", -1) != 0) return;
        JSONObject data = reply.optJSONObject("data"), series = data == null ? null : data.optJSONObject(symbol);
        JSONObject ticks = series == null ? null : series.optJSONObject("data"), quotes = series == null ? null : series.optJSONObject("qt");
        JSONArray rows = ticks == null ? null : ticks.optJSONArray("data"), qt = quotes == null ? null : quotes.optJSONArray(symbol);
        String day = iso(now).substring(0, 10), compactDay = day.replace("-", "");
        if (rows == null || rows.length() == 0 || rows.length() > 122 || qt == null || !symbol.substring(2).equals(q.optString("code"))
                || !q.optString("code").equals(qt.optString(2)) || !compactDay.equals(ticks.optString("date"))
                || !qt.optString(30).startsWith(compactDay) || qt.optDouble(3) != q.optDouble("last")
                || qt.optDouble(4) != q.optDouble("previousClose")) return;
        String[] last = rows.optString(rows.length() - 1).trim().split("\\s+");
        if (last.length < 3 || !"1130".equals(last[0])) return;
        try {
            if (Double.parseDouble(last[1]) != q.optDouble("last") || Long.parseLong(last[2]) <= 0) return;
        } catch (NumberFormatException invalid) { return; }
        q.put("publishedAsOf", q.getString("asOf")).put("asOf", day + "T11:30:00+08:00")
                .put("ageMinutes", (now - quoteMillis(q)) / 60000L).put("freshness", "午间快照")
                .put("usableForReview", true).put("source", "腾讯自选股及11:30分时终值");
    }

    private static JSONObject combine(JSONObject stock, JSONObject index) throws JSONException, IOException {
        if (stock == null) throw new IOException("没有取得该股有效的最新价、昨收及时间戳，请核对代码和手机时钟。");
        boolean current = stock.getBoolean("usableForCurrentMarket");
        if (!stock.getBoolean("usableForReview")) {
            throw new IOException("行情时间与当前交易阶段不匹配，本次未调用 GPT。快照时间 " + stock.getString("asOf") + "。");
        }
        JSONArray warnings = new JSONArray();
        if (!current) warnings.put("仅代表标注时刻，不能作为当前可成交价格。");
        if (index == null || !index.getBoolean("usableForReview")
                || !index.getString("freshness").equals(stock.getString("freshness"))
                || !index.getString("asOf").substring(0, 10).equals(stock.getString("asOf").substring(0, 10))
                || Math.abs(quoteMillis(stock) - quoteMillis(index)) > 180000) {
            index = null;
            warnings.put("缺少对应时段的同市场指数，不做指数对照。");
        } else {
            double stockPct = stock.getDouble("changePct"), indexPct = index.getDouble("changePct");
            double spread = Math.round((stockPct - indexPct) * 100) / 100.0;
            String stockTime = stock.getString("asOf"), indexTime = index.getString("asOf");
            String clock = stockTime.substring(0,10) + " " + stockTime.substring(11,19);
            String indexClock = indexTime.equals(stockTime) ? "" : "（" + indexTime.substring(11,19) + "）";
            String difference = spread == 0 ? "涨跌幅相同" : String.format(Locale.ROOT,
                    "个股%s%.2f个百分点", spread > 0 ? "跑赢" : "跑输", Math.abs(spread));
            stock.put("benchmarkComparison", String.format(Locale.ROOT, "%s %s当日%+.2f%%，%s%s%+.2f%%，%s。",
                    clock, stock.optString("name"), stockPct, index.optString("name"), indexClock, indexPct, difference));
        }
        return stock.put("benchmark", index == null ? JSONObject.NULL : index).put("warnings", warnings);
    }

    private static long quoteMillis(JSONObject quote) throws JSONException {
        try { return clock("yyyy-MM-dd'T'HH:mm:ss'+08:00'").parse(quote.getString("asOf")).getTime(); }
        catch (ParseException invalid) { throw new JSONException("行情时点格式错误。"); }
    }
}
