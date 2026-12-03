package cn.jiaoyijiancha.app;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

public final class DomesticEventsChecks {
    private static final long NOW = 1795158934000L;
    private static final String URL = "https://www.stats.gov.cn/sj/zxfb/202611/t20261120_1960001.html";
    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }

    private static String item(String title, String date, String url) {
        return "<item><title><![CDATA[" + title + "]]></title><link>" + url
                + "</link><pubDate>" + date + "</pubDate></item>";
    }

    public static void main(String[] args) throws Exception {
        String stamp = "2026-11-20 15:14:34";
        String valid = item("10月份全国固定资产投资基本情况", stamp, URL);
        List<JSONObject> stats = DomesticEvents.fromStatistics("<rss><channel>" + valid + valid
                + item("未来的统计数据发布", "2026-11-20 15:16:00", URL.replace("0001", "0002"))
                + item("上个月的统计数据发布", "2026-10-15 10:00:00", URL.replace("0001", "0003"))
                + item("无效日期的统计发布", "2026-11-31 10:00:00", URL.replace("0001", "0004"))
                + item("来源域名不匹配", stamp, URL.replace("stats.gov.cn", "stats.gov.cn.example.com"))
                + "<item><title>incomplete", NOW);
        check(stats.size() == 1 && stats.get(0).getString("publishedAt").equals("2026-11-20T07:14:34Z"),
                "date window, UTC publication time, deduplication and host verification");
        check(DomesticEvents.fromStatistics("<!DOCTYPE rss SYSTEM 'https://example.com'>" + valid, NOW).isEmpty(),
                "external XML declarations not accepted");
        JSONObject release = new JSONObject().put("title", "证券监管部门依法处罚典型案例")
                .put("publishedTimeStr", stamp).put("publishedTime", NOW - 60000)
                .put("url", "//www.csrc.gov.cn/csrc/c100028/c7671953/content.shtml");
        JSONArray rows = new JSONArray().put(release)
                .put(new JSONObject(release.toString()).put("title", "中国证监会新闻发言人答记者问"))
                .put(new JSONObject(release.toString()).put("url", "//www.csrc.gov.cn.evil.com/csrc/c1/c2/content.shtml"))
                .put(new JSONObject(release.toString()).put("publishedTimeStr", "2026-11-26 15:00:00"));
        JSONObject response = new JSONObject().put("data", new JSONObject().put("results", rows)
                .put("channelId", "a1a078ee0bc54721ab6b148884c784a8"));
        List<JSONObject> regulator = DomesticEvents.fromRegulator(response.toString(), NOW);
        check(regulator.size() == 1 && regulator.get(0).getString("url").startsWith("https://www.csrc.gov.cn/"),
                "restrict newsroom, bound local release time, normalize original protocol");
        List<JSONObject> multiple = DomesticEvents.fromStatistics(valid + valid.replace("0001", "0002")
                + valid.replace("0001", "0003"), NOW);
        JSONArray joined = DomesticEvents.combine(multiple, regulator);
        check(joined.length() == 3 && !joined.getJSONObject(0).getString("source").equals(joined.getJSONObject(1).getString("source")),
                "retain both official sources within a limited display");
        if (args.length > 0 && "--live".equals(args[0])) {
            long before = System.currentTimeMillis();
            JSONArray captured = DomesticEvents.recent(before);
            System.out.println(captured.toString());
            System.out.println("Elapsed ms " + (System.currentTimeMillis() - before));
            check(captured.length() > 0, "no live domestic releases available");
        }
        System.out.println("Domestic release window, links, timestamps and source allocation checks passed.");
    }
}
