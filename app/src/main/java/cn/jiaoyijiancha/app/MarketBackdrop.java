package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/** Recent, dated public evidence only. No credentials, screenshot or account data enter these requests. */
final class MarketBackdrop {
    private static final long DAY = 86400000L;
    private static final TimeZone CN = TimeZone.getTimeZone("Asia/Shanghai");
    private static final TimeZone HK = TimeZone.getTimeZone("Asia/Hong_Kong");
    private static final TimeZone NY = TimeZone.getTimeZone("America/New_York");
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");
    private static final String DAILY = "https://web.ifzq.gtimg.cn/appstock/app/kline/kline?param=";
    private static final String FILINGS = "https://np-anotice-stock.eastmoney.com/api/security/ann?sr=-1&page_size=12&page_index=1&ann_type=A&stock_list=";
    private static final String FED = "https://www.federalreserve.gov/feeds/press_monetary.xml";
    private static final String[] SYMBOLS = {"hkHSI", "us.INX", "us.IXIC"};
    private static final String[] NAMES = {"恒生指数", "标普500", "纳斯达克综合指数"};

    private MarketBackdrop() {}

    static JSONObject lookup(String code, long nowMs) throws JSONException {
        Map<String, String> endpoints = new LinkedHashMap<>();
        for (String symbol : SYMBOLS) endpoints.put(symbol, DAILY + symbol + ",day,,,8");
        if (code != null && code.matches("[0-9]{6}")) endpoints.put("filings", FILINGS + code);
        endpoints.put("fed", FED);
        Map<String, String> replies = new ConcurrentHashMap<>();
        Map<String, HttpsURLConnection> active = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(endpoints.size() + 1);
        try {
            List<Callable<Void>> calls = new ArrayList<>();
            calls.add(() -> {
                JSONArray events = DomesticEvents.recent(nowMs);
                if (!Thread.currentThread().isInterrupted()) replies.put("domestic", events.toString());
                return null;
            });
            for (Map.Entry<String, String> entry : endpoints.entrySet()) {
                calls.add(() -> {
                    try {
                        String body = fetch(entry.getValue(), active);
                        if (!Thread.currentThread().isInterrupted()) replies.put(entry.getKey(), body);
                    } catch (IOException ignored) { /* Report each missing source in coverage. */ }
                    return null;
                });
            }
            pool.invokeAll(calls, 6, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
            for (HttpsURLConnection http : active.values()) http.disconnect();
        }
        return assemble(code, nowMs, replies);
    }

    private static String fetch(String fixedUrl, Map<String, HttpsURLConnection> active) throws IOException {
        HttpsURLConnection http = (HttpsURLConnection) new URL(fixedUrl).openConnection();
        active.put(fixedUrl, http);
        try {
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(3200);
            http.setReadTimeout(3600);
            http.setRequestProperty("User-Agent", "Mozilla/5.0 TradeCheck/1.0");
            if (Thread.currentThread().isInterrupted() || http.getResponseCode() != 200) throw new IOException();
            try (InputStream in = http.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (out.size() + n > 256 * 1024 || Thread.currentThread().isInterrupted()) throw new IOException();
                    out.write(buffer, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            http.disconnect();
            active.remove(fixedUrl);
        }
    }

    private static SimpleDateFormat format(String pattern, TimeZone zone) {
        SimpleDateFormat result = new SimpleDateFormat(pattern, Locale.US);
        result.setTimeZone(zone);
        result.setLenient(false);
        return result;
    }

    private static long time(String value, String pattern, TimeZone zone) {
        ParsePosition pos = new ParsePosition(0);
        Date date = format(pattern, zone).parse(value, pos);
        return date == null || pos.getIndex() != value.length() ? -1 : date.getTime();
    }

    private static double finiteClose(JSONArray bar) throws JSONException {
        double value = bar.getDouble(2);
        return value > 0 && value < 10_000_000 ? value : Double.NaN;
    }

    private static JSONObject completedIndex(String raw, String symbol, String name, long now) throws JSONException {
        if (raw == null) return null;
        JSONObject root = new JSONObject(raw);
        if (root.getInt("code") != 0) return null;
        JSONObject data = root.getJSONObject("data").getJSONObject(symbol);
        JSONArray bars = data.getJSONArray("day");
        boolean hk = symbol.equals("hkHSI");
        TimeZone zone = hk ? HK : NY;
        String today = format("yyyy-MM-dd", zone).format(new Date(now));
        JSONArray quote = data.getJSONObject("qt").getJSONArray(symbol);
        String quoteStamp = quote.optString(30, "").replace('/', '-');
        long quoteTime = time(quoteStamp, "yyyy-MM-dd HH:mm:ss", zone);
        int end = -1;
        String previous = "";
        for (int i = 0; i < bars.length(); i++) {
            JSONArray bar = bars.getJSONArray(i);
            String day = bar.getString(0);
            if (!day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || time(day, "yyyy-MM-dd", zone) < 0 ||
                    day.compareTo(previous) <= 0 || day.compareTo(today) > 0) return null;
            previous = day;
            if (i + 1 < bars.length() && day.compareTo(today) < 0) { end = i; continue; }
            // A still-cached intraday quote cannot turn into a close just because the device clock passed closing time.
            long closeTime = time(day + (hk ? " 16:10" : " 16:00"), "yyyy-MM-dd HH:mm", zone);
            if (quoteStamp.startsWith(day + " ") && quoteTime >= closeTime && quoteTime <= now &&
                    Math.abs(quote.optDouble(3) - finiteClose(bar)) < 0.005) end = i;
        }
        if (end < 1) return null;
        JSONArray last = bars.getJSONArray(end), prev = bars.getJSONArray(end - 1);
        String day = last.getString(0), prior = prev.getString(0);
        long age = now - time(day, "yyyy-MM-dd", zone);
        double close = finiteClose(last), priorClose = finiteClose(prev);
        if (age > 5 * DAY || time(day, "yyyy-MM-dd", zone) - time(prior, "yyyy-MM-dd", zone) > 10 * DAY ||
                Double.isNaN(close) || Double.isNaN(priorClose)) return null;
        return new JSONObject().put("code", symbol).put("name", name).put("asOf", day).put("previousAsOf", prior)
                .put("close", close).put("changePct", Math.round((close / priorClose - 1) * 10000) / 100.0)
                .put("source", "腾讯证券指数日线").put("timeZone", zone.getID()).put("basis", "当地已核实的收盘价");
    }

    private static String title(String value) {
        String clean = value.replaceAll("[\\p{Cntrl}\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]+", " ").trim();
        return clean.length() <= 220 ? clean : clean.substring(0, 220);
    }

    private static JSONObject event(String kind, String source, String title, String url, long published) throws JSONException {
        Date instant = new Date(published);
        return new JSONObject().put("kind", kind).put("source", source).put("title", title).put("url", url)
                .put("date", format("yyyy-MM-dd", CN).format(instant))
                .put("publishedAt", format("yyyy-MM-dd'T'HH:mm:ss'Z'", UTC).format(instant));
    }

    private static List<JSONObject> filings(String raw, String code, long now) throws JSONException {
        JSONArray list = new JSONObject(raw).getJSONObject("data").getJSONArray("list");
        List<JSONObject> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String today = format("yyyy-MM-dd", CN).format(new Date(now));
        String firstDay = format("yyyy-MM-dd", CN).format(new Date(now - 14 * DAY));
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) continue;
            JSONArray codes = item.optJSONArray("codes");
            boolean matches = false;
            if (codes != null) for (int j = 0; j < codes.length(); j++) {
                JSONObject stock = codes.optJSONObject(j);
                if (stock != null && code.equals(stock.optString("stock_code"))) matches = true;
            }
            String id = item.optString("art_code"), headline = title(item.optString("title"));
            String noticeDate = item.optString("notice_date").split(" ", 2)[0];
            long published = time(item.optString("display_time"), "yyyy-MM-dd HH:mm:ss:SSS", CN);
            if (!matches || !id.matches("AN[0-9]{14,24}") || headline.isEmpty() || published > now ||
                    published < now - 14 * DAY || time(noticeDate, "yyyy-MM-dd", CN) < 0 ||
                    noticeDate.compareTo(today) > 0 || noticeDate.compareTo(firstDay) < 0 || !seen.add(id)) continue;
            result.add(event("公司公告", "东方财富公告中心", headline,
                    "https://data.eastmoney.com/notices/detail/" + code + "/" + id + ".html", published));
        }
        return result;
    }

    private static String elementText(Element element, String tag) {
        NodeList nodes = element.getElementsByTagName(tag);
        return nodes.getLength() == 1 ? nodes.item(0).getTextContent().trim() : "";
    }

    private static List<JSONObject> fed(String raw, long now) throws Exception {
        String xml = raw.startsWith("\uFEFF") ? raw.substring(1) : raw;
        if (xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) throw new IOException();
        DocumentBuilder builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
        builder.setEntityResolver((publicId, systemId) -> { throw new org.xml.sax.SAXException("External entity"); });
        Element root = builder.parse(new InputSource(new StringReader(xml))).getDocumentElement();
        if (!"rss".equals(root.getTagName()) || root.getElementsByTagName("channel").getLength() != 1) throw new IOException();
        NodeList items = root.getElementsByTagName("item");
        List<JSONObject> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < items.getLength(); i++) {
            Element item = (Element) items.item(i);
            String url = elementText(item, "link"), headline = title(elementText(item, "title"));
            long published = time(elementText(item, "pubDate"), "EEE, dd MMM yyyy HH:mm:ss z", UTC);
            if (!url.matches("https://www\\.federalreserve\\.gov/newsevents/pressreleases/monetary[0-9]{8}[a-z]\\.htm") ||
                    headline.isEmpty() || published < now - 14 * DAY || published > now || !seen.add(url)) continue;
            result.add(event("海外货币政策", "美联储", headline, url, published));
        }
        return result;
    }

    private static List<JSONObject> latestTwo(List<JSONObject> events) {
        Collections.sort(events, (a, b) -> b.optString("publishedAt").compareTo(a.optString("publishedAt")));
        return events.subList(0, Math.min(2, events.size()));
    }

    static JSONObject assemble(String code, long now, Map<String, String> replies) throws JSONException {
        JSONArray indices = new JSONArray();
        StringBuilder missing = new StringBuilder();
        for (int i = 0; i < SYMBOLS.length; i++) {
            JSONObject index = null;
            try { index = completedIndex(replies.get(SYMBOLS[i]), SYMBOLS[i], NAMES[i], now); }
            catch (JSONException invalid) { /* Bad source data must not prevent the other series from displaying. */ }
            if (index == null) {
                if (missing.length() > 0) missing.append('、');
                missing.append(NAMES[i]);
            } else indices.put(index);
        }
        List<JSONObject> events = new ArrayList<>();
        int company = -1, macro = -1;
        if (code != null && code.matches("[0-9]{6}") && replies.get("filings") != null) {
            try {
                List<JSONObject> latest = latestTwo(filings(replies.get("filings"), code, now));
                company = latest.size(); events.addAll(latest);
            } catch (JSONException invalid) { /* Mark feed unavailable. */ }
        }
        if (replies.get("fed") != null) {
            try {
                List<JSONObject> latest = latestTwo(fed(replies.get("fed"), now));
                macro = latest.size(); events.addAll(latest);
            } catch (Exception invalid) { /* Mark feed unavailable. */ }
        }
        int domestic = 0;
        if (replies.get("domestic") != null) {
            try {
                JSONArray items = new JSONArray(replies.get("domestic"));
                for (int i = 0; i < Math.min(items.length(), 2); i++) {
                    // DomesticEvents reserves these two slots for distinct agencies when both supplied a release.
                    events.add(items.getJSONObject(i));
                    domestic++;
                }
            } catch (JSONException invalid) { /* Other sources remain available. */ }
        }
        Collections.sort(events, (a, b) -> b.optString("publishedAt").compareTo(a.optString("publishedAt")));
        String coverage = "外围指数取各市场最近可核实的收盘，相邻收盘计算涨跌幅。近14日公司公告"
                + (company < 0 ? "来源不可用" : "收录" + company + "条") + "，美联储货币政策发布"
                + (macro < 0 ? "来源不可用" : "收录" + macro + "条") + "。"
                + (domestic > 0 ? "境内政策或宏观发布收录" + domestic + "条。" : "本次未取得近14天可核验的境内政策或宏观发布。")
                + "产业链事件和突发新闻覆盖有限。";
        if (missing.length() > 0) coverage += "缺少有效收盘数据的指数有" + missing + "。";
        String summary = "外围指数 " + indices.length() + "/3 项，近期公开事件 " + events.size() + " 条。";
        return new JSONObject().put("indices", indices).put("events", new JSONArray(events)).put("coverage", coverage)
                .put("source", "腾讯证券指数日线、东方财富公告中心、美联储、国家统计局、中国证监会").put("summary", summary);
    }
}
