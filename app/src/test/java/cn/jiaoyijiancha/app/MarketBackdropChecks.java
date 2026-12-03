package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public final class MarketBackdropChecks {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static String daily(String symbol, String stamp, double last) throws Exception {
        JSONArray days = new JSONArray();
        for (int i = 0; i < 3; i++) days.put(new JSONArray().put("2026-11-" + (23 + i)).put(100).put(100 + i));
        JSONArray quote = new JSONArray();
        quote.put(3, last).put(30, stamp);
        JSONObject series = new JSONObject().put("day", days).put("qt", new JSONObject().put(symbol, quote));
        return new JSONObject().put("code", 0).put("data", new JSONObject().put(symbol, series)).toString();
    }

    private static JSONObject notice(String code, String id, String stamp) throws Exception {
        return new JSONObject().put("codes", new JSONArray().put(new JSONObject().put("stock_code", code)))
                .put("art_code", id).put("display_time", stamp).put("notice_date", "2026-11-24 00:00:00")
                .put("title", "测试公司公告");
    }

    private static String release(String url, String date) {
        return "<item><title>Policy &amp; minutes</title><link>" + url + "</link><pubDate>" + date + "</pubDate></item>";
    }

    public static void main(String[] args) throws Exception {
        long now = Instant.parse("2026-11-25T07:00:00Z").toEpochMilli();
        Map<String, String> raw = new HashMap<>();
        raw.put("hkHSI", daily("hkHSI", "2026/11/25 14:58:00", 102));
        String id = "AN202611241234567890";
        JSONArray news = new JSONArray().put(notice("600000", id, "2026-11-24 18:20:30:000"))
                .put(notice("600000", id, "2026-11-24 18:20:30:000"))
                .put(notice("000001", "AN202611241234567899", "2026-11-24 18:20:30:000"))
                .put(notice("600000", "AN202611241234567898", "2026-11-25 18:20:30:000"))
                .put(notice("600000", "AN202611241234567897", "2026-10-01 18:20:30:000"));
        raw.put("filings", new JSONObject().put("data", new JSONObject().put("list", news)).toString());
        String safe = "https://www.federalreserve.gov/newsevents/pressreleases/monetary20261124a.htm";
        String rss = "<rss><channel>" + release(safe, "Tue, 24 Nov 2026 19:00:00 GMT")
                + release("https://example.test/notice", "Tue, 24 Nov 2026 19:00:00 GMT")
                + release(safe.replace("24a", "27a"), "Fri, 27 Nov 2026 19:00:00 GMT") + "</channel></rss>";
        raw.put("fed", rss);
        JSONObject out = MarketBackdrop.assemble("600000", now, raw);
        JSONObject index = out.getJSONArray("indices").getJSONObject(0);
        check(index.getString("asOf").equals("2026-11-24") && index.getDouble("changePct") == 1.0, "intraday bar never treated as close");
        JSONArray events = out.getJSONArray("events");
        check(events.length() == 2 && events.getJSONObject(0).getString("url").equals(safe), "matching recent events only, sorted");
        check(events.getJSONObject(0).getString("title").equals("Policy & minutes"), "escaped XML title");
        check(events.getJSONObject(1).getString("publishedAt").equals("2026-11-24T10:20:30Z"), "filings use publication clock, not nominal date");
        long later = Instant.parse("2026-11-25T22:00:00Z").toEpochMilli();
        raw.put("us.INX", daily("us.INX", "2026-11-25 16:05:00", 102));
        out = MarketBackdrop.assemble("600000", later, raw);
        check(out.getJSONArray("indices").getJSONObject(0).getString("asOf").equals("2026-11-24"), "cached partial HK is never promoted after close");
        check(out.getJSONArray("indices").getJSONObject(1).getString("asOf").equals("2026-11-25"), "US final time interpreted in New York");
        raw.put("us.INX", daily("us.INX", "2026-11-25 20:05:00", 102));
        check(MarketBackdrop.assemble("600000", later, raw).getJSONArray("indices").getJSONObject(1)
                .getString("asOf").equals("2026-11-24"), "future vendor timestamp cannot finalize a bar");
        raw.put("fed", "<!DOCTYPE rss>" + rss);
        out = MarketBackdrop.assemble("600000", later + 25 * 86400000L, raw);
        check(out.getJSONArray("indices").length() == 0 && out.getJSONArray("events").length() == 0 &&
                out.getString("coverage").contains("美联储货币政策发布来源不可用"), "stale prices, event cutoffs, disallowed XML");
        if (args.length > 0 && "--live".equals(args[0])) {
            JSONObject live = MarketBackdrop.lookup("600000", System.currentTimeMillis());
            System.out.println(live.toString());
        }
        System.out.println("Market backdrop checks passed.");
    }
}
