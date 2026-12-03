package cn.jiaoyijiancha.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Local, dated decisions. The user's execution annotation is separate from the original advice. */
final class DecisionJournal extends SQLiteOpenHelper {
    private static final int PAGE_SIZE = 15;
    private static DecisionJournal instance;

    static synchronized DecisionJournal open(Context context) {
        if (instance == null) instance = new DecisionJournal(context.getApplicationContext());
        return instance;
    }

    private DecisionJournal(Context context) { super(context, "review-journal.db", null, 3); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE decisions (id INTEGER PRIMARY KEY, report TEXT NOT NULL,"
                + " execution TEXT NOT NULL DEFAULT '待核对', fillShares INTEGER, fillTiming TEXT)");
        ScreenshotOutcomeStore.create(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE decisions ADD COLUMN fillShares INTEGER");
            db.execSQL("ALTER TABLE decisions ADD COLUMN fillTiming TEXT");
        }
        if (oldVersion < 3) ScreenshotOutcomeStore.create(db);
    }

    void record(JSONObject result, JSONObject order) throws JSONException {
        JSONObject meta = result.getJSONObject("meta"), advice = result.getJSONObject("advice");
        String code = order.getString("code");
        if (!code.matches("[0-9]{6}")) throw new JSONException("Invalid journal symbol");
        JSONObject entry = new JSONObject().put("code", code).put("side", order.opt("side"))
                .put("price", order.opt("price")).put("quantity", order.opt("quantity"))
                .put("at", meta.getString("generatedAt")).put("asOf", meta.opt("marketAsOf"))
                .put("name", meta.opt("marketName")).put("last", meta.opt("marketPrice"))
                .put("title", advice.opt("decisionTitle")).put("summary", advice.getString("summary"))
                .put("sizing", advice.opt("sizing")).put("actions", advice.getJSONArray("actions"));
        entry.put("strategy", advice.opt("strategy"));
        if (advice.isNull("strategy")) entry.put("rotation", advice.opt("rotation"));
        entry.put("marketRadar", meta.opt("marketRadar"));
        entry.put("relativeStrengthSummary", meta.opt("relativeStrengthSummary"));
        entry.put("screenerSummary", meta.opt("screenerSummary"));
        entry.put("orderVsQuote", meta.opt("orderVsQuote"));
        entry.put("orderPayoff", meta.opt("orderPayoff"));
        entry.put("orderComparison",meta.opt("orderComparison"));
        entry.put("tradePoint", meta.opt("tradePoint"));
        JSONObject alternatives = meta.optJSONObject("orderAlternatives");
        JSONObject strategy = advice.optJSONObject("strategy");
        if (meta.optBoolean("screenshotReview") && alternatives != null && code.equals(alternatives.optString("targetCode"))
                && (strategy == null || !strategy.optBoolean("expired"))
                && ("none".equals(alternatives.optString("status")) || alternatives.optLong("validUntilMs") > System.currentTimeMillis())) {
            entry.put("orderAlternatives", alternatives);
        }
        entry.put("activityScreen", meta.opt("activityScreen"));
        entry.put("sectorBuyingSummary", meta.opt("sectorBuyingSummary"));
        entry.put("monthlyLinkage", meta.opt("monthlyLinkage"));
        JSONObject trends = meta.optJSONObject("trends"), repair = trends == null ? null : trends.optJSONObject("reboundWindow");
        if (repair != null) entry.put("reboundSummary", repair.opt("summary"));
        for (String section : new String[]{"market", "sector", "backdrop", "history", "limitations",
                "marketOutlook", "priceLevels", "nextDayPlan"}) {
            entry.put(section, advice.opt(section));
        }
        ContentValues values = new ContentValues();
        values.put("report", entry.toString());
        long now = System.currentTimeMillis();
        JSONObject snapshot = ScreenshotOutcomes.freeze(meta, entry, order, now);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long id = db.insertOrThrow("decisions", null, values);
            if (snapshot != null) ScreenshotOutcomeStore.add(db, id, snapshot);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    static String shanghaiDate(String stamp) {
        if (stamp == null || stamp.isEmpty()) return "";
        long ms = TradeTiming.timestamp(stamp);
        if (ms <= 0 && stamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z")) {
            java.text.SimpleDateFormat utc = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.ROOT);
            utc.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            utc.setLenient(false);
            try { ms = utc.parse(stamp.substring(0, 19)).getTime(); }
            catch (java.text.ParseException ignored) { }
        }
        if (ms > 0) return PhoneMarket.iso(ms).substring(0, 10);
        return stamp.length() >= 10 && stamp.substring(0, 10).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                ? stamp.substring(0, 10) : "";
    }

    private static boolean inRange(String date, String fromDay, String toDay) {
        if (fromDay.isEmpty() && toDay.isEmpty()) return true;
        if (date.isEmpty()) return false;
        return (fromDay.isEmpty() || date.compareTo(fromDay) >= 0)
                && (toDay.isEmpty() || date.compareTo(toDay) <= 0);
    }

    static boolean isAdvisedHold(JSONObject d) {
        if (d == null) return false;
        JSONObject st = d.optJSONObject("strategy");
        String title = st != null ? st.optString("decision") : d.optString("title");
        return (shares(st, "shares") == 0)
                || title.contains("暂缓") || title.contains("暂停") || title.contains("排除") || title.contains("等待");
    }

    private static long shares(JSONObject record, String field) {
        Object value = record == null ? null : record.opt(field);
        if (!(value instanceof Number)) return -1;
        double n = ((Number) value).doubleValue();
        return n >= 0 && n <= Integer.MAX_VALUE && n == Math.floor(n) ? (long)n : -1;
    }

    static String executionCheck(JSONObject row) {
        String state = row.optString("execution");
        boolean trade = "已成交".equals(state) || "部分成交".equals(state);
        if (isAdvisedHold(row)) {
            if (trade) return "ignoredHold";
            if ("未成交".equals(state)) return "disciplinedSkip";
        }
        if (!trade) return "unassessed";
        JSONObject strategy = row.optJSONObject("strategy");
        long actual = shares(row, "fillShares"), advised = shares(strategy, "shares"), ceiling = shares(strategy, "upperBoundShares");
        if (actual > 0 && ((advised >= 0 && actual > advised) || (ceiling >= 0 && actual > ceiling))) return "overLimit";
        if (actual <= 0 || advised <= 0) return "unverifiedExecution";
        String side = row.optString("side");
        if (!("买入".equals(side) || "卖出".equals(side))) return "unverifiedExecution";
        Object ready = strategy.opt("买入".equals(side) ? "buyReady" : "sellReady");
        String timing = row.optString("fillTiming");
        if (strategy.optBoolean("expired") || Boolean.FALSE.equals(ready) || "miss".equals(timing)) return "invalidTiming";
        return Boolean.TRUE.equals(ready) && "confirmed".equals(timing) ? "executedOk" : "unverifiedExecution";
    }

    static final class Discipline {
        private int ignored, skipped, ok, over, late, unknown;
        private final java.util.List<String> codes = new java.util.ArrayList<>();

        void add(JSONObject row) {
            switch (executionCheck(row)) {
                case "ignoredHold":
                    ignored++;
                    String code = row.optString("code");
                    if (!code.isEmpty() && codes.size() < 3 && !codes.contains(code)) codes.add(code);
                    break;
                case "disciplinedSkip": skipped++; break;
                case "executedOk": ok++; break;
                case "overLimit": over++; break;
                case "invalidTiming": late++; break;
                case "unverifiedExecution": unknown++; break;
            }
        }

        JSONObject write(JSONObject out) throws JSONException {
            return out.put("ignoredHold", ignored).put("disciplinedSkip", skipped).put("executedOk", ok)
                    .put("overLimit", over).put("invalidTiming", late).put("unverifiedExecution", unknown)
                    .put("ignoredCodes", new JSONArray(codes));
        }
    }

    JSONObject page(long before) throws JSONException {
        return page(before, "", "");
    }

    JSONObject page(long before, String fromRaw, String toRaw) throws JSONException {
        String fromDay = fromRaw != null && fromRaw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") ? fromRaw : "";
        String toDay = toRaw != null && toRaw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") ? toRaw : "";
        boolean filtered = !fromDay.isEmpty() || !toDay.isEmpty();
        JSONArray items = new JSONArray();
        boolean more = false;
        int total = 0, buys = 0, sells = 0, executed = 0, skipped = 0, pending = 0;
        Discipline discipline = new Discipline();
        String where = before > 0 ? "id < ?" : null;
        String[] args = before > 0 ? new String[]{Long.toString(before)} : null;
        String limit = !filtered && before > 0 ? Integer.toString(PAGE_SIZE + 1) : null;
        try (Cursor c = getReadableDatabase().query("decisions", new String[]{"id","report","execution","fillShares","fillTiming"},
                where, args, null, null, "id DESC", limit)) {
            while (c.moveToNext()) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                long rowId = c.getLong(0);
                JSONObject report = new JSONObject(c.getString(1));
                String exec = c.getString(2);
                if (filtered && !inRange(shanghaiDate(report.optString("at")), fromDay, toDay)) continue;
                report.put("execution", exec);
                if (!c.isNull(3)) report.put("fillShares", c.getLong(3));
                if (!c.isNull(4)) report.put("fillTiming", c.getString(4));
                if (before <= 0) {
                    total++;
                    String side = report.optString("side");
                    if ("买入".equals(side)) buys++;
                    else if ("卖出".equals(side)) sells++;
                    boolean didTrade = "已成交".equals(exec) || "部分成交".equals(exec);
                    if (didTrade) executed++;
                    else if ("未成交".equals(exec)) skipped++;
                    else pending++;
                    discipline.add(report);
                }
                if (items.length() < PAGE_SIZE) {
                    items.put(report.put("id", rowId));
                } else {
                    more = true;
                    if (before > 0) break;
                }
            }
        }
        JSONObject out = new JSONObject().put("items", items).put("more", more);
        if (before <= 0) {
            out.put("summary", discipline.write(new JSONObject().put("total", total).put("buyCount", buys).put("sellCount", sells)
                    .put("executedCount", executed).put("skippedCount", skipped).put("pendingCount", pending)));
        }
        return out;
    }

    boolean mark(long id, String state) {
        return mark(id, state, 0, "unknown");
    }

    boolean mark(long id, String state, long actual, String timing) {
        if (id <= 0 || !("待核对".equals(state) || "未成交".equals(state)
                || "部分成交".equals(state) || "已成交".equals(state))) return false;
        boolean trade = "部分成交".equals(state) || "已成交".equals(state);
        if (actual < 0 || actual > Integer.MAX_VALUE || !( "unknown".equals(timing)
                || "confirmed".equals(timing) || "miss".equals(timing))) return false;
        if (!trade && (actual != 0 || !"unknown".equals(timing))) return false;
        ContentValues values = new ContentValues();
        values.put("execution", state);
        if (actual > 0) values.put("fillShares", actual); else values.putNull("fillShares");
        if ("unknown".equals(timing)) values.putNull("fillTiming"); else values.put("fillTiming", timing);
        return getWritableDatabase().update("decisions", values, "id = ?", new String[]{Long.toString(id)}) == 1;
    }
}
