package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;

public final class PeerHistoryChecks {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static JSONObject response(String symbol, String field, JSONArray rows) throws Exception {
        return new JSONObject().put("code", 0).put("data", new JSONObject().put(symbol, new JSONObject().put(field, rows)));
    }

    public static void main(String[] args) throws Exception {
        String target = "600000", peer = "600036", absent = "000001", index = "sh000001";
        String targetSymbol = PhoneMarket.symbol(target), peerSymbol = PhoneMarket.symbol(peer);
        Calendar clock = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        clock.clear();
        clock.set(2026, Calendar.JUNE, 22, 13, 0);
        JSONArray dates = new JSONArray(), stock = new JSONArray(), other = new JSONArray();
        for (int n = 0; n < 62; ) {
            if (clock.get(Calendar.DAY_OF_WEEK) != Calendar.SATURDAY && clock.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY) {
                String day = PhoneMarket.iso(clock.getTimeInMillis()).substring(0, 10);
                double equity = n >= 30 ? 80 : 100;
                if (n == 61) equity = 150; // Incomplete today, must be ignored.
                dates.put(new JSONArray().put(day).put(1).put(1).put(1).put(1).put(100));
                stock.put(new JSONArray().put(day).put(equity).put(equity).put(equity).put(equity).put(1000));
                double otherPrice = 100 - n * 0.1;
                other.put(new JSONArray().put(day).put(otherPrice).put(otherPrice).put(otherPrice).put(otherPrice).put(1000));
                n++;
            }
            if (n < 62) clock.add(Calendar.DATE, 1);
        }
        long now = clock.getTimeInMillis();
        Map<String, JSONObject> raw = new HashMap<>();
        raw.put(index, response(index, "day", dates));
        raw.put(targetSymbol, response(targetSymbol, "qfqday", stock));
        raw.put(peerSymbol, response(peerSymbol, "qfqday", other));
        JSONObject result = PeerHistory.measure(target, Arrays.asList(peer, absent, peer, target), raw, now);
        check(result.getBoolean("available") && result.getInt("sessions") == 60, "aligned periods");
        check(result.getInt("requestedPeerCount") == 2 && result.getInt("excludedCount") == 1, "missing/dedup peers");
        check(result.getString("to").equals(dates.getJSONArray(60).getString(0)), "ignore intraday bar");
        JSONArray rows = result.getJSONArray("rows");
        check(rows.getJSONObject(0).getDouble("returnPct") == -20 && rows.getJSONObject(0).getDouble("maxDrawdownPct") == 20, "target downside");
        check(Math.abs(rows.getJSONObject(0).getDouble("annualizedVolatilityPct") - 40.99) < 0.02, "annualized sample standard deviation");
        check(rows.getJSONObject(1).getDouble("returnPct") == -6 && result.getJSONArray("steadierCodes").getString(0).equals(peer), "steadier can still lose money");
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, now + 7L * 86400000).getBoolean("available"),
                "a shared feed which stopped last week is not the latest 60 sessions");
        for (JSONArray bars : Arrays.asList(dates, stock, other)) bars.getJSONArray(0).put(0, "2026-06-18");
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, now).getBoolean("available"),
                "shared gap across all three histories cannot silently lengthen the window");
        for (JSONArray bars : Arrays.asList(dates, stock, other)) bars.getJSONArray(0).put(0, "2026-06-22");
        JSONArray marginal = new JSONArray(other.toString());
        for (int i = 0; i <= 60; i++) marginal.getJSONArray(i).put(2, 100 - i * (20.001 / 60));
        raw.put(peerSymbol, response(peerSymbol, "qfqday", marginal));
        result = PeerHistory.measure(target, Arrays.asList(peer), raw, now);
        check(result.getJSONArray("rows").getJSONObject(1).getDouble("maxDrawdownPct") == 20
                && result.getJSONArray("steadierCodes").length() == 0, "rounded tie hides a worse actual drawdown");
        raw.put(peerSymbol, response(peerSymbol, "qfqday", other));
        clock.set(Calendar.HOUR_OF_DAY, 15);
        clock.set(Calendar.MINUTE, 10);
        long after = clock.getTimeInMillis();
        String today = dates.getJSONArray(61).getString(0).replace("-", "");
        for (String symbol : Arrays.asList(index, targetSymbol, peerSymbol)) {
            JSONArray bars = symbol.equals(index) ? dates : symbol.equals(peerSymbol) ? other : stock;
            JSONArray qt = new JSONArray().put(3, bars.getJSONArray(61).getDouble(2)).put(30, today + "150001");
            raw.get(symbol).getJSONObject("data").getJSONObject(symbol).put("qt", new JSONObject().put(symbol, qt));
        }
        check(PeerHistory.measure(target, Arrays.asList(peer), raw, after).getString("to").equals(dates.getJSONArray(61).getString(0)),
                "verified closing price available after 15:00");
        JSONArray finalQuote = raw.get(peerSymbol).getJSONObject("data").getJSONObject(peerSymbol).getJSONObject("qt").getJSONArray(peerSymbol);
        finalQuote.put(3, 5);
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, after).getBoolean("available"),
                "a timestamp alone cannot certify a partial daily candle");
        finalQuote.put(3, other.getJSONArray(61).getDouble(2)).put(30, today + "153001");
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, after).getBoolean("available"), "future closing quote");
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, now + 20L * 86400000).getBoolean("available"), "stale index");
        raw.put(peerSymbol, response(peerSymbol, "day", other));
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, now).getBoolean("available"), "no unadjusted fallback");
        raw.put(peerSymbol, response(peerSymbol, "qfqday", other));
        other.getJSONArray(15).put(5, 0);
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, now).getBoolean("available"), "suspension");
        other.getJSONArray(15).put(5, 1000);
        other.getJSONArray(15).put(0, other.getJSONArray(14).getString(0));
        check(!PeerHistory.measure(target, Arrays.asList(peer), raw, now).getBoolean("available"), "duplicate trading day");
        System.out.println("Peer history comparison checks passed.");
    }
}
