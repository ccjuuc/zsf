package cn.jiaoyijiancha.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.io.IOException;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Reads user-selected wscqs/stock_notes SQLite backups without modifying them. */
final class NotebookHistoryReader {
    private static final String[] KEYS = {"p_price_buy", "p_price_sale", "p_price_remark",
            "p_market_cap_buy", "p_market_cap_sale", "p_market_remark", "p_pe_ttm_buy", "p_pe_ttm_sale",
            "p_pe_ttm_remark", "r_all_remark", "r_event_remark"};
    private static final String[] LABELS = {"计划买入价", "计划卖出价", "价格条件理由",
            "买入市值目标（原值）", "卖出市值目标（原值）", "市值条件理由", "买入市盈率目标",
            "卖出市盈率目标", "市盈率条件理由", "个股备注", "事件记录"};
    private NotebookHistoryReader() {}
    private static Set<String> cols(SQLiteDatabase db, String table) throws IOException {
        try (Cursor c = db.rawQuery("SELECT sql FROM sqlite_master WHERE name=? AND type='table'",
                     new String[] {table})) {
            if (!c.moveToFirst())
                return Collections.emptySet();
            if (c.getString(0) == null
                    || !c.getString(0).toUpperCase(Locale.ROOT).startsWith("CREATE TABLE"))
                throw new ImportIssue("不支持该备份的数据库结构。");
        }
        Set<String> out = new HashSet<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext()) out.add(c.getString(c.getColumnIndexOrThrow("name")));
        }
        return out;
    }
    private static String text(Cursor c, String name, int max) {
        int i = c.getColumnIndex(name);
        if (i < 0 || c.isNull(i))
            return "";
        String s = c.getString(i).trim();
        return s.length() > max ? s.substring(0, max) : s;
    }
    private static String rich(String raw) {
        if (raw.length() > 48000)
            return "";
        if (!raw.startsWith("[") && !raw.startsWith("{"))
            return raw.substring(0, Math.min(raw.length(), 800));
        try {
            Object parsed = new JSONTokener(raw).nextValue();
            JSONArray ops = parsed instanceof JSONObject ? ((JSONObject) parsed).optJSONArray("ops")
                    : parsed instanceof JSONArray        ? (JSONArray) parsed
                                                         : null;
            StringBuilder b = new StringBuilder();
            if (ops != null)
                for (int i = 0; i < ops.length() && b.length() < 800; i++) {
                    JSONObject op = ops.optJSONObject(i);
                    if (op != null && op.opt("insert") instanceof String)
                        b.append(op.optString("insert"));
                }
            return b.substring(0, Math.min(800, b.length())).trim();
        } catch (Exception e) {
            return "";
        }
    }
    private static String day(String raw) {
        try {
            long s = Long.parseLong(raw);
            if (s < 631152000L || s > System.currentTimeMillis() / 1000 + 86400)
                return "";
            String date = HistoryLedger.formatted(s * 1000, "yyyy-MM-dd", true);
            return date.compareTo(HistoryLedger.formatted(System.currentTimeMillis(), "yyyy-MM-dd", true))
                            <= 0
                    ? date
                    : "";
        } catch (NumberFormatException e) {
            return "";
        }
    }
    private static int leg(HistoryLedger ledger, Set<String> seen, String code, String side, String date,
            String p, String q) throws Exception {
        double price = HistoryLedger.number(p), qty = HistoryLedger.number(q);
        if (date.isEmpty() || !(price > 0 && price <= 10000000) || !(qty > 0 && qty <= Integer.MAX_VALUE)
                || qty != Math.floor(qty))
            return 0;
        JSONArray r =
                new JSONArray().put(date).put("").put(code).put(side).put((int) qty).put(price).put(0);
        if (!seen.add(r.toString()))
            return -1;
        ledger.append(r);
        return 1;
    }
    static HistoryLedger read(File file) throws Exception {
        HistoryLedger out = new HistoryLedger();
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                     SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS)) {
            db.execSQL("PRAGMA trusted_schema=OFF");
            Set<String> stock = cols(db, "stock_items"), trade = cols(db, "stock_trades");
            if (!stock.containsAll(Arrays.asList("id", "market_type", "code", "op_delete")))
                throw new ImportIssue("数据库不是可识别的股票笔记备份，请从原应用重新导出。");
            Map<String, String> ids = new HashMap<>();
            Set<String> duplicateSymbols = new HashSet<>();
            StringBuilder query = new StringBuilder("SELECT id,market_type,code");
            for (String k : KEYS)
                if (stock.contains(k))
                    query.append(",substr(").append(k).append(",1,400) AS ").append(k);
            if (stock.contains("r_note"))
                query.append(",substr(r_note,1,48001) AS r_note");
            if (stock.contains("r_hold_status"))
                query.append(",r_hold_status");
            query.append(" FROM stock_items WHERE op_delete=0");
            try (Cursor c = db.rawQuery(query.toString(), null)) {
                while (c.moveToNext()) {
                    String raw = text(c, "code", 24).toLowerCase(Locale.ROOT),
                           code = raw.replaceFirst("^(sh|sz|bj)", "");
                    String market = HistoryLedger.exchange(code),
                           stored = text(c, "market_type", 16).toLowerCase(Locale.ROOT);
                    if (market.isEmpty() || !stored.isEmpty() && !stored.equals(market)
                            || !raw.equals(code) && !raw.equals(market + code))
                        continue;
                    ids.put(text(c, "id", 32), code);
                    if (out.plans.has(code)) {
                        duplicateSymbols.add(code);
                        continue;
                    }
                    JSONObject plan = new JSONObject();
                    for (int i = 0; i < KEYS.length; i++) {
                        String v = text(c, KEYS[i], 400);
                        if (!v.isEmpty())
                            plan.put(LABELS[i], v);
                    }
                    String hold = text(c, "r_hold_status", 3);
                    if (hold.matches("[123]"))
                        plan.put("手记操作状态",
                                new String[] {"", "锁仓", "停买", "停卖"}[Integer.parseInt(hold)]);
                    out.plans.put(code,
                            new JSONObject()
                                    .put("code", code)
                                    .put("plan", plan)
                                    .put("note", rich(text(c, "r_note", 48001)))
                                    .put("recentTradeRemarks", new JSONArray()));
                    if (ids.size() > 10000)
                        throw new ImportIssue("备份证券数量过多，请导入较小备份。");
                }
            }
            for (String symbol : duplicateSymbols) out.plans.remove(symbol);
            int skipped = 0, duplicates = 0;
            Set<String> seen = new HashSet<>();
            if (trade.containsAll(Arrays.asList("id", "stock_id", "trade_type"))) {
                StringBuilder projection = new StringBuilder("SELECT stock_id,trade_type");
                for (String k : new String[] {"trade_date", "close_date", "price", "shares", "open_price",
                             "open_shares", "close_price", "close_shares", "remark"}) {
                    if (trade.contains(k))
                        projection.append(",substr(")
                                .append(k)
                                .append(",1,")
                                .append(k.equals("remark") ? 300 : 40)
                                .append(") AS ")
                                .append(k);
                }
                projection.append(" FROM stock_trades ORDER BY id DESC");
                try (Cursor c = db.rawQuery(projection.toString(), null)) {
                    while (c.moveToNext()) {
                        String code = ids.get(text(c, "stock_id", 32)), type = text(c, "trade_type", 6);
                        if (code == null || !type.matches("[01]")) {
                            skipped++;
                            continue;
                        }
                        JSONObject note = out.plans.optJSONObject(code);
                        String remark = text(c, "remark", 300);
                        if (note != null && !remark.isEmpty()) {
                            JSONArray a = note.getJSONArray("recentTradeRemarks");
                            if (a.length() < 6)
                                a.put(remark);
                        }
                        boolean buy = type.equals("0");
                        String open = day(text(c, "trade_date", 40)),
                               close = day(text(c, "close_date", 40));
                        int pi = c.getColumnIndex("open_price"), qi = c.getColumnIndex("open_shares");
                        int result = leg(out, seen, code, buy ? "买入" : "卖出", open,
                                text(c, pi >= 0 && !c.isNull(pi) ? "open_price" : "price", 40),
                                text(c, qi >= 0 && !c.isNull(qi) ? "open_shares" : "shares", 40));
                        if (result == 0)
                            skipped++;
                        else if (result < 0)
                            duplicates++;
                        String cp = text(c, "close_price", 40), cq = text(c, "close_shares", 40);
                        if (!cp.isEmpty() || !cq.isEmpty() || !close.isEmpty()) {
                            result = leg(out, seen, code, buy ? "卖出" : "买入",
                                    close.compareTo(open) < 0 ? "" : close, cp, cq);
                            if (result == 0)
                                skipped++;
                            else if (result < 0)
                                duplicates++;
                        }
                    }
                }
            }
            out.warnings.put("手工交易记录未经券商核实，可能不完整。计划价和创建时间不作为成交依据。");
            if (skipped > 0)
                out.warnings.put("已略过 " + skipped + " 项缺少有效成交字段或不适用的记录。");
            if (duplicates > 0)
                out.warnings.put(duplicates + " 项手记与其他同日同股同向同价同量记录重合，按一次计数。");
        }
        return out;
    }
}
