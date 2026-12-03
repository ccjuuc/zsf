package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

final class TencentMinutesChecks {
    private static final String SYMBOL = "sz002736", SECID = "0.002736", NAME = "国信证券";
    private static final String DATE = "2026-11-25";
    private static final int END = 13 * 60 + 5;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static String tick(int minute, int volume) {
        return String.format(Locale.ROOT, "%02d%02d 8.86 %d 500", minute / 60, minute % 60, volume);
    }

    private static JSONObject feed() throws Exception {
        JSONArray days = new JSONArray();
        for (String day : new String[]{"20261125", "20261124", "20261123", "20261120", "20261119"}) {
            boolean today = day.equals("20261125");
            JSONArray rows = new JSONArray();
            int total = 0;
            for (int minute = 570; minute <= 690; minute++) {
                total += 10;
                rows.put(tick(minute, total));
            }
            rows.put(tick(780, total));
            for (int minute = 781; minute <= END; minute++) {
                total += today ? 30 : 10;
                rows.put(tick(minute, total));
            }
            rows.put(tick(905, total + 95000));
            days.put(new JSONObject().put("date", day).put("data", rows));
        }
        JSONArray quote = new JSONArray().put("51").put(NAME).put("002736");
        JSONObject series = new JSONObject().put("data", days).put("qt", new JSONObject().put(SYMBOL, quote));
        return new JSONObject().put("code", 0).put("data", new JSONObject().put(SYMBOL, series));
    }

    private static JSONObject measure(JSONObject response) throws Exception {
        return TencentMinutes.fromResponse(response, SYMBOL, SECID, NAME, DATE, END);
    }

    public static void main(String[] args) throws Exception {
        JSONObject response = feed();
        JSONObject measured = measure(response);
        check(measured.getBoolean("available") && measured.getInt("referenceSessions") == 4, "four archived sessions");
        check(measured.getDouble("slotVolume") == 150 && measured.getDouble("cumulativeVolume") == 1360,
                "daily cumulative resets, 13:00 repeat and after-hours exclusion");
        check(measured.getDouble("slotVolumeRatio") == 3 && measured.getString("source").contains("腾讯"),
                "same-minute relative volume and provider");
        JSONObject series = response.getJSONObject("data").getJSONObject(SYMBOL);
        JSONArray current = series.getJSONArray("data").getJSONObject(0).getJSONArray("data");
        current.put(121, tick(780, 2000));
        check(!measure(response).getBoolean("available"), "a reopening counter cannot exceed the next trade minute");
        current.put(121, tick(780, 1220));
        check(measure(response).getDouble("slotVolume") == 150, "opening trades counted in first afternoon interval");
        current.put(123, tick(782, 100));
        check(!measure(response).getBoolean("available"), "cumulative volume cannot fall mid-session");
        response = feed();
        response.getJSONObject("data").getJSONObject(SYMBOL).getJSONObject("qt").getJSONArray(SYMBOL).put(2, "000001");
        check(!measure(response).getBoolean("available"), "nested quote must identify the requested instrument");
        response = feed();
        response.getJSONObject("data").getJSONObject(SYMBOL).getJSONArray("data").getJSONObject(0).put("date", "20261131");
        check(!measure(response).getBoolean("available"), "invalid exchange date");
        check(!TencentMinutes.fromResponse(feed(), SYMBOL, "1.002736", NAME, DATE, END).getBoolean("available"),
                "requested exchange must match symbol");
        System.out.println("Tencent cumulative minute checks passed.");
    }
}
