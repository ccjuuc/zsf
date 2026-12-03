package cn.jiaoyijiancha.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import javax.net.ssl.HttpsURLConnection;
import javax.xml.parsers.DocumentBuilderFactory;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Headlines and release times from the official statistics release feed and CSRC newsroom. */
final class DomesticEvents {
    private static final String NBS = "https://www.stats.gov.cn/sj/zxfb/rss.xml";
    private static final String CSRC_CHANNEL = "a1a078ee0bc54721ab6b148884c784a8";
    private static final String CSRC = "https://www.csrc.gov.cn/searchList/" + CSRC_CHANNEL
            + "?_isAgg=true&_isJson=true&_pageSize=10&_template=index&page=1";
    private static final long WINDOW = 14L * 86400000;

    private DomesticEvents() {}

    static JSONArray recent(long now) {
        long deadline = System.nanoTime() + 4_000_000_000L;
        List<JSONObject> stats = fromStatistics(read(true, deadline), now);
        List<JSONObject> regulator = fromRegulator(read(false, deadline), now);
        return combine(stats, regulator);
    }

    static JSONArray combine(List<JSONObject> stats, List<JSONObject> regulator) {
        List<JSONObject> selected = new ArrayList<>();
        if (!stats.isEmpty()) selected.add(stats.get(0));
        if (!regulator.isEmpty()) selected.add(regulator.get(0));
        List<JSONObject> others = new ArrayList<>();
        if (stats.size() > 1) others.addAll(stats.subList(1, stats.size()));
        if (regulator.size() > 1) others.addAll(regulator.subList(1, regulator.size()));
        sort(others);
        for (JSONObject event : others) {
            if (selected.size() >= 3) break;
            selected.add(event);
        }
        // The caller may cap domestic releases at two: keep the newest release from
        // each agency in the first two places before offering any second release.
        if (stats.size() > 0 && regulator.size() > 0) sort(selected.subList(0, 2));
        return new JSONArray(selected);
    }

    private static void sort(List<JSONObject> events) {
        java.util.Collections.sort(events, (a, b) -> b.optString("publishedAt").compareTo(a.optString("publishedAt")));
    }

    static List<JSONObject> fromStatistics(String xml, long now) {
        List<JSONObject> events = new ArrayList<>();
        // The full RSS includes years of article bodies. Read only complete items in
        // the leading 64 KiB, discarding the incomplete final item of the HTTP range.
        int start = xml.indexOf("<item>"), end = xml.lastIndexOf("</item>");
        if (start < 0 || end < start || xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) return events;
        String items = "<items>" + xml.substring(start, end + 7) + "</items>";
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setExpandEntityReferences(false);
            NodeList rows = factory.newDocumentBuilder().parse(new ByteArrayInputStream(items.getBytes(StandardCharsets.UTF_8)))
                    .getDocumentElement().getElementsByTagName("item");
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < rows.getLength(); i++) {
                Element row = (Element) rows.item(i);
                String url = field(row, "link"), title = field(row, "title");
                if (!url.matches("https://www\\.stats\\.gov\\.cn/sj/zxfb/[0-9]{6}/t[0-9]{8}_[0-9]+\\.html")) continue;
                add(events, seen, now, "国家统计局", title, field(row, "pubDate"), url);
            }
        } catch (Exception malformed) {
            events.clear();
        }
        sort(events);
        return events;
    }

    private static String field(Element row, String key) {
        NodeList fields = row.getElementsByTagName(key);
        return fields.getLength() == 1 ? fields.item(0).getTextContent().trim() : "";
    }

    static List<JSONObject> fromRegulator(String text, long now) {
        List<JSONObject> events = new ArrayList<>();
        try {
            JSONObject data = new JSONObject(text).getJSONObject("data");
            if (!CSRC_CHANNEL.equals(data.optString("channelId"))) return events;
            JSONArray rows = data.getJSONArray("results");
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String title = row.optString("title").trim(), url = row.optString("url");
                if (url.startsWith("//")) url = "https:" + url;
                if (!url.matches("https://www\\.csrc\\.gov\\.cn/csrc/c[0-9]+/c[0-9]+/content\\.shtml")) continue;
                if (title.matches(".*(?:会见|举行会谈|致辞|走访调研|统计督察|国际顾问委员会|任免|招聘).*")
                        || (title.endsWith("答记者问") && !title.contains("就"))) continue;
                // The newsroom's own listing renders publishedTimeStr as the local release time.
                add(events, seen, now, "中国证监会", title, row.optString("publishedTimeStr"), url);
            }
        } catch (JSONException malformed) {
            events.clear();
        }
        sort(events);
        return events;
    }

    private static void add(List<JSONObject> events, Set<String> seen, long now, String source,
                            String title, String stamp, String url) throws JSONException {
        if (title.length() < 6 || title.length() > 180 || title.matches(".*[<>\\p{Cntrl}].*")
                || !stamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")) return;
        SimpleDateFormat local = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        local.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        local.setLenient(false);
        try {
            Date date = local.parse(stamp);
            long when = date.getTime();
            if (when > now || now - when > WINDOW || !seen.add(url)) return;
            SimpleDateFormat utc = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            utc.setTimeZone(TimeZone.getTimeZone("UTC"));
            events.add(new JSONObject().put("kind", "国内政策/宏观").put("source", source)
                    .put("title", title).put("date", stamp.substring(0, 10)).put("publishedAt", utc.format(date)).put("url", url));
        } catch (ParseException badDate) {
            // Invalid release dates cannot be placed in the requested time window.
        }
    }

    private static String read(boolean stats, long deadline) {
        HttpsURLConnection conn = null;
        try {
            int remain = (int) ((deadline - System.nanoTime()) / 1_000_000L);
            if (remain < 100 || Thread.currentThread().isInterrupted()) return "";
            conn = (HttpsURLConnection) new URL(stats ? NBS : CSRC).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(Math.min(1000, remain));
            conn.setReadTimeout(Math.min(1250, remain));
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Accept", stats ? "application/xml, text/xml" : "application/json");
            int cap = stats ? 65536 : 196608;
            if (stats) conn.setRequestProperty("Range", "bytes=0-65535");
            int status = conn.getResponseCode();
            if (status != 200 && !(stats && status == 206)) return "";
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream data = new ByteArrayOutputStream()) {
                byte[] block = new byte[4096];
                while (data.size() < cap) {
                    if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted()) return "";
                    int n = in.read(block, 0, Math.min(block.length, cap - data.size()));
                    if (n == -1) break;
                    data.write(block, 0, n);
                }
                return new String(data.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (IOException unavailable) {
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
