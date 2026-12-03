package cn.jiaoyijiancha.app;

import java.io.*;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/** Monthly public data only. Completed batches are reusable if Android stops the job. */
final class MonthlyLinkageDownload {
    private static final String MEMBERS = "https://datacenter-web.eastmoney.com/api/data/v1/get?reportName="
            + "RPT_F10_CORETHEME_BOARDTYPE&columns=SECUCODE,SECURITY_CODE,SECURITY_NAME_ABBR,NEW_BOARD_CODE,BOARD_NAME,BOARD_TYPE,BOARD_LEVEL"
            + "&sortColumns=SECURITY_CODE&sortTypes=1&pageSize=1000";
    private static final String BARS = "https://q.stock.sohu.com/hisHq?code=";
    private static final String CALENDAR = "https://www.szse.cn/api/report/exchange/onepersistenthour/monthList?month=";
    private static final int CHUNK = 50, RESPONSE_LIMIT = 2 * 1024 * 1024;
    private static final TimeZone ZONE = TimeZone.getTimeZone("Asia/Shanghai");

    static String date(long at) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(ZONE);
        return format.format(new Date(at));
    }

    static Calendar firstOfMonth(long now) {
        Calendar date = Calendar.getInstance(ZONE);
        date.setTimeInMillis(now);
        date.set(Calendar.DAY_OF_MONTH, 1);
        date.set(Calendar.HOUR_OF_DAY, 0);
        date.set(Calendar.MINUTE, 0);
        date.set(Calendar.SECOND, 0);
        date.set(Calendar.MILLISECOND, 0);
        return date;
    }

    static void checkActive() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("月度联动更新已中断");
    }

    static String read(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = in.read(buffer)) != -1) {
            checkActive();
            if (out.size() + count > limit) throw new IOException("行情文件超出容量范围");
            out.write(buffer, 0, count);
        }
        return out.toString("UTF-8");
    }

    interface Source { String get(String url) throws IOException; }

    static String get(String url) throws IOException {
        checkActive();
        if (!url.startsWith(MEMBERS) && !url.startsWith(BARS) && !url.startsWith(CALENDAR)) throw new IOException("未知的行情来源");
        HttpsURLConnection http = (HttpsURLConnection) new URL(url).openConnection();
        try {
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(9000);
            http.setReadTimeout(18000);
            http.setRequestProperty("Accept", "*/*");
            http.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (http.getResponseCode() != 200) throw new IOException("行情源暂时不可用");
            try (InputStream stream = http.getInputStream()) { return read(stream, RESPONSE_LIMIT); }
        } finally { http.disconnect(); }
    }

    static JSONObject validMember(JSONObject row) throws JSONException {
        if (row == null || !"行业".equals(row.optString("BOARD_TYPE")) || row.optInt("BOARD_LEVEL") != 3) return null;
        String code = row.optString("SECURITY_CODE"), symbol = row.optString("SECUCODE");
        if (code.length() != 6 || !symbol.startsWith(code + ".")
                || !(symbol.matches("6[0-9]{5}\\.SH") || symbol.matches("(00|30)[0-9]{4}\\.SZ")
                || symbol.matches("([48][0-9]{5}|920[0-9]{3})\\.BJ"))) return null;
        String sector = row.optString("NEW_BOARD_CODE"), name = row.optString("SECURITY_NAME_ABBR").trim();
        String sectorName = row.optString("BOARD_NAME").trim();
        if (!sector.matches("BK[0-9]{4,6}") || !validName(name) || !validName(sectorName)) return null;
        return new JSONObject().put("code", code).put("name", name).put("sector", sector).put("sectorName", sectorName);
    }

    private static boolean validName(String s) {
        return !s.isEmpty() && s.length() <= 48 && !s.equals("-") && !s.equals("null") && !s.matches(".*\\p{Cntrl}.*");
    }

    static JSONArray membership(Source source) throws IOException, JSONException {
        Map<String, JSONObject> members = new TreeMap<>();
        Set<String> conflicts = new HashSet<>();
        String filter = URLEncoder.encode("(BOARD_TYPE=\"行业\")(BOARD_LEVEL=\"3\")", "UTF-8");
        int pages = 1, count = 0, seen = 0;
        for (int p = 1; p <= pages; p++) {
            JSONObject page = new JSONObject(source.get(MEMBERS + "&pageNumber=" + p + "&filter=" + filter));
            JSONObject result = page.getJSONObject("result");
            if (p == 1) {
                pages = result.getInt("pages");
                count = result.getInt("count");
            }
            if (!page.optBoolean("success") || pages < 1 || pages > 50 || count < 1 || pages != (count + 999) / 1000
                    || pages != result.getInt("pages") || count != result.getInt("count"))
                throw new IOException("行业名册分页不完整");
            JSONArray rows = result.getJSONArray("data");
            if (rows.length() != Math.min(1000, count - seen)) throw new IOException("行业名册缺页");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject stock = validMember(rows.optJSONObject(i));
                if (stock == null) continue;
                String code = stock.getString("code");
                JSONObject previous = members.get(code);
                if (previous != null && (!stock.getString("sector").equals(previous.getString("sector"))
                        || !stock.getString("sectorName").equals(previous.getString("sectorName")))) conflicts.add(code);
                members.put(code, stock);
            }
            seen += rows.length();
        }
        for (String conflict : conflicts) members.remove(conflict);
        if (members.size() < 3000 || members.size() < count * .8) throw new IOException("行业名册覆盖不足");
        return new JSONArray(members.values());
    }

    private static void saveStage(File target, JSONObject object) throws IOException {
        File temp = new File(target.getParentFile(), target.getName() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(object.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            checkActive();
            if (!temp.renameTo(target)) throw new IOException("缓存写入失败");
        } finally { if (temp.exists()) temp.delete(); }
    }

    private static JSONObject loadStage(File file) throws IOException {
        if (!file.isFile()) return null;
        try (FileInputStream stream = new FileInputStream(file)) { return new JSONObject(read(stream, RESPONSE_LIMIT)); }
        catch (JSONException malformed) { if (!file.delete()) throw new IOException("缓存不可读", malformed); return null; }
    }

    private static String barsUrl(String codes, String start, String end) {
        return BARS + codes + "&start=" + start.replace("-", "") + "&end=" + end.replace("-", "") + "&stat=0&order=A&rt=json";
    }

    private static JSONArray readBars(String raw, String codes) throws JSONException, IOException {
        boolean single = codes.indexOf(',') < 0;
        String body = raw.trim();
        if (single && ("{}".equals(body) || "[]".equals(body))) {
            // A new listing may have no rows at all before the monthly cutoff.
            return new JSONArray().put(new JSONObject().put("code", codes).put("status", 2));
        }
        JSONArray rows = new JSONArray(body);
        Set<String> expected = new HashSet<>(Arrays.asList(codes.split(",")));
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            int status = row.optInt("status", -1);
            if (!expected.remove(row.optString("code")) || (status != 0 && status != 1 && status != 2)
                    || (status == 0 && row.optJSONArray("hq") == null))
                throw new IOException("证券行情批次无效");
        }
        if (rows.length() == 0) throw new IOException("证券行情批次缺失");
        return rows;
    }

    private static JSONArray loadBars(Source source, String codes, String start, String end) throws IOException, JSONException {
        String url = barsUrl(codes, start, end);
        JSONArray rows = null;
        Exception problem = null;
        for (String route : new String[]{url, url + "&period=d", url.replace("&stat=0&order=A", "&order=A&stat=0"), url}) {
            try {
                rows = readBars(source.get(route), codes);
                break;
            } catch (IOException | JSONException unavailable) { checkActive(); problem = unavailable; }
        }
        if (rows == null) {
            int split = codes.indexOf(',', codes.length() / 2);
            if (split < 0) split = codes.lastIndexOf(',');
            if (split < 0) throw new IOException("单只证券日线暂时不可用", problem);
            JSONArray left = loadBars(source, codes.substring(0, split), start, end);
            JSONArray right = loadBars(source, codes.substring(split + 1), start, end);
            for (int i = 0; i < right.length(); i++) left.put(right.get(i));
            return left;
        }
        Set<String> missing = new LinkedHashSet<>(Arrays.asList(codes.split(",")));
        for (int i = 0; i < rows.length(); i++) missing.remove(rows.getJSONObject(i).getString("code"));
        if (!missing.isEmpty()) {
            StringBuilder retryCodes = new StringBuilder();
            for (String code : missing) {
                if (retryCodes.length() > 0) retryCodes.append(',');
                retryCodes.append(code);
            }
            JSONArray rest = loadBars(source, retryCodes.toString(), start, end);
            for (int i = 0; i < rest.length(); i++) rows.put(rest.get(i));
        }
        return rows;
    }

    static void checkMonthEnd(JSONObject input, Source source) throws IOException, JSONException {
        String cutoff = input.getString("cutoff"), observed = "";
        JSONObject market = input.getJSONObject("market");
        Iterator<String> dates = market.keys();
        while (dates.hasNext()) {
            String day = dates.next();
            if (day.compareTo(cutoff) <= 0 && day.compareTo(observed) > 0) observed = day;
        }
        if (MonthlyLinkageMath.monthEndConfirmed(cutoff, observed, null)) return;
        if (!MonthlyLinkageMath.publishedCalendarYear(cutoff)) {
            JSONObject response = new JSONObject(source.get(CALENDAR + cutoff.substring(0, 7)));
            JSONArray rows = response.getJSONArray("data");
            JSONObject exchangeDays = new JSONObject();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                String date = row.optString("jyrq"), open = row.optString("jybz");
                if (!date.startsWith(cutoff.substring(0, 7) + "-")) continue;
                if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || !("0".equals(open) || "1".equals(open))
                        || exchangeDays.has(date)) throw new IOException("深交所交易日历字段异常");
                exchangeDays.put(date, open);
            }
            if (MonthlyLinkageMath.monthEndConfirmed(cutoff, observed, exchangeDays)) {
                input.put("exchangeDays", exchangeDays);
                return;
            }
        }
        throw new IOException("沪深300日线与月末交易日不符，稍后重试");
    }

    private static List<String> last60(JSONObject dates) throws IOException {
        List<String> days = new ArrayList<>();
        Iterator<String> keys = dates.keys();
        while (keys.hasNext()) days.add(keys.next());
        Collections.sort(days);
        if (days.size() < 60) throw new IOException("沪深300样本不足");
        return days.subList(days.size() - 60, days.size());
    }

    static JSONObject batch(Source source, JSONArray members, int offset, List<String> days, String start, String cutoff)
            throws IOException, JSONException {
        Set<String> codes = new LinkedHashSet<>();
        StringBuilder request = new StringBuilder();
        for (int i = offset; i < Math.min(members.length(), offset + CHUNK); i++) {
            String code = "cn_" + members.getJSONObject(i).getString("code");
            if (request.length() > 0) request.append(',');
            request.append(code);
            codes.add(code);
        }
        JSONArray response = loadBars(source, request.toString(), start, cutoff);
        JSONObject packed = new JSONObject();
        for (int i = 0; i < response.length(); i++) {
            JSONObject row = response.getJSONObject(i);
            String code = row.optString("code");
            if (!codes.remove(code)) throw new IOException("证券行情标识不匹配");
            JSONObject returns;
            if (row.optInt("status", -1) == 0) {
                returns = MonthlyLinkageMath.parseSohuRow(row, code, cutoff);
            } else if (row.optInt("status", -1) == 2 || row.optInt("status", -1) == 1) {
                returns = new JSONObject();
            } else { throw new IOException("证券行情返回异常"); }
            JSONArray values = new JSONArray();
            for (String day : days) values.put(returns.opt(day));
            packed.put(code.substring(3), values);
        }
        if (!codes.isEmpty()) throw new IOException("证券行情批次缺失");
        return packed;
    }

    static JSONObject acquire(File stage, long now, Source source) throws IOException, JSONException {
        if (!stage.isDirectory() && !stage.mkdirs()) throw new IOException("无法创建月度缓存");
        Calendar cursor = firstOfMonth(now);
        String month = date(now).substring(0, 7);
        cursor.add(Calendar.DAY_OF_MONTH, -1);
        String cutoff = date(cursor.getTimeInMillis());
        cursor.add(Calendar.DAY_OF_MONTH, -116);
        String start = date(cursor.getTimeInMillis());
        File header = new File(stage, "universe.json");
        JSONObject input = loadStage(header);
        if (input == null) {
            JSONArray members = membership(source);
            JSONArray benchmark = loadBars(source, "zs_000300", start, date(now));
            JSONObject market = MonthlyLinkageMath.parseSohu(benchmark, "zs_000300", cutoff);
            last60(market);
            input = new JSONObject().put("month", month).put("membershipDate", date(now)).put("cutoff", cutoff)
                    .put("members", members).put("market", market);
            checkMonthEnd(input, source);
            saveStage(header, input);
        }
        if (!month.equals(input.getString("month")) || !cutoff.equals(input.getString("cutoff")))
            throw new JSONException("月度缓存日期不符");
        JSONArray members = input.getJSONArray("members");
        List<String> days = last60(input.getJSONObject("market"));
        for (int i = 0; i < members.length(); i += CHUNK) {
            checkActive();
            File part = new File(stage, "bars-" + i + ".json");
            JSONObject packed = loadStage(part);
            if (packed == null) {
                packed = batch(source, members, i, days, start, cutoff);
                saveStage(part, packed);
            }
            for (int j = i; j < Math.min(members.length(), i + CHUNK); j++) {
                JSONObject member = members.getJSONObject(j);
                JSONArray values = packed.getJSONArray(member.getString("code"));
                JSONObject returns = new JSONObject();
                if (values.length() != days.size()) throw new JSONException("行情缓存的交易日数量不符");
                for (int k = 0; k < days.size(); k++) if (!values.isNull(k)) returns.put(days.get(k), values.getDouble(k));
                member.put("returns", returns);
            }
        }
        checkActive();
        return MonthlyLinkageMath.compute(input).put("observedAtMs",System.currentTimeMillis());
    }
}
