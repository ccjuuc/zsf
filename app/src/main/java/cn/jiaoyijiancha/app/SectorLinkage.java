package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.InterruptedIOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Distinguishes synchronized quote direction from historical close-to-close correlation. */
final class SectorLinkage {
    private static final String LIST = "https://push2.eastmoney.com/api/qt/clist/get?pn=1&pz=8&po=1&np=1&fltt=2&fid=f6&fs=m%3A90%2Bt%3A2&fields=f12,f14,f3,f6,f104,f105,f106,f124";
    private static final String HISTORY = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=90.";
    private static final String QUERY = "&klt=101&fqt=0&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61&end=20500101&lmt=30";
    private static final String SCOPE = "成交额前八的东方财富行业板块中最多选三个，优先宽口径名称；行业层级可能重叠，仅代表抽样板块。";
    private static final Set<String> BROAD_NAMES = new HashSet<>(Arrays.asList(
            "电子","机械设备","通信","医药生物","电力设备","银行","非银金融","汽车","计算机","传媒","食品饮料","家用电器",
            "有色金属","基础化工","房地产","交通运输","建筑装饰","建筑材料","国防军工","钢铁","煤炭","公用事业","石油石化",
            "社会服务","商贸零售","环保","纺织服饰","轻工制造","农林牧渔","美容护理"));
    private static final TimeZone ZONE = TimeZone.getTimeZone("Asia/Shanghai");

    private SectorLinkage() {}

    static JSONObject compare(JSONObject industry, JSONObject market, long now) throws JSONException, InterruptedIOException {
        String board = industry == null ? "" : industry.optString("boardCode");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        Map<String, JSONObject> histories = new ConcurrentHashMap<>();
        JSONArray peers = new JSONArray();
        if (board.matches("BK[0-9]{4,6}")) {
            JSONObject result = SectorMembers.read(LIST, deadline).optJSONObject("data");
            peers = select(result == null ? null : result.optJSONArray("diff"), industry, now);
            if (peers.length() > 0) {
                List<String> codes = new ArrayList<>();
                codes.add(board);
                for (int i = 0; i < peers.length(); i++) codes.add(peers.getJSONObject(i).getString("f12"));
                ExecutorService pool = Executors.newFixedThreadPool(codes.size());
                try {
                    List<Callable<Void>> tasks = new ArrayList<>();
                    for (String code : codes) tasks.add(() -> {
                        histories.put(code, SectorMembers.read(HISTORY + code + QUERY, deadline));
                        return null;
                    });
                    pool.invokeAll(tasks, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("已取消");
                } finally {
                    pool.shutdownNow();
                }
            }
        }
        return measure(industry, market, peers, histories, now);
    }

    private static String simple(String name) {
        return name.replaceFirst("[ⅠⅡⅢ]+$", "").trim();
    }

    static JSONArray select(JSONArray rows, JSONObject industry, long now) throws JSONException {
        JSONArray out = new JSONArray();
        Set<String> codes = new HashSet<>();
        List<String> names = new ArrayList<>();
        codes.add(industry.optString("boardCode"));
        String own = simple(industry.optString("name"));
        if (!own.isEmpty()) names.add(own);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; rows != null && i < Math.min(8, rows.length()) && out.length() < 3; i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null || !(row.optDouble("f6") > 0)) continue;
                long rankTime = row.optLong("f124");
                if (rankTime > now / 1000 || rankTime < (now - TimeUnit.DAYS.toMillis(12)) / 1000) continue;
                String code = row.optString("f12"), name = simple(row.optString("f14"));
                if (!code.matches("BK[0-9]{4,6}") || !name.matches("[\\p{L}\\p{N}·、＆&（）() /-]{1,32}")
                        || name.equals("null") || name.equals("-")
                        || codes.contains(code) || (pass == 0 && !BROAD_NAMES.contains(name))) continue;
                boolean overlap = false;
                for (String old : names) if (old.contains(name) || name.contains(old)) overlap = true;
                if (overlap) continue;
                codes.add(code);
                names.add(name);
                out.put(row);
            }
        }
        return out;
    }

    private static SimpleDateFormat format(String pattern) {
        SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.US);
        f.setTimeZone(ZONE);
        f.setLenient(false);
        return f;
    }

    private static long parseStamp(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\+08:00")) return 0;
        try { return format("yyyy-MM-dd'T'HH:mm:ss'+08:00'").parse(value).getTime(); }
        catch (ParseException invalid) { return 0; }
    }

    private static boolean current(long stamp, long now) {
        return PhoneMarket.comparableSnapshot(stamp, now, 300000);
    }

    private static boolean synchronizedQuotes(long a, long b, long now) {
        return current(a, now) && current(b, now) && Math.abs(a - b) <= 300_000;
    }

    private static final class Window {
        final List<String> dates = new ArrayList<>();
        final List<Double> closes = new ArrayList<>();
    }

    private static Window window(JSONObject reply, String code, boolean includeToday, long now) {
        JSONObject data = reply == null || reply.optInt("rc", -1) != 0 ? null : reply.optJSONObject("data");
        if (data == null || !code.equals(data.optString("code"))) return null;
        JSONArray lines = data.optJSONArray("klines");
        if (lines == null || lines.length() > 32) return null;
        SimpleDateFormat date = format("yyyy-MM-dd");
        String today = date.format(new Date(now)), previous = "";
        Calendar parsed = Calendar.getInstance(ZONE);
        Window w = new Window();
        long latest = 0;
        try {
            for (int i = 0; i < lines.length(); i++) {
                String[] row = lines.getString(i).split(",", -1);
                if (row.length < 9 || !row[0].matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || row[0].compareTo(previous) <= 0
                        || row[0].compareTo(today) > 0) return null;
                previous = row[0];
                long stamp = date.parse(row[0]).getTime();
                parsed.setTimeInMillis(stamp);
                if (parsed.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY || parsed.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) return null;
                if (row[0].equals(today) && !includeToday) continue;
                double close = Double.parseDouble(row[2]), volume = Double.parseDouble(row[5]);
                if (!(close >= 0.01 && close < 1e8 && volume > 0 && volume < 1e16)) return null;
                if (!w.closes.isEmpty()) {
                    double reported = Double.parseDouble(row[8]);
                    double change = (close / w.closes.get(w.closes.size() - 1) - 1) * 100;
                    if (!(Math.abs(change - reported) <= 0.08)) return null;
                }
                w.closes.add(close);
                w.dates.add(row[0]);
                latest = stamp;
            }
        } catch (ParseException | JSONException | NumberFormatException invalid) { return null; }
        return w.dates.size() >= 21 && now - latest < TimeUnit.DAYS.toMillis(12) ? w : null;
    }

    private static Double correlation(Window a, Window b) {
        if (a == null || b == null) return null;
        int ai = a.closes.size() - 21, bi = b.closes.size() - 21;
        if (!a.dates.subList(ai, ai + 21).equals(b.dates.subList(bi, bi + 21))) return null;
        double meanX = 0, meanY = 0, xx = 0, yy = 0, xy = 0;
        for (int i = 1; i <= 20; i++) {
            double x = a.closes.get(ai + i) / a.closes.get(ai + i - 1) - 1;
            double y = b.closes.get(bi + i) / b.closes.get(bi + i - 1) - 1;
            double dx = x - meanX, dy = y - meanY;
            meanX += dx / i;
            meanY += dy / i;
            xx += dx * (x - meanX);
            yy += dy * (y - meanY);
            xy += dx * (y - meanY);
        }
        if (xx < 1e-14 || yy < 1e-14) return null;
        return Math.round(Math.max(-1, Math.min(1, xy / Math.sqrt(xx * yy))) * 1000) / 1000.0;
    }

    private static boolean validPct(double value) { return Math.abs(value) <= 1000; }
    private static String signed(double value) { return String.format(Locale.US, "%+.2f", value); }

    static JSONObject measure(JSONObject industry, JSONObject market, JSONArray samples,
                              Map<String, JSONObject> histories, long now) throws JSONException {
        JSONObject out = new JSONObject().put("source", "东方财富行业行情、行业指数日线；个股行情取自腾讯")
                .put("scope", SCOPE).put("available", false);
        String board = industry == null ? "" : industry.optString("boardCode");
        if (!board.matches("BK[0-9]{4,6}")) return out.put("summary", "缺少已核实的行业指数，无法比较板块联动。");
        String name = industry.optString("name");
        long boardTime = industry.optLong("quoteTimeMs");
        long stockTime = market == null ? 0 : parseStamp(market.optString("asOf"));
        double boardChange = industry.optDouble("boardChangePct");
        double change = market == null ? Double.NaN : market.optDouble("changePct");
        out.put("boardCode", board).put("boardName", name);
        boolean matched = synchronizedQuotes(boardTime, stockTime, now) && validPct(boardChange) && validPct(change);
        StringBuilder summary = new StringBuilder();
        if (matched) {
            double spread = Math.round((change - boardChange) * 100) / 100.0;
            out.put("stockBoardSpreadPp", spread).put("stockChangePct", change).put("boardChangePct", boardChange)
                    .put("quoteAsOf", PhoneMarket.iso(boardTime));
            summary.append("个股").append(signed(change)).append("%，").append(name).append(signed(boardChange))
                    .append("%，相差").append(signed(spread)).append("个百分点。");
        } else summary.append("个股与").append(name).append("缺少同步报价。");
        JSONObject breadth = industry.optJSONObject("breadth");
        if (current(boardTime, now) && breadth != null && breadth.optInt("up",-1) >= 0
                && breadth.optInt("down",-1) >= 0 && breadth.optInt("flat",-1) >= 0) {
            out.put("breadth", breadth);
            summary.append("行业内").append(breadth.optInt("up")).append("涨、").append(breadth.optInt("down"))
                    .append("跌、").append(breadth.optInt("flat")).append("平。");
        }
        Calendar clock = Calendar.getInstance(ZONE);
        clock.setTimeInMillis(now);
        boolean afterClose = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE) >= 930;
        clock.set(Calendar.HOUR_OF_DAY, 15);
        clock.set(Calendar.MINUTE, 0);
        clock.set(Calendar.SECOND, 0);
        clock.set(Calendar.MILLISECOND, 0);
        long closeTime = clock.getTimeInMillis();
        JSONArray partners = new JSONArray();
        boolean partnerEvidence = false;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject row = samples.getJSONObject(i);
            String code = row.getString("f12"), peer = row.getString("f14");
            JSONObject partner = new JSONObject().put("code", code).put("name", peer);
            double pct = row.optDouble("f3");
            long quoted = row.optLong("f124") * 1000L;
            String direction = null;
            boolean aligned = synchronizedQuotes(boardTime, quoted, now);
            if (aligned && validPct(boardChange) && validPct(pct)) {
                direction = pct == 0 || boardChange == 0 ? "含持平" : Math.signum(pct) != Math.signum(boardChange)
                        ? "反向" : (pct > 0 ? "同涨" : "同跌");
                partner.put("currentDirection", direction).put("changePct", pct).put("quoteAsOf", PhoneMarket.iso(quoted));
            }
            boolean includeToday = afterClose && current(boardTime, now) && current(quoted, now)
                    && boardTime >= closeTime && quoted >= closeTime;
            Window own = window(histories.get(board), board, includeToday, now);
            Window other = window(histories.get(code), code, includeToday, now);
            Double r = correlation(own, other);
            if (r != null) {
                partner.put("correlation20", r).put("sessions", 20).put("from", own.dates.get(own.dates.size() - 21))
                        .put("to", own.dates.get(own.dates.size() - 1));
            } else partner.put("historyStatus", "缺少对齐且有波动的20个完整日收益。");
            if (direction != null || r != null) {
                partnerEvidence = true;
                summary.append(peer);
                if (direction != null) summary.append("当日").append(direction);
                if (r != null) summary.append(direction == null ? "" : "，").append("近20日收益相关").append(String.format(Locale.US, "%.2f", r));
                summary.append("。");
            } else partner.put("status", "缺少同期快照或20个对齐的有效日收益。");
            partners.put(partner);
        }
        if (!partnerEvidence) summary.append("未取得可比的跨行业行情。");
        else summary.append("板块样本层级可能重叠，仅反映共变。");
        return out.put("available", matched || partnerEvidence).put("partners", partners).put("summary", summary.toString());
    }
}
