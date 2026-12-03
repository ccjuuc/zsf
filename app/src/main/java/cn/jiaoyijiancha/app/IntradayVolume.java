package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Compare closed five-minute windows and volume since open at identical exchange times. */
final class IntradayVolume {
    private static final String ENDPOINT = "https://push2his.eastmoney.com/api/qt/stock/trends2/get?"
            + "fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13&fields2=f51,f53,f56&ndays=5&secid=";
    private static final int OPEN = 570, LUNCH = 690, REOPEN = 780, CLOSE = 900;
    private static final Pattern STAMP = Pattern.compile("[0-9]{4}-[01][0-9]-[0-3][0-9] [0-2][0-9]:[0-5][0-9]");
    private IntradayVolume() {}

    static JSONObject lookup(String code, JSONObject quote, JSONObject sector, long now)
            throws JSONException, InterruptedIOException {
        return lookup(code, quote, sector, now, null);
    }

    static JSONObject lookup(String code, JSONObject quote, JSONObject sector, long now, AnchoredVwap.Feed feed)
            throws JSONException, InterruptedIOException {
        final String symbol;
        try { symbol = PhoneMarket.symbol(code); }
        catch (IOException e) { return unavailable("", "不支持该市场分时量。"); }
        String index = PhoneMarket.benchmark(symbol);
        String board = sector.optString("boardCode", "");
        JSONObject benchmark = quote.optJSONObject("benchmark");
        String[] keys = {"market", "sector", "stock"};
        String[] ids = {secid(index), board.matches("BK[0-9]{4,6}") ? "90." + board : "", secid(symbol)};
        String[] names = {benchmark == null ? "" : benchmark.optString("name"), sector.optString("name"), quote.optString("name")};
        String iso = quote.optString("asOf");
        if (iso.length() < 19) return unavailable("", "缺少有效的行情时间。");
        String date = iso.substring(0, 10);
        String today = PhoneMarket.iso(now).substring(0, 10);
        int quoteMinute = Integer.parseInt(iso.substring(11, 13)) * 60 + Integer.parseInt(iso.substring(14, 16));
        Calendar clock = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        clock.setTimeInMillis(now);
        int minute = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE);
        // A live minute in this feed may still be changing. Wait until the next minute to use it.
        int ceiling = date.equals(today) ? Math.min(minute - 1, quoteMinute - 1) : quoteMinute;
        if (date.equals(today) && minute > CLOSE && quoteMinute >= CLOSE) ceiling = CLOSE;
        if (date.equals(today) && minute > LUNCH && minute <= REOPEN && quoteMinute >= LUNCH) ceiling = LUNCH;
        int end = Math.min(CLOSE, ceiling / 5 * 5);
        if (end > LUNCH && end <= REOPEN) end = LUNCH;
        JSONObject out = new JSONObject().put("source", "最近完整 5 分钟及开盘以来累计量，分别与此前交易日同一时段相比。各层列出实际采用的分时来源。");
        if (end < OPEN + 5) return out.put("reason", "当日尚无完整的五分钟时段。");
        clock.set(Calendar.HOUR_OF_DAY, 0);
        clock.set(Calendar.MINUTE, 0);
        String priorDate = PhoneMarket.lastCompletedDay(clock.getTimeInMillis());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Callable<Sample>> probes = new ArrayList<>();
            for (int i = 0; i < keys.length; i++) {
                final String id = ids[i], name = names[i];
                final String alternate = i == 0 ? index : i == 2 ? symbol : "";
                final AnchoredVwap.Feed stockFeed = i == 2 ? feed : null;
                final int bar = end;
                probes.add(() -> probe(id, alternate, name, date, priorDate, bar, deadline, stockFeed));
            }
            List<Future<Sample>> results = pool.invokeAll(probes, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            PriorRally.Tape[] previous = new PriorRally.Tape[keys.length];
            for (int i = 0; i < keys.length; i++) {
                JSONObject row;
                try {
                    Sample sample = results.get(i).get();
                    row = sample.volume;
                    previous[i] = sample.prior;
                }
                catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
                    row = unavailable(names[i], "分时量查询暂不可用。");
                }
                out.put(keys[i], row);
            }
            return out.put("priorRally", PriorRally.compare(previous[0], previous[2]));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("分时量查询已取消。");
        } finally { pool.shutdownNow(); }
    }

    private static final class Sample {
        final JSONObject volume;
        final PriorRally.Tape prior;
        Sample(JSONObject volume, PriorRally.Tape prior) { this.volume = volume; this.prior = prior; }
    }

    private static Sample probe(String id, String symbol, String name, String date, String priorDate, int end, long deadline, AnchoredVwap.Feed feed)
            throws JSONException, InterruptedIOException {
        if (id.isEmpty()) return new Sample(unavailable(name, "未核实行业板块代码。"), null);
        PriorRally.Tape prior = null;
        if (symbol.startsWith("sh") || symbol.startsWith("sz")) {
            JSONObject raw = TencentMinutes.fetch(symbol, id, deadline);
            if (feed != null) { feed.symbol = symbol; feed.raw = raw; }
            prior = TencentMinutes.prior(raw, symbol, id, priorDate);
            JSONObject volume = TencentMinutes.fromResponse(raw, symbol, id, name, date, end);
            if (volume.optBoolean("available")) return new Sample(volume, prior);
        }
        JSONObject raw = SectorMembers.read(ENDPOINT + id, deadline);
        JSONObject volume = measure(raw, id, name, date, end);
        if (volume.optBoolean("available")) volume.put("source", "东方财富五日分时");
        if (prior == null && !symbol.isEmpty()) prior = PriorRally.east(raw, id, priorDate);
        return new Sample(volume, prior);
    }

    private static String secid(String symbol) {
        return (symbol.startsWith("sh") ? "1." : "0.") + symbol.substring(2);
    }

    private static JSONObject unavailable(String name, String reason) throws JSONException {
        return new JSONObject().put("name", name).put("available", false).put("reason", reason);
    }

    private static final class Minute {
        final double price, volume;
        Minute(double price, double volume) { this.price = price; this.volume = volume; }
    }

    private static boolean session(int minute) {
        return minute >= OPEN && minute <= LUNCH || minute > REOPEN && minute <= CLOSE;
    }

    private static boolean finite(double value) { return !Double.isNaN(value) && !Double.isInfinite(value); }

    private static double total(Map<Integer, Minute> rows, int start, int end) {
        double sum = 0;
        for (int i = start; i <= end; i++) {
            if (!session(i)) continue;
            Minute bar = rows.get(i);
            if (bar == null) return Double.NaN;
            sum += bar.volume;
        }
        return sum;
    }

    private static double vwap(Map<Integer, Minute> rows, int start, int end, double totalVolume) {
        if (!(totalVolume > 0)) return Double.NaN;
        double turnover = 0;
        for (int i = start; i <= end; i++) {
            if (!session(i)) continue;
            Minute bar = rows.get(i);
            if (bar == null) return Double.NaN;
            turnover += bar.price * bar.volume;
        }
        return turnover / totalVolume;
    }

    static JSONObject measure(JSONObject response, String secid, String name, String date, int end) throws JSONException {
        JSONObject data = response.optJSONObject("data");
        JSONArray ticks = data == null ? null : data.optJSONArray("trends");
        JSONObject missing = unavailable(name, "缺少同一交易时段的完整分时成交量。");
        if (response.optInt("rc", -1) != 0 || ticks == null || ticks.length() > 1300 || end % 5 != 0
                || !session(end) || end <= OPEN || !secid.equals(data.optString("market") + "." + data.optString("code"))) return missing;
        TreeMap<String, Map<Integer, Minute>> days = new TreeMap<>();
        String lastStamp = "";
        for (int i = 0; i < ticks.length(); i++) {
            String[] fields = ticks.optString(i).split(",", -1);
            if (fields.length != 3 || !STAMP.matcher(fields[0]).matches()) return missing;
            String stamp = fields[0], day = stamp.substring(0, 10);
            if (stamp.compareTo(lastStamp) <= 0) return missing;
            lastStamp = stamp;
            if (day.compareTo(date) > 0) continue;
            int minute = Integer.parseInt(stamp.substring(11, 13)) * 60 + Integer.parseInt(stamp.substring(14));
            if (!session(minute) || minute > end) continue;
            try {
                double price = Double.parseDouble(fields[1]), vol = Double.parseDouble(fields[2]);
                if (!(price > 0) || !finite(price) || !(vol >= 0) || !finite(vol)) return missing;
                Map<Integer, Minute> minutes = days.get(day);
                if (minutes == null) { minutes = new TreeMap<>(); days.put(day, minutes); }
                minutes.put(minute, new Minute(price, vol));
            } catch (NumberFormatException e) { return missing; }
        }
        Map<Integer, Minute> current = days.remove(date);
        if (current == null) return missing;
        double cumulative = total(current, OPEN, end), latest = total(current, end - 4, end);
        if (!finite(cumulative) || !finite(latest)) return missing;
        double referenceTotal = 0, referenceSlot = 0, earlierReferenceSlot = 0;
        int count = 0, sessionOpen = end <= LUNCH ? OPEN : REOPEN;
        boolean trendWindow = end - 15 >= sessionOpen;
        JSONArray referenceDates = new JSONArray();
        for (String day : days.descendingKeySet()) {
            Map<Integer, Minute> history = days.get(day);
            double all = total(history, OPEN, end), slot = total(history, end - 4, end);
            if (!(all > 0) || !finite(slot)) continue;
            referenceTotal += all;
            referenceSlot += slot;
            if (trendWindow) earlierReferenceSlot += total(history, end - 14, end - 10);
            count++;
            referenceDates.put(day);
            if (count == 4) break;
        }
        if (count < 3 || !(referenceSlot > 0)) return missing;
        String time = String.format(Locale.ROOT, "%02d:%02d", end / 60, end % 60);
        double slotRatio = count * latest / referenceSlot, cumulativeRatio = count * cumulative / referenceTotal;
        String summary = String.format(Locale.ROOT, "最近 5 分钟成交量为前 %d 日同时段均量的 %.2f 倍，开盘以来累计为同期 %.2f 倍。", count, slotRatio, cumulativeRatio);
        JSONObject row = new JSONObject().put("name", data.optString("name", name)).put("available", true)
                .put("asOf", date + " " + time).put("barTime", time).put("referenceSessions", count)
                .put("referenceDates", referenceDates).put("slotVolumeRatio", rounded(slotRatio))
                .put("cumulativeVolumeRatio", rounded(cumulativeRatio)).put("slotVolume", latest).put("cumulativeVolume", cumulative)
                .put("slotReferenceTotal", referenceSlot);
        double avgPrice = vwap(current, OPEN, end, cumulative);
        Minute latestBar = current.get(end);
        if (finite(avgPrice) && avgPrice > 0 && latestBar != null && latestBar.price > 0) {
            double diffPct = 100 * (latestBar.price / avgPrice - 1);
            String pos = diffPct > 0.05 ? "分时均线上方" : diffPct < -0.05 ? "分时均线下方" : "贴近分时均线";
            row.put("vwap", rounded(avgPrice)).put("vwapDiffPct", rounded(diffPct)).put("vwapPosition", pos);
        }
        if (trendWindow && earlierReferenceSlot > 0) {
            // For the first afternoon window use 13:01, avoiding the noon gap.
            int start = Math.max(sessionOpen + 1, end - 14);
            double change = 100 * (current.get(end).price / current.get(start).price - 1);
            double oldRatio = count * total(current, end - 14, end - 10) / earlierReferenceSlot;
            String priceTrend = change > 0 ? "上涨" : change < 0 ? "下跌" : "持平";
            String volumeTrend = slotRatio > oldRatio ? "增强" : slotRatio < oldRatio ? "减弱" : "持平";
            row.put("priceTrend", priceTrend).put("volumeTrend", volumeTrend)
                    .put("windowPriceChangePct", rounded(change)).put("earlierSlotRatio", rounded(oldRatio));
            summary += String.format(Locale.ROOT, "连续 15 个交易分钟内，首末分钟收盘价变化 %+.2f%%；末 5 分钟相对量比首 5 分钟%s（%.2f→%.2f 倍）。", change, volumeTrend, oldRatio, slotRatio);
        }
        return row.put("summary", summary);
    }

    private static double rounded(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
