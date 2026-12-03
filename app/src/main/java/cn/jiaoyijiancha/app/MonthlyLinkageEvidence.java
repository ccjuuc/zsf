package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Select the submitted symbol's measured relationships without modifying the shared monthly snapshot. */
final class MonthlyLinkageEvidence {
    private MonthlyLinkageEvidence() {}

    static JSONObject forStock(JSONObject snapshot, String code, String currentMonth) throws JSONException {
        JSONObject out = new JSONObject().put("state", "unavailable").put("stockCode", code);
        if (snapshot == null || snapshot.optInt("schema") != 1)
            return out.put("reason", "月度联动数据尚未取得。");
        String month = snapshot.optString("month"), start = snapshot.optString("start"), end = snapshot.optString("asOf");
        String membership = snapshot.optString("membershipDate");
        long monthStart = TrendContext.parse(month + "-01", "yyyy-MM-dd");
        String today = PhoneMarket.iso(System.currentTimeMillis()).substring(0,10);
        if (monthStart <= 0 || !month.matches("[0-9]{4}-(0[1-9]|1[0-2])") || currentMonth == null || month.compareTo(currentMonth) > 0
                || !validDate(start) || !validDate(end) || start.compareTo(end) > 0
                || !end.startsWith(PhoneMarket.iso(monthStart - 1).substring(0,7))
                || !validDate(membership) || !membership.startsWith(month + "-") || membership.compareTo(today) > 0)
            return out.put("reason", "月度联动数据的观察日期待核实。");
        out.put("month", month).put("start", start).put("asOf", end).put("market", snapshot.optString("market"))
                .put("membershipDate", snapshot.opt("membershipDate"));
        JSONObject stocks = snapshot.optJSONObject("stocks"), sectors = snapshot.optJSONObject("sectors");
        JSONObject stock = stocks == null || code == null || !code.matches("[0-9]{6}") ? null : stocks.optJSONObject(code);
        String sectorId = stock == null ? "" : stock.optString("sector");
        JSONObject sector = sectors == null ? null : sectors.optJSONObject(sectorId);
        if (stock == null || sector == null) return out.put("reason", "本期数据未覆盖该股及其已核实的行业归属。");
        out.put("state", month.equals(currentMonth) ? "ready" : "stale")
                .put("stockName", stock.optString("name")).put("sectorId", sectorId).put("sectorName", sector.optString("name"));
        JSONObject own = measurement(stock.optJSONObject("own"));
        if (own != null) out.put("own", own);
        out.put("sectors", partners(sector, sectors, sectorId, null))
                .put("peers", partners(stock, stocks, code, sectorId));
        return out;
    }

    private static boolean validDate(String value) {
        return value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && TrendContext.parse(value, "yyyy-MM-dd") > 0;
    }

    static void checkVintage(JSONObject evidence, long now) throws JSONException {
        if (!"ready".equals(evidence.optString("state"))) return;
        int order = evidence.optString("month").compareTo(PhoneMarket.iso(now).substring(0,7));
        if (order < 0) evidence.put("state", "stale");
        if (order > 0) evidence.put("state", "unavailable").put("reason", "月份与设备时间不符。");
    }

    private static JSONObject measurement(JSONObject row) throws JSONException {
        if (row == null || !(row.opt("r") instanceof Number) || !(row.opt("n") instanceof Number)) return null;
        double r = row.optDouble("r");
        int n = row.optInt("n");
        if (!(Math.abs(r) <= 1) || row.optDouble("n") != n || n < 48 || n > 60) return null;
        JSONObject metric = new JSONObject().put("r", r).put("n", n).put("stable", row.optBoolean("stable") && Math.abs(r) >= 0.45);
        int down = row.optInt("marketDownN",-1), both = row.optInt("bothDownN",-1);
        if (wholeCount(row, "marketDownN", down, n)) {
            metric.put("marketDownN", down);
            if (down >= 12 && wholeCount(row, "bothDownN", both, down)) metric.put("bothDownN", both);
        }
        return metric;
    }

    private static boolean wholeCount(JSONObject row, String key, int count, int limit) {
        return row.opt(key) instanceof Number && count == row.optDouble(key) && count >= 0 && count <= limit;
    }

    private static JSONObject positiveFor(JSONObject node, String other) throws JSONException {
        JSONArray rows = node.optJSONArray("positive");
        for (int i = 0; rows != null && i < Math.min(2, rows.length()); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !other.equals(row.optString("id"))) continue;
            JSONObject metric = measurement(row);
            if (metric != null && metric.optBoolean("stable") && metric.getDouble("r") > 0) return metric;
        }
        return null;
    }

    /** Top-two lists are directional rankings; a measured relationship can be retained at either endpoint. */
    static void matchRecentBuy(JSONObject snapshot, JSONObject data, JSONObject history, long now) throws JSONException {
        if (!"ready".equals(data.optString("state")) || snapshot == null) return;
        String code = data.optString("stockCode"), sector = data.optString("sectorId");
        JSONObject stocks = snapshot.optJSONObject("stocks"), own = stocks == null ? null : stocks.optJSONObject(code);
        if (own == null || sector.isEmpty() || !sector.equals(own.optString("sector"))) return;
        JSONObject strongest = null;
        for (Map.Entry<String, String> buy : SectorBuyingPattern.recentBrokerBuys(history, now).entrySet()) {
            String other = buy.getKey();
            JSONObject peer = stocks.optJSONObject(other);
            if (code.equals(other) || peer == null || !sector.equals(peer.optString("sector")) || peer.optString("name").isEmpty()) continue;
            JSONObject metric = positiveFor(own, other);
            if (metric == null) metric = positiveFor(peer, code);
            if (metric != null && (strongest == null || metric.getDouble("r") > strongest.getDouble("r"))) {
                metric.remove("stable");
                strongest = metric.put("id", other).put("name", peer.getString("name")).put("date", buy.getValue());
            }
        }
        if (strongest != null) data.put("recentLinkedBuy", strongest);
    }

    private static JSONArray partners(JSONObject source, JSONObject names, String self, String expectedSector) throws JSONException {
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (String sign : new String[]{"positive", "negative"}) {
            JSONArray candidates = source.optJSONArray(sign);
            int kept = 0;
            for (int i = 0; candidates != null && i < candidates.length() && kept < 2; i++) {
                JSONObject row = candidates.optJSONObject(i), metric = measurement(row);
                if (metric == null || !metric.optBoolean("stable") || (metric.optDouble("r") > 0) != sign.equals("positive")) continue;
                String id = row.optString("id");
                JSONObject target = names.optJSONObject(id);
                if (!id.matches(expectedSector == null ? "BK[0-9]{4,6}" : "[0-9]{6}")
                        || target == null || self.equals(id) || target.optString("name").isEmpty()
                        || expectedSector != null && !expectedSector.equals(target.optString("sector")) || !seen.add(id)) continue;
                metric.remove("stable");
                out.put(metric.put("id", id).put("name", target.getString("name")));
                kept++;
            }
        }
        return out;
    }

    /** Optional peer quotes travel in the same public batch as the submitted stock and its index. */
    static String peerSymbols(JSONObject data) {
        if (!"ready".equals(data.optString("state"))) return "";
        JSONArray peers = data.optJSONArray("peers");
        StringBuilder symbols = new StringBuilder();
        for (int i = 0; peers != null && i < peers.length(); i++) {
            try {
                JSONObject peer = peers.getJSONObject(i);
                if (!(peer.optDouble("r") > 0)) continue;
                String symbol = PhoneMarket.symbol(peer.getString("id"));
                symbols.append(",").append(symbol);
            }
            catch (IOException | JSONException invalid) { /* An unsupported peer cannot contribute a current quote. */ }
        }
        return symbols.toString();
    }

    static JSONObject sectorQuotes(JSONObject data, long deadline) throws InterruptedIOException {
        JSONArray sectors = data == null ? null : data.optJSONArray("sectors");
        if (data == null || !"ready".equals(data.optString("state")) || sectors == null || sectors.length() == 0)
            return new JSONObject();
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < Math.min(4, sectors.length()); i++) {
            JSONObject row = sectors.optJSONObject(i);
            if (row == null || !row.optString("id").matches("BK[0-9]{4,6}")) continue;
            if (ids.length() > 0) ids.append(",");
            ids.append("90.").append(row.optString("id"));
        }
        if (ids.length() == 0) return new JSONObject();
        return SectorMembers.read("https://push2.eastmoney.com/api/qt/ulist.np/get?fltt=2&invt=2&secids=" + ids
                + "&fields=f12,f13,f14,f2,f3,f18,f124", deadline);
    }

    static void compareSectors(JSONObject monthly, JSONObject sector, JSONObject batch, JSONObject generic, long now) throws JSONException {
        if (monthly == null || !"ready".equals(monthly.optString("state"))) return;
        monthly.put("checkedSectorQuotes", true);
        if (sector == null
                || !monthly.optString("sectorId").equals(sector.optString("boardCode"))) return;
        long stamp = sector.optLong("quoteTimeMs");
        double pct = sector.optDouble("boardChangePct");
        if (TradeTiming.timestamp(sector.optString("asOf")) != stamp || !PhoneMarket.comparableSnapshot(stamp, now, 180000)
                || !(Math.abs(pct) <= 1000)) return;
        JSONObject frame = batch == null || batch.optInt("rc",-1) != 0 ? null : batch.optJSONObject("data");
        JSONArray quotes = frame == null ? null : frame.optJSONArray("diff");
        JSONArray others = generic == null ? null : generic.optJSONArray("partners");
        JSONArray rows = monthly.optJSONArray("sectors");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject pair = rows.getJSONObject(i);
            for (int j = 0; quotes != null && j < Math.min(4, quotes.length()); j++) {
                JSONObject q = quotes.optJSONObject(j);
                if (q == null || q.optInt("f13",-1) != 90 || !pair.getString("id").equals(q.optString("f12"))
                        || !pair.getString("name").equals(q.optString("f14"))) continue;
                double last = q.optDouble("f2"), prev = q.optDouble("f18"), change = q.optDouble("f3");
                if (last > 0 && prev > 0 && Math.abs(100 * (last / prev - 1) - change) <= 0.08)
                    addQuote(pair, q.optLong("f124") * 1000L, change, stamp, now);
            }
            // Previously fetched public sector samples can corroborate the same pair if the batch failed.
            for (int j = 0; !pair.has("quoteAsOf") && others != null && j < others.length(); j++) {
                JSONObject q = others.optJSONObject(j);
                if (q != null && pair.getString("id").equals(q.optString("code")) && pair.getString("name").equals(q.optString("name")))
                    addQuote(pair, TradeTiming.timestamp(q.optString("quoteAsOf")), q.optDouble("changePct"), stamp, now);
            }
            if (pair.has("changePct")) monthly.put("sectorChangePct", pct).put("sectorQuoteAsOf", sector.getString("asOf"));
        }
    }

    private static void addQuote(JSONObject pair, long at, double change, long baseStamp, long now) throws JSONException {
        if (Math.abs(change) <= 1000 && PhoneMarket.comparableSnapshot(at, now, 180000) && Math.abs(at - baseStamp) < 180000)
            pair.put("changePct", change).put("quoteAsOf", PhoneMarket.iso(at));
    }

    static void comparePeers(JSONObject data, String quotes, JSONObject stock, long now) throws JSONException {
        if (!"ready".equals(data.optString("state")) || !stock.optString("code").equals(data.optString("stockCode"))) return;
        String asOf = stock.optString("asOf");
        long stamp = TradeTiming.timestamp(asOf);
        if (!PhoneMarket.comparableSnapshot(stamp, now, 180000)) return;
        JSONArray peers = data.optJSONArray("peers");
        double own = stock.optDouble("changePct");
        JSONObject comparator = null;
        double widestGap = 0;
        for (int i = 0; peers != null && i < peers.length(); i++) {
            JSONObject row = peers.getJSONObject(i), q;
            if (!(row.optDouble("r") > 0)) continue;
            try { q = PhoneMarket.quote(quotes, PhoneMarket.symbol(row.getString("id")), now); }
            catch (IOException invalid) { continue; }
            if (q == null || !q.optBoolean("usableForReview") || !q.optString("name").equals(row.optString("name"))) continue;
            long at = TradeTiming.timestamp(q.optString("asOf"));
            if (!PhoneMarket.comparableSnapshot(at, now, 180000) || Math.abs(stamp - at) >= 180000) continue;
            double pct = q.getDouble("changePct");
            row.put("changePct", pct).put("quoteAsOf", q.getString("asOf"));
            if (own <= 0 && pct >= 1 && pct - own > widestGap) {
                comparator = row;
                widestGap = pct - own;
            }
        }
        if (comparator != null) {
            data.put("observationPeer", comparator.getString("id"));
            data.put("observation", String.format(Locale.ROOT, "%s %s %+.2f%%，历史正联动同行%s在%s上涨 %.2f%%，个股此刻未跟涨。",
                    asOf.substring(0,16).replace('T',' '), stock.optString("name"), own, comparator.getString("name"),
                    comparator.getString("quoteAsOf").substring(11,16), comparator.getDouble("changePct")));
        }
    }
}
