package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

public final class MonthlyLinkageDownloadChecks {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }

    private static long utc(String value) throws Exception {
        SimpleDateFormat date = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        date.setTimeZone(TimeZone.getTimeZone("UTC"));
        return date.parse(value).getTime();
    }

    public static void main(String[] args) throws Exception {
        long november = utc("2026-11-30 15:59:59"), december = november + 1000;
        require("2026-11".equals(MonthlyLinkageStore.month(november)));
        require("2026-12".equals(MonthlyLinkageStore.month(december)));
        require(MonthlyLinkageDownload.firstOfMonth(december + 50000).getTimeInMillis() == december);
        MonthlyLinkageDownload.Source offline = url -> { throw new IOException("offline"); };
        JSONObject shortIndex = new JSONObject().put("2026-11-27", .23).put("2026-12-01", .45);
        JSONObject partial = new JSONObject().put("cutoff", "2026-11-30").put("market", shortIndex);
        try { MonthlyLinkageDownload.checkMonthEnd(partial, offline); throw new AssertionError("Missing Nov 30 passed"); }
        catch (IOException expected) { }
        shortIndex.put("2026-11-30", .1);
        MonthlyLinkageDownload.checkMonthEnd(partial, offline);
        MonthlyLinkageDownload.checkMonthEnd(new JSONObject().put("cutoff", "2025-01-31")
                .put("market", new JSONObject().put("2025-01-27", -1.2)), offline);
        require(!MonthlyLinkageMath.monthEndConfirmed("2025-01-31", "2025-01-24", null));
        require(!MonthlyLinkageMath.monthEndConfirmed("2025-01-31", "2025-01-31", null));
        JSONObject future = new JSONObject().put("cutoff", "2030-01-31")
                .put("market", new JSONObject().put("2030-01-29", .1).put("2030-02-01", .2));
        try { MonthlyLinkageDownload.checkMonthEnd(future, offline); throw new AssertionError("Unknown closures passed"); }
        catch (IOException expected) { }
        String captured = "{data:[{jyrq:'2030-01-29',jybz:'1'},{jyrq:'2030-01-30',jybz:0},{jyrq:'2030-01-31',jybz:0}]}";
        for (String calendar : new String[]{captured.replace("'2030-01-30',jybz:0", "'2030-01-30',jybz:1"),
                captured.replace(",{jyrq:'2030-01-31',jybz:0}", "")}) {
            try { MonthlyLinkageDownload.checkMonthEnd(future, url -> calendar); throw new AssertionError("Missing open date passed"); }
            catch (IOException expected) { }
        }
        MonthlyLinkageDownload.checkMonthEnd(future, url -> captured);
        require(MonthlyLinkageMath.monthEndConfirmed("2030-01-31", "2030-01-29", future.getJSONObject("exchangeDays")));

        JSONObject row = new JSONObject().put("BOARD_TYPE", "行业").put("BOARD_LEVEL", "3").put("SECURITY_CODE", "600008")
                .put("SECUCODE", "600008.SH").put("BOARD_NAME", "水务").put("NEW_BOARD_CODE", "BK1234")
                .put("SECURITY_NAME_ABBR", "首创环保");
        require("600008".equals(MonthlyLinkageDownload.validMember(row).getString("code")));
        require(MonthlyLinkageDownload.validMember(row.put("SECUCODE", "600008.SZ")) == null);
        require(MonthlyLinkageDownload.validMember(row.put("SECUCODE", "600008.SH").put("BOARD_LEVEL", "1")) == null);

        final List<String> requested = new ArrayList<>();
        JSONArray members = new JSONArray().put(new JSONObject().put("code", "600008")).put(new JSONObject().put("code", "001381"));
        MonthlyLinkageDownload.Source source = url -> {
            requested.add(url);
            if (url.contains("cn_600008,cn_001381")) {
                return "[{\"code\":\"cn_600008\",\"status\":0,\"hq\":[[\"2026-10-30\",10,11,1,\"10.00%\",10,11,300]]}]";
            }
            if (url.contains("code=cn_001381&")) return "{}";
            throw new IOException("unexpected symbol");
        };
        JSONObject contents = MonthlyLinkageDownload.batch(source, members, 0, Collections.singletonList("2026-10-30"), "2026-07-01", "2026-10-31");
        require(requested.size() == 2);
        require(contents.getJSONArray("600008").getDouble(0) == 10 && contents.getJSONArray("001381").isNull(0));
        try {
            MonthlyLinkageDownload.batch(url -> { throw new IOException("offline"); }, members, 0,
                    Collections.singletonList("2026-10-30"), "2026-07-01", "2026-10-31");
            throw new AssertionError("An offline batch cannot count as a completed batch");
        } catch (IOException expected) { }
        require(!MonthlyLinkageStore.usable(new JSONObject().put("month", "2026-12"), "2026-11"));
        JSONObject old = new JSONObject().put("month", "2026-11");
        JSONObject upgraded = new JSONObject().put("month", "2026-11").put("metricVersion", MonthlyLinkageMath.METRIC_VERSION);
        JSONObject next = new JSONObject().put("month", "2026-12");
        require(MonthlyLinkageStore.preferSeed(upgraded, old));
        require(MonthlyLinkageStore.preferSeed(upgraded, null));
        require(!MonthlyLinkageStore.preferSeed(null, old));
        require(!MonthlyLinkageStore.preferSeed(old, upgraded));
        require(!MonthlyLinkageStore.preferSeed(upgraded, next)); // A later usable disk vintage stays available during a network retry.
        require(!MonthlyLinkageStore.currentMetrics(old, "2026-11") && !MonthlyLinkageStore.currentMetrics(upgraded, "2026-12"));
        require(MonthlyLinkageStore.currentMetrics(upgraded, "2026-11"));
        System.out.println("MonthlyLinkageDownloadChecks passed");
    }
}
