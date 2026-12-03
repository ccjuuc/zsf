package cn.jiaoyijiancha.app;

import java.io.InterruptedIOException;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Eastmoney's daily large-order classification for one verified industry. */
final class SectorOrderFlow {
    private static final String BASE = "https://push2his.eastmoney.com/api/qt/stock/fflow/daykline/get?lmt=40&klt=101&secid=90.";
    private static final String FIELDS = "&fields1=f1,f2,f3,f7&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61,f62,f63&ut=b2884a393a59ad64002292a3e90d46a5";
    private static final Map<String,String> cache = new LinkedHashMap<String,String>(48, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,String> e) { return size() > 48; }
    };

    private SectorOrderFlow() {}

    // Give the provider a settlement window. At 15:00 a daily row can still reflect the closing auction.
    static String sessionDay(long now) { return PhoneMarket.lastCompletedDay(now - 30 * 60_000L); }

    static JSONObject load(JSONObject sector, long now, long deadline) throws JSONException, InterruptedIOException {
        String board = sector.optString("boardCode");
        if (!"东方财富F10三级行业".equals(sector.optString("membershipSource")) || !board.matches("BK[0-9]{4,6}")) return null;
        return loadIdentified(sector, now, deadline);
    }

    /** The radar identifies an industry by its market-90 listing, independently of the order's F10 membership. */
    static JSONObject radarCloses(String board, String name, long now, long deadline) throws JSONException, InterruptedIOException {
        if (!board.matches("BK[0-9]{4,6}") || name.isEmpty()) return null;
        JSONObject result = loadIdentified(new JSONObject().put("boardCode", board).put("name", name), now, deadline);
        return result == null ? null : result.optJSONObject("verifiedBoardCloses");
    }

    private static JSONObject loadIdentified(JSONObject sector, long now, long deadline) throws JSONException, InterruptedIOException {
        String board = sector.optString("boardCode");
        String key = board + "/" + sector.optString("name") + "/" + sessionDay(now);
        synchronized (cache) {
            String saved = cache.get(key);
            if (saved != null) return new JSONObject(saved);
        }
        JSONObject snap = measureIdentified(sector, SectorMembers.read(BASE + board + FIELDS, deadline), now);
        if (snap != null && snap.has("netYuan") && snap.getJSONObject("verifiedBoardCloses").length() >= 24) {
            synchronized (cache) { cache.put(key, snap.toString()); }
        }
        return snap;
    }

    static JSONObject measure(JSONObject sector, JSONObject response, long now) throws JSONException {
        if (sector == null || !"东方财富F10三级行业".equals(sector.optString("membershipSource"))) return null;
        return measureIdentified(sector, response, now);
    }

    private static JSONObject measureIdentified(JSONObject sector, JSONObject response, long now) throws JSONException {
        if (sector == null || response == null || response.optInt("rc", -1) != 0) return null;
        JSONObject data = response.optJSONObject("data");
        String board = sector.optString("boardCode"), name = sector.optString("name");
        if (data == null || !board.matches("BK[0-9]{4,6}") || name.isEmpty()
                || data.optInt("market", -1) != 90 || !board.equals(data.optString("code")) || !name.equals(data.optString("name"))) return null;
        JSONArray rows = data.optJSONArray("klines");
        if (rows == null || rows.length() > 40) return null;
        String expected = sessionDay(now), today = PhoneMarket.iso(now).substring(0,10);
        Map<String,String[]> dated = new TreeMap<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            String[] fields = rows.optString(i).split(",", -1);
            String day = fields[0];
            if (!day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || day.compareTo(expected) > 0) continue;
            if (!seen.add(day)) { dated.remove(day); continue; }
            long midnight = TrendContext.parse(day, "yyyy-MM-dd");
            if (fields.length == 13 && midnight > 0 && day.equals(PhoneMarket.lastCompletedDay(midnight + 16 * 3600000L)))
                dated.put(day, fields);
        }
        JSONObject closes = new JSONObject();
        for (Map.Entry<String,String[]> entry : dated.entrySet()) {
            String day = entry.getKey();
            String[] fields = entry.getValue();
            long midnight = TrendContext.parse(day, "yyyy-MM-dd");
            String[] prior = dated.get(PhoneMarket.lastCompletedDay(midnight));
            double price = decimal(fields[11]), previous = prior == null ? Double.NaN : decimal(prior[11]);
            double change = decimal(fields[12]);
            if (price > 0 && price < 1e8 && previous > 0 && previous < 1e8 && Math.abs(change) < 100
                    && Math.abs(100 * (price / previous - 1) - change) <= .021
                    && (!today.equals(day) || closeMatches(sector, today, price, change, now))) closes.put(day, price);
        }
        JSONObject out = new JSONObject().put("boardCode", board).put("boardName", name).put("verifiedBoardCloses", closes);
        String[] selected = dated.get(expected);
        JSONObject flow = selected == null ? null : cash(selected, sector, expected, today, now);
        if (flow == null) return closes.length() == 0 ? null : out;
        return out.put("date", expected).put("netYuan", flow.getDouble("netYuan")).put("netPct", flow.getDouble("netPct"));
    }

    private static double decimal(String value) {
        try { return Double.parseDouble(value); }
        catch (NumberFormatException invalid) { return Double.NaN; }
    }

    private static boolean closeMatches(JSONObject sector, String today, double price, double change, long now) {
        long stamp = sector.optLong("quoteTimeMs");
        return stamp >= TrendContext.parse(today + " 15:00", "yyyy-MM-dd HH:mm") && stamp <= now
                && Math.abs(sector.optDouble("boardLast") - price) <= .011 && Math.abs(sector.optDouble("boardChangePct") - change) <= .021;
    }

    private static JSONObject cash(String[] selected, JSONObject sector, String expected, String today, long now) throws JSONException {
        try {
            double net = Double.parseDouble(selected[1]), large = Double.parseDouble(selected[4]), xl = Double.parseDouble(selected[5]);
            double pct = Double.parseDouble(selected[6]), largePct = Double.parseDouble(selected[9]), xlPct = Double.parseDouble(selected[10]);
            double price = Double.parseDouble(selected[11]), change = Double.parseDouble(selected[12]);
            if (!(Math.abs(net) <= 1e14 && Math.abs(large) <= 1e14 && Math.abs(xl) <= 1e14 && Math.abs(net-large-xl) <= 2
                    && Math.abs(pct) <= 100 && Math.abs(largePct) <= 100 && Math.abs(xlPct) <= 100 && Math.abs(pct-largePct-xlPct) <= .016
                    && (pct == 0 || Math.signum(net) == Math.signum(pct)) && price > 0 && price < 1e8 && Math.abs(change) < 100)) return null;
            if (today.equals(expected) && !closeMatches(sector, today, price, change, now)) return null;
            return new JSONObject().put("netYuan", net).put("netPct", pct);
        } catch (NumberFormatException invalid) { return null; }
    }

    /** Return only reportable aggregates. The underlying date/close map never enters a review or journal. */
    static JSONObject publicCash(JSONObject raw) throws JSONException {
        if (raw == null || !raw.has("netYuan")) return null;
        return new JSONObject().put("date", raw.getString("date")).put("boardCode", raw.getString("boardCode"))
                .put("netYuan", raw.getDouble("netYuan")).put("netPct", raw.getDouble("netPct"));
    }

    static String summary(JSONObject flow) throws JSONException {
        return String.format(Locale.ROOT, "东方财富 %s 大单与超大单合计净额 %+.2f 万元，占成交额 %+.2f%%。",
                flow.getString("date"), flow.getDouble("netYuan") / 10000, flow.getDouble("netPct"));
    }
}
