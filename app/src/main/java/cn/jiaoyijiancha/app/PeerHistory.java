package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

/** Comparable stock metrics over the same completed mainland market sessions. */
final class PeerHistory {
    private static final String INDEX = "sh000001";
    private static final int SESSIONS = 60;
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static final String ENDPOINT = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=";

    private PeerHistory() {}

    static JSONObject compare(String targetCode, List<String> peerCodes, long nowMillis) throws JSONException {
        List<String> peers = candidates(targetCode, peerCodes);
        Map<String, JSONObject> replies = new ConcurrentHashMap<>();
        if (symbol(targetCode) != null && !peers.isEmpty() && !Thread.currentThread().isInterrupted()) {
            List<String> symbols = new ArrayList<>();
            symbols.add(INDEX);
            symbols.add(symbol(targetCode));
            for (String peer : peers) symbols.add(symbol(peer));
            Map<String, HttpsURLConnection> active = new ConcurrentHashMap<>();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<Void>> tasks = new ArrayList<>();
                for (String stock : symbols) {
                    tasks.add(() -> {
                        try { replies.put(stock, fetch(stock, active)); }
                        catch (IOException | JSONException ignored) { /* Omit unavailable evidence. */ }
                        return null;
                    });
                }
                pool.invokeAll(tasks, 6, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                pool.shutdownNow();
                for (HttpsURLConnection connection : active.values()) connection.disconnect();
            }
        }
        return measure(targetCode, peers, replies, nowMillis);
    }

    private static String symbol(String code) {
        if (code == null) return null;
        try { return PhoneMarket.symbol(code); }
        catch (IOException invalid) { return null; }
    }

    private static List<String> candidates(String target, List<String> requested) {
        List<String> peers = new ArrayList<>();
        if (requested != null) for (String code : requested) {
            if (symbol(code) != null && !code.equals(target) && !peers.contains(code)) peers.add(code);
            if (peers.size() == 4) break;
        }
        return peers;
    }

    private static JSONObject fetch(String stock, Map<String, HttpsURLConnection> active)
            throws IOException, JSONException {
        String url = ENDPOINT + stock + ",day,,,90,qfq";
        return HistoricalQuoteCache.INSTANCE.read(url, System.nanoTime() + TimeUnit.SECONDS.toNanos(6), System.currentTimeMillis(),
                (request, deadline) -> {
                    try { return fetchPublic(stock, request, active); }
                    catch (IOException | JSONException unavailable) { return new JSONObject(); }
                });
    }

    private static JSONObject fetchPublic(String stock, String url, Map<String, HttpsURLConnection> active)
            throws IOException, JSONException {
        HttpsURLConnection http = (HttpsURLConnection) new URL(url).openConnection();
        active.put(stock, http);
        try {
            if (Thread.currentThread().isInterrupted()) throw new IOException();
            http.setInstanceFollowRedirects(false);
            http.setUseCaches(false);
            http.setConnectTimeout(3200);
            http.setReadTimeout(3200);
            http.setRequestProperty("Accept", "application/json");
            if (http.getResponseCode() != 200) throw new IOException();
            try (InputStream in = http.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted() || out.size() + n > 160 * 1024) throw new IOException();
                    out.write(buffer, 0, n);
                }
                return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            active.remove(stock);
            http.disconnect();
        }
    }

    private static JSONObject series(Map<String, JSONObject> replies, String symbol) {
        if (symbol == null) return null;
        JSONObject reply = replies.get(symbol);
        JSONObject data = reply == null || reply.optInt("code", -1) != 0 ? null : reply.optJSONObject("data");
        return data == null ? null : data.optJSONObject(symbol);
    }

    private static boolean closingSnapshot(JSONObject series, String symbol, String today, double close, long now) {
        JSONObject quotes = series == null ? null : series.optJSONObject("qt");
        JSONArray fields = quotes == null ? null : quotes.optJSONArray(symbol);
        String time = fields == null ? "" : fields.optString(30, "");
        if (!time.matches("[0-9]{14}") || !time.startsWith(today.replace("-", ""))
                || time.substring(8).compareTo("150000") < 0
                || !(Math.abs(fields.optDouble(3) - close) <= 0.005)) return false;
        SimpleDateFormat stamp = new SimpleDateFormat("yyyyMMddHHmmss", Locale.US);
        stamp.setTimeZone(SHANGHAI);
        stamp.setLenient(false);
        try { return stamp.parse(time).getTime() <= now + 90000; }
        catch (ParseException invalid) { return false; }
    }

    private static SimpleDateFormat dayFormat() {
        SimpleDateFormat days = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        days.setLenient(false);
        days.setTimeZone(SHANGHAI);
        return days;
    }

    private static List<String> calendar(JSONObject index, long now) {
        List<String> dates = new ArrayList<>();
        JSONArray bars = index == null ? null : index.optJSONArray("day");
        if (bars == null || bars.length() > 120) return dates;
        SimpleDateFormat format = dayFormat();
        String today = format.format(new Date(now));
        Calendar cal = Calendar.getInstance(SHANGHAI);
        String expected = PhoneMarket.lastCompletedDay(now);
        String previous = "";
        long last = 0;
        try {
            for (int i = 0; i < bars.length(); i++) {
                JSONArray row = bars.getJSONArray(i);
                String day = row.getString(0);
                if (!day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || day.compareTo(previous) <= 0
                        || day.compareTo(today) > 0) return new ArrayList<>();
                previous = day;
                long stamp = format.parse(day).getTime();
                cal.setTimeInMillis(stamp);
                if (!PhoneMarket.session(cal)) return new ArrayList<>();
                if (day.compareTo(expected) > 0) continue;
                if (day.equals(today) && !closingSnapshot(index, INDEX, today, row.optDouble(2), now)) return new ArrayList<>();
                last = stamp;
                dates.add(day);
            }
        } catch (JSONException | ParseException invalid) { return new ArrayList<>(); }
        if (dates.size() < SESSIONS + 1 || !dates.get(dates.size() - 1).equals(expected)) return new ArrayList<>();
        List<String> window = dates.subList(dates.size() - SESSIONS - 1, dates.size());
        cal.setTimeInMillis(last);
        for (int i = SESSIONS; i >= 0 && cal.get(Calendar.YEAR) == 2026; i--) {
            if (!window.get(i).equals(format.format(cal.getTime()))) return new ArrayList<>();
            do { cal.add(Calendar.DATE, -1); } while (!PhoneMarket.session(cal));
        }
        return window;
    }

    private static double[] closes(JSONObject stock, String symbol, List<String> dates, String today, long now) {
        JSONArray bars = stock == null ? null : stock.optJSONArray("qfqday");
        if (bars == null || bars.length() > 120) return null;
        String first = dates.get(0), last = dates.get(dates.size() - 1);
        double[] values = new double[dates.size()];
        String previous = "";
        int matched = 0;
        try {
            for (int i = 0; i < bars.length(); i++) {
                JSONArray row = bars.getJSONArray(i);
                String date = row.getString(0);
                if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || date.compareTo(previous) <= 0
                        || date.compareTo(today) > 0) return null;
                previous = date;
                if (date.compareTo(first) < 0 || date.compareTo(last) > 0) continue;
                if (matched >= values.length || !dates.get(matched).equals(date)) return null;
                double close = row.getDouble(2), volume = row.getDouble(5);
                if (!(close > 0 && close < 1_000_000 && volume > 0 && volume < 1e15)) return null;
                values[matched++] = close;
            }
        } catch (JSONException invalid) { return null; }
        if (matched != values.length || (last.equals(today)
                && !closingSnapshot(stock, symbol, today, values[values.length - 1], now))) return null;
        return values;
    }

    private static double percent(double fraction) { return Math.round(fraction * 10000.0) / 100.0; }

    private static final class Metrics {
        final double totalReturn, volatility, drawdown;

        Metrics(double totalReturn, double volatility, double drawdown) {
            this.totalReturn = totalReturn;
            this.volatility = volatility;
            this.drawdown = drawdown;
        }

        JSONObject row(String code) throws JSONException {
            return new JSONObject().put("code", code).put("returnPct", percent(totalReturn))
                    .put("annualizedVolatilityPct", percent(volatility)).put("maxDrawdownPct", percent(drawdown));
        }

        boolean steadierThan(Metrics target) {
            return volatility <= target.volatility && drawdown <= target.drawdown
                    && (percent(volatility) < percent(target.volatility) || percent(drawdown) < percent(target.drawdown));
        }
    }

    private static Metrics metrics(double[] close) {
        double mean = 0, sumSquares = 0, drawdown = 0, peak = close[0];
        for (int i = 1; i < close.length; i++) {
            double change = close[i] / close[i - 1] - 1;
            double delta = change - mean;
            mean += delta / i;
            sumSquares += delta * (change - mean);
            peak = Math.max(peak, close[i]);
            drawdown = Math.max(drawdown, 1 - close[i] / peak);
        }
        return new Metrics(close[SESSIONS] / close[0] - 1, Math.sqrt(sumSquares / (SESSIONS - 1) * 252), drawdown);
    }

    static JSONObject measure(String targetCode, List<String> requested, Map<String, JSONObject> replies,
                              long now) throws JSONException {
        List<String> peers = candidates(targetCode, requested);
        JSONArray rows = new JSONArray(), excluded = new JSONArray(), steadier = new JSONArray();
        JSONObject out = new JSONObject().put("available", false).put("source", "腾讯自选股前复权日线")
                .put("method", "同一组61个收盘价计算60个日收益。波动率为日简单收益样本标准差×√252，最大回撤为收盘峰谷跌幅的正值，区间收益保留正负。")
                .put("targetCode", targetCode).put("requestedPeerCount", peers.size())
                .put("rows", rows).put("excluded", excluded).put("excludedCount", 0).put("steadierCodes", steadier);
        if (peers.isEmpty()) return out.put("reason", "没有已核实的同板块样本。");
        List<String> dates = calendar(series(replies, INDEX), now);
        if (dates.isEmpty()) return out.put("reason", "无法确认最近60个完整交易日的共同交易日历。");
        String today = dayFormat().format(new Date(now)), target = symbol(targetCode);
        double[] targetCloses = closes(series(replies, target), target, dates, today, now);
        if (targetCloses == null) return out.put("reason", "目标股票缺少完整、同期且有成交的前复权日线。");
        Metrics reference = metrics(targetCloses);
        rows.put(reference.row(targetCode));
        out.put("from", dates.get(0)).put("to", dates.get(SESSIONS)).put("sessions", SESSIONS);
        for (String peer : peers) {
            String sym = symbol(peer);
            double[] history = closes(series(replies, sym), sym, dates, today, now);
            if (history == null) {
                excluded.put(new JSONObject().put("code", peer).put("reason", "同期前复权日线缺失、未收盘或含无成交日"));
                continue;
            }
            Metrics comparison = metrics(history);
            rows.put(comparison.row(peer));
            if (comparison.steadierThan(reference)) steadier.put(peer);
        }
        out.put("excludedCount", excluded.length());
        if (rows.length() < 2) return out.put("reason", "没有取得可与目标股票逐日对齐的同行数据。");
        return out.put("available", true);
    }
}
