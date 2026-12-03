package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

final class IntradayVolumeChecks {
    private static final String[] DAYS = {
            "2026-11-19", "2026-11-20", "2026-11-23", "2026-11-24", "2026-11-25"
    };
    private static final String TODAY = DAYS[4];
    private static final String SECID = "0.002736";
    private static final String NAME = "国信证券";
    private static final int OPEN = 9 * 60 + 30;
    private static final int CUT = OPEN + 15;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void near(JSONObject result, String field, double expected) throws Exception {
        double actual = result.getDouble(field);
        check(Math.abs(actual - expected) < 0.001,
                field + " expected " + expected + ", got " + actual);
    }

    private static String row(String day, int minute, double price, int volume) {
        return String.format(Locale.ROOT, "%s %02d:%02d,%.2f,%d",
                day, minute / 60, minute % 60, price, volume);
    }

    private static JSONArray history(int days) {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < days; i++) {
            int volume = 10 * (i + 1);
            for (int minute = OPEN; minute <= 11 * 60 + 30; minute++)
                rows.put(row(DAYS[i], minute, 10, volume));
            for (int minute = 13 * 60 + 1; minute <= 15 * 60; minute++)
                rows.put(row(DAYS[i], minute, 10, volume));
        }
        return rows;
    }

    private static void morning(JSONArray rows, boolean unchanged) {
        for (int minute = OPEN; minute <= CUT; minute++) {
            int volume = 25;
            if (!unchanged) {
                if (minute == OPEN) volume = 200;
                else if (minute <= CUT - 5) volume = 20;
                else volume = 80;
            }
            double price = unchanged ? 10 : 10 + (minute - OPEN) * 0.02;
            rows.put(row(TODAY, minute, price, volume));
        }
    }

    private static JSONObject response(JSONArray rows) throws Exception {
        JSONObject data = new JSONObject().put("code", "002736").put("market", 0)
                .put("name", NAME).put("trends", rows);
        return new JSONObject().put("rc", 0).put("data", data);
    }

    private static JSONObject measure(JSONArray rows, int end) throws Exception {
        return IntradayVolume.measure(response(rows), SECID, NAME, TODAY, end);
    }

    private static void unavailable(JSONObject result, String caseName) throws Exception {
        check(!result.getBoolean("available"), caseName + " should be unavailable");
        check(!result.has("slotVolumeRatio") && !result.has("cumulativeVolumeRatio"),
                caseName + " should omit unverified ratios");
        check(!result.optString("reason").trim().isEmpty(), caseName + " should give a reason");
    }

    public static void main(String[] args) throws Exception {
        JSONArray rows = history(4);
        morning(rows, false);
        // Data obtained after the proposed order must have no effect on the result.
        rows.put(row(TODAY, CUT + 1, 4, 99999));
        JSONObject result = measure(rows, CUT);
        check(result.getBoolean("available"), "four complete historical windows");
        check(result.getInt("referenceSessions") == 4 && result.getJSONArray("referenceDates").length() == 4,
                "record the historical dates used in the denominator");
        near(result, "slotVolumeRatio", 3.2);       // 400 / (5 x mean(10,20,30,40))
        near(result, "cumulativeVolumeRatio", 2);   // 800 / (16 x 25), includes 09:30
        near(result, "earlierSlotRatio", 0.8);
        near(result, "windowPriceChangePct", 100 * (10.30 / 10.02 - 1));
        check("上涨".equals(result.getString("priceTrend")) && "增强".equals(result.getString("volumeTrend"))
                && result.getDouble("vwap") > 10 && "分时均线上方".equals(result.getString("vwapPosition")),
                "rising prices with strengthening relative volume and VWAP tracking");

        JSONArray flat = history(4);
        morning(flat, true);
        JSONObject neutral = measure(flat, CUT);
        near(neutral, "slotVolumeRatio", 1);
        near(neutral, "cumulativeVolumeRatio", 1);
        check("持平".equals(neutral.getString("priceTrend")) && "持平".equals(neutral.getString("volumeTrend")),
                "unchanged prices and relative volume");

        JSONArray declining = history(4);
        for (int minute = OPEN; minute <= CUT; minute++)
            declining.put(row(TODAY, minute, 10 - (minute - OPEN) * 0.02, minute <= CUT - 5 ? 50 : 10));
        JSONObject fading = measure(declining, CUT);
        check("下跌".equals(fading.getString("priceTrend")) && "减弱".equals(fading.getString("volumeTrend")),
                "falling prices with weakening relative volume");

        JSONArray seasonal = new JSONArray();
        for (String day : DAYS) {
            for (int minute = OPEN; minute <= CUT; minute++) {
                int volume = 100;
                if (minute > CUT - 5) volume = TODAY.equals(day) ? 50 : 10;
                seasonal.put(row(day, minute, 10, volume));
            }
        }
        JSONObject normalized = measure(seasonal, CUT);
        near(normalized, "earlierSlotRatio", 1);
        near(normalized, "slotVolumeRatio", 5);
        check("增强".equals(normalized.getString("volumeTrend")),
                "raw volume halved while volume relative to the same minutes increased");

        JSONArray afternoon = history(4);
        for (int minute = OPEN; minute <= 11 * 60 + 30; minute++)
            afternoon.put(row(TODAY, minute, 8, 25));
        for (int minute = 13 * 60 + 1; minute <= 13 * 60 + 15; minute++)
            afternoon.put(row(TODAY, minute, 10, 25));
        JSONObject reopened = measure(afternoon, 13 * 60 + 5);
        check(reopened.getBoolean("available") && !reopened.has("priceTrend") && !reopened.has("volumeTrend"),
                "morning close cannot anchor a 15-minute move after reopening");
        JSONObject settled = measure(afternoon, 13 * 60 + 15);
        check("持平".equals(settled.getString("priceTrend")),
                "first complete afternoon window has flat prices");
        near(settled, "slotVolumeRatio", 1);
        near(settled, "cumulativeVolumeRatio", 1);

        unavailable(IntradayVolume.measure(response(flat), "1.002736", NAME, TODAY, CUT),
                "wrong exchange for the same numeric code");
        unavailable(IntradayVolume.measure(response(flat), "0.000001", NAME, TODAY, CUT),
                "unrelated code");

        JSONArray insufficient = history(2);
        morning(insufficient, true);
        unavailable(measure(insufficient, CUT), "two historical windows");

        JSONArray coverage = new JSONArray();
        for (int i = 0; i < flat.length(); i++) {
            String current = flat.getString(i);
            if (!current.startsWith(DAYS[0] + " 09:35,")) coverage.put(current);
        }
        JSONObject usable = measure(coverage, CUT);
        check(usable.getInt("referenceSessions") == 3, "skip an incomplete day and keep three complete days");
        near(usable, "slotVolumeRatio", 25.0 / 30);
        near(usable, "cumulativeVolumeRatio", 25.0 / 30);

        JSONArray bad = history(4);
        morning(bad, true);
        bad.put(bad.length() - 1, TODAY + " 09:45,10.00,not-a-number");
        unavailable(measure(bad, CUT), "malformed current endpoint");

        JSONArray duplicate = history(4);
        morning(duplicate, true);
        duplicate.put(row(TODAY, CUT, 14, 10000));
        unavailable(measure(duplicate, CUT), "conflicting duplicate current endpoint");

        System.out.println("Intraday minute volume checks passed.");
    }
}
