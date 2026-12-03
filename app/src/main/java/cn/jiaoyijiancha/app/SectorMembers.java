package cn.jiaoyijiancha.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Industry membership and optional same-session sector quote from Eastmoney public endpoints. */
final class SectorMembers {
    private static final String QUOTE = "https://push2.eastmoney.com/api/qt/";
    private static final String HISTORY = "https://push2his.eastmoney.com/api/qt/";
    private static final String INDUSTRIES = "https://datacenter-web.eastmoney.com/api/data/v1/get?"
            + "reportName=RPT_F10_CORETHEME_BOARDTYPE&columns=SECUCODE,SECURITY_CODE,SECURITY_NAME_ABBR,NEW_BOARD_CODE,BOARD_NAME,BOARD_TYPE,BOARD_LEVEL";
    private static final String LEVEL_THREE = "(BOARD_TYPE=\"行业\")(BOARD_LEVEL=\"3\")";
    private static final String SEARCH = "https://searchapi.eastmoney.com/api/suggest/get?type=14&count=8&input=";
    private static final String REPORT = "https://datacenter-web.eastmoney.com/api/data/v1/get?"
            + "reportName=RPT_LICO_FN_CPD&columns=SECURITY_CODE,SECURITY_NAME_ABBR,PUBLISHNAME,REPORTDATE,TOTAL_OPERATE_INCOME";

    private SectorMembers() {}

    static String codeForExactName(String name) throws InterruptedIOException {
        JSONObject reply = read(SEARCH + encode(name), System.nanoTime() + 4_000_000_000L);
        JSONObject table = reply.optJSONObject("QuotationCodeTable");
        JSONArray matches = table == null ? null : table.optJSONArray("Data");
        String matched = "";
        for (int i = 0; matches != null && i < matches.length(); i++) {
            JSONObject item = matches.optJSONObject(i);
            if (item == null || !name.equals(item.optString("Name"))) continue;
            String code = item.optString("Code");
            String market = item.optString("SecurityTypeName");
            boolean sh = "沪A".equals(market) && code.matches("6[0-9]{5}");
            boolean sz = "深A".equals(market) && code.matches("(00|30)[0-9]{4}");
            boolean bj = "京A".equals(market) && code.matches("([48][0-9]{5}|920[0-9]{3})");
            if ((!sh && !sz && !bj) || !((sh ? "1." : "0.") + code).equals(item.optString("QuoteID"))) continue;
            if (!matched.isEmpty() && !matched.equals(code)) return "";
            matched = code;
        }
        return matched;
    }

    static JSONObject lookup(String code, long nowMs) throws JSONException, InterruptedIOException {
        JSONObject out = new JSONObject().put("name", "").put("source", "东方财富")
                .put("asOf", JSONObject.NULL).put("status", "行业数据暂不可用")
                .put("coverage", "没有可核实的同行样本。").put("peers", new JSONArray());
        String symbol;
        try {
            symbol = PhoneMarket.symbol(code == null ? "" : code);
        } catch (IOException unsupported) {
            return out;
        }
        long deadline = System.nanoTime() + 8_000_000_000L;
        JSONObject fine = read(INDUSTRIES + "&pageSize=2&filter="
                + encode("(SECURITY_CODE=\"" + code + "\")" + LEVEL_THREE), deadline).optJSONObject("result");
        JSONObject branch = fineIndustry(fine, code);
        if (branch != null) {
            String name = branch.getString("BOARD_NAME"), board = branch.getString("NEW_BOARD_CODE");
            out.put("name", name).put("boardCode", board).put("sourceUrl", "https://quote.eastmoney.com/bk/90." + board + ".html")
                    .put("membershipSource", "东方财富F10三级行业").put("status", "已核实三级行业归属");
            if (!readActiveMembers(out, code, board, deadline)) {
                JSONObject roster = read(INDUSTRIES + "&sortColumns=SECURITY_CODE&sortTypes=1&pageSize=100&filter="
                        + encode("(NEW_BOARD_CODE=\"" + board + "\")" + LEVEL_THREE), deadline).optJSONObject("result");
                addIndustryMembers(out, roster, code, board, name, System.currentTimeMillis());
            }
            readBoardQuote(out, board, name, nowMs, deadline);
            return out;
        }
        String secid = (symbol.startsWith("sh") ? "1." : "0.") + code;
        JSONObject stock = read(QUOTE + "stock/get?secid=" + secid + "&fields=f57,f58,f127", deadline)
                .optJSONObject("data");
        String industry = stock != null && code.equals(stock.optString("f57"))
                ? safeIndustry(stock.optString("f127")) : "";
        if (!industry.isEmpty()) {
            out.put("name", industry).put("status", "已核实行业归属");
            String board = findBoard(read(SEARCH + encode(industry), deadline), industry);
            if (!board.isEmpty()) {
                out.put("boardCode", board).put("sourceUrl", "https://quote.eastmoney.com/bk/90." + board + ".html");
                readBoardQuote(out, board, industry, nowMs, deadline);
                if (readActiveMembers(out, code, board, deadline)) return out;
            }
        }
        // A dated financial-disclosure classification is a separate, explicitly named fallback.
        JSONObject anchor = read(REPORT + "&sortColumns=REPORTDATE&sortTypes=-1&pageSize=1&filter="
                + encode("(SECURITY_CODE=\"" + code + "\")"), deadline).optJSONObject("result");
        JSONArray records = anchor == null ? null : anchor.optJSONArray("data");
        JSONObject row = records == null ? null : records.optJSONObject(0);
        if (row == null || !code.equals(row.optString("SECURITY_CODE"))) return out;
        String reportIndustry = safeIndustry(row.optString("PUBLISHNAME"));
        String reportDate = row.optString("REPORTDATE");
        if (reportIndustry.isEmpty() || (!industry.isEmpty() && !industry.equals(reportIndustry))
                || !reportDate.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} 00:00:00")) return out;
        reportDate = reportDate.substring(0, 10);
        if (reportDate.compareTo(PhoneMarket.iso(nowMs).substring(0, 10)) > 0
                || reportDate.compareTo(PhoneMarket.iso(nowMs - 370L * 86400000).substring(0, 10)) < 0) return out;
        out.put("name", reportIndustry).put("membershipAsOf", reportDate)
                .put("membershipSource", "东方财富上市公司业绩报表行业分类").put("status", "已取得报告期行业归属");
        if (!out.has("boardCode")) {
            JSONObject facts = read("https://emweb.securities.eastmoney.com/PC_HSF10/CoreConception/PageAjax?code="
                    + symbol.toUpperCase(Locale.ROOT), deadline);
            String board = memberBoard(facts.optJSONArray("ssbk"), code, reportIndustry);
            if (!board.isEmpty()) {
                out.put("boardCode", board).put("sourceUrl", "https://quote.eastmoney.com/bk/90." + board + ".html")
                        .put("boardMembershipSource", "东方财富F10当前所属板块，与报告期行业名称逐字匹配");
                readBoardQuote(out, board, reportIndustry, nowMs, deadline);
            }
        }
        String filter = "(PUBLISHNAME=\"" + reportIndustry + "\")(REPORTDATE='" + reportDate + "')";
        JSONObject reportMembers = read(REPORT + "&sortColumns=TOTAL_OPERATE_INCOME,SECURITY_CODE&sortTypes=-1,1"
                + "&pageSize=15&filter=" + encode(filter), deadline).optJSONObject("result");
        if (reportMembers == null) return out;
        JSONArray peers = selectPeers(reportMembers.optJSONArray("data"), code, reportIndustry, reportDate);
        if (peers.length() > 0) {
            out.put("peers", peers).put("status", "同行来自同一报告期行业分类")
                    .put("coverage", reportDate + " 报告期同行按营业总收入排序，取前 " + peers.length()
                            + " 只可用样本，与行情板块实时成分可能有差异。");
        }
        return out;
    }

    static JSONObject fineIndustry(JSONObject result, String code) {
        JSONArray rows = result == null ? null : result.optJSONArray("data");
        if (rows == null || rows.length() != 1 || result.optInt("count", -1) != 1) return null;
        JSONObject row = rows.optJSONObject(0);
        return typedMember(row, code) && row.optString("NEW_BOARD_CODE").matches("BK[0-9]{4,6}")
                && !safeIndustry(row.optString("BOARD_NAME")).isEmpty() ? row : null;
    }

    private static boolean typedMember(JSONObject row, String code) {
        if (row == null || code == null) return false;
        String exchange = HistoryLedger.exchange(code);
        return !exchange.isEmpty() && code.equals(row.optString("SECURITY_CODE"))
                && (code + "." + exchange.toUpperCase(Locale.ROOT)).equals(row.optString("SECUCODE"))
                && "行业".equals(row.optString("BOARD_TYPE")) && "3".equals(row.optString("BOARD_LEVEL"));
    }

    private static boolean readActiveMembers(JSONObject out, String code, String board, long deadline)
            throws JSONException, InterruptedIOException {
        JSONObject members = read(QUOTE + "clist/get?pn=1&pz=100&po=1&np=1&fltt=2&fid=f6&fs=b%3A"
                + board + "&fields=f12,f13,f14,f6,f124", deadline).optJSONObject("data");
        if (members == null) return false;
        long received = System.currentTimeMillis();
        JSONArray rows = currentMemberQuotes(members.optJSONArray("diff"), received);
        JSONArray sample = new JSONArray();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            sample.put(new JSONObject().put("code", row.getString("f12")).put("name", row.getString("f14").trim()));
        }
        out.put("membershipSample", sample).put("membershipCheckedOn", PhoneMarket.iso(received).substring(0, 10));
        JSONArray peers = selectPeers(rows, code, "", "");
        if (peers.length() == 0 || sample.length() == 0) return false;
        out.put("peers", peers).put("status", "已核实行业板块及同行样本")
                .put("coverage", "行业板块共 " + members.optInt("total") + " 只。按最近成交额降序取前 "
                        + peers.length() + " 只可用同行，剔除标的和风险警示股。");
        return true;
    }

    static void addIndustryMembers(JSONObject out, JSONObject result, String code, String board, String name, long received)
            throws JSONException {
        JSONArray rows = result == null ? null : result.optJSONArray("data");
        if (rows == null) return;
        JSONArray sample = new JSONArray(), peers = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < Math.min(100, rows.length()); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String candidate = row.optString("SECURITY_CODE"), label = row.optString("SECURITY_NAME_ABBR").trim();
            if (!typedMember(row, candidate) || !board.equals(row.optString("NEW_BOARD_CODE")) || !name.equals(row.optString("BOARD_NAME"))
                    || label.isEmpty() || label.length() > 32 || label.equals("-") || label.equals("null")
                    || label.matches(".*\\p{Cntrl}.*") || !seen.add(candidate)) continue;
            JSONObject member = new JSONObject().put("code", candidate).put("name", label);
            sample.put(member);
            if (!candidate.equals(code) && peers.length() < 4 && !label.toUpperCase(Locale.ROOT).matches("^(S?\\*?ST|退市).*")
                    && !label.endsWith("退")) peers.put(member);
        }
        if (sample.length() > 0) {
            out.put("membershipSample", sample).put("membershipCheckedOn", PhoneMarket.iso(received).substring(0, 10))
                    .put("peers", peers).put("coverage", "东方财富三级行业名册按证券代码排序，本次核实 " + sample.length()
                            + " 只A股，选取 " + peers.length() + " 只可用同行。");
        }
    }

    static String memberBoard(JSONArray memberships, String code, String industry) {
        String result = "";
        for (int i = 0; memberships != null && i < memberships.length(); i++) {
            JSONObject m = memberships.optJSONObject(i);
            if (m == null || !code.equals(m.optString("SECURITY_CODE")) || !industry.equals(m.optString("BOARD_NAME"))) continue;
            String number = m.optString("BOARD_CODE");
            if (!number.matches("[1-9][0-9]{0,5}")) continue;
            String board = String.format(Locale.ROOT, "BK%04d", Integer.parseInt(number));
            if (!result.isEmpty() && !result.equals(board)) return "";
            result = board;
        }
        return result;
    }

    private static void readBoardQuote(JSONObject out, String board, String name, long now, long deadline)
            throws JSONException, InterruptedIOException {
        JSONObject quote = read(QUOTE + "stock/get?secid=90." + board
                + "&fltt=2&fields=f43,f57,f58,f60,f86,f113,f114,f115,f170", deadline).optJSONObject("data");
        applyQuote(out, quote, board, name, now);
        if (out.has("boardChangePct")) return;
        quote = read(HISTORY + "stock/get?secid=90." + board
                + "&fltt=2&fields=f43,f57,f58,f60,f86,f170", deadline).optJSONObject("data");
        applyQuote(out, quote, board, name, now);
        if (out.has("boardChangePct")) return;
        JSONObject minutes = read(HISTORY + "stock/trends2/get?secid=90." + board + "&ndays=1"
                + "&fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13&fields2=f51,f52,f53,f54,f55,f56,f57,f58", deadline);
        applyMinuteQuote(out, minutes, board, name, now);
    }

    static void applyMinuteQuote(JSONObject out, JSONObject response, String board, String name, long now) throws JSONException {
        JSONObject data = response.optJSONObject("data");
        if (response.optInt("rc", -1) != 0 || data == null || !"90".equals(data.optString("market"))
                || !board.equals(data.optString("code")) || !name.equals(data.optString("name"))) return;
        JSONArray rows = data.optJSONArray("trends");
        double prior = data.optDouble("preClose");
        if (!(prior > 0) || Double.isInfinite(prior) || rows == null || rows.length() == 0 || rows.length() > 300) return;
        String today = PhoneMarket.iso(now).substring(0, 10);
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(now);
        long stamp = 0;
        String previousTime = "";
        double price = 0;
        for (int i = 0; i < rows.length(); i++) {
            String[] fields = rows.optString(i).split(",", -1);
            if (fields.length != 8 || !fields[0].matches("[0-9]{4}-[0-9]{2}-[0-9]{2} (?:[01][0-9]|2[0-3]):[0-5][0-9]")
                    || !fields[0].startsWith(today + " ") || fields[0].compareTo(previousTime) <= 0) return;
            previousTime = fields[0];
            int hour = Integer.parseInt(previousTime.substring(11, 13)), minute = Integer.parseInt(previousTime.substring(14));
            int slot = 60 * hour + minute;
            if (!(slot >= 570 && slot <= 690 || slot >= 780 && slot <= 900)) continue;
            day.set(Calendar.HOUR_OF_DAY, hour);
            day.set(Calendar.MINUTE, minute);
            day.set(Calendar.SECOND, 0);
            day.set(Calendar.MILLISECOND, 0);
            long at = day.getTimeInMillis();
            if (at + 60000 > now) continue; // The newest bar can still change until the next minute.
            double close = HistoryLedger.number(fields[2]);
            if (!(close > 0) || Double.isInfinite(close)) return;
            price = close;
            stamp = at;
        }
        if (!PhoneMarket.comparableSnapshot(stamp, now, 180000)) return;
        double pct = Math.round(10000 * (price / prior - 1)) / 100.0;
        out.put("boardChangePct", pct).put("boardLast", price).put("boardPreviousClose", prior)
                .put("quoteTimeMs", stamp).put("asOf", PhoneMarket.iso(stamp)).put("quoteSource", "东方财富已完成分钟收盘与昨收");
    }

    static String findBoard(JSONObject response, String industry) {
        JSONObject table = response.optJSONObject("QuotationCodeTable");
        JSONArray matches = table == null ? null : table.optJSONArray("Data");
        String code = "";
        for (int i = 0; matches != null && i < matches.length(); i++) {
            JSONObject item = matches.optJSONObject(i);
            if (item == null || !industry.equals(item.optString("Name"))) continue;
            String board = item.optString("Code");
            if (!"BK".equals(item.optString("Classify")) || !board.matches("BK[0-9]{4,6}")
                    || !("90." + board).equals(item.optString("QuoteID"))) continue;
            if (!code.isEmpty() && !code.equals(board)) return "";
            code = board;
        }
        return code;
    }

    static void applyQuote(JSONObject out, JSONObject q, String board, String industry, long now) throws JSONException {
        if (q == null || !board.equals(q.optString("f57")) || !industry.equals(q.optString("f58"))) return;
        long seconds = q.optLong("f86", 0);
        if (seconds <= 0 || seconds > (now + 90_000) / 1000) return;
        long stamp = seconds * 1000L;
        out.put("asOf", PhoneMarket.iso(stamp)).put("quoteTimeMs", stamp);
        if (!PhoneMarket.comparableSnapshot(stamp, now, 180000)) return;
        double pct = q.optDouble("f170"), last = q.optDouble("f43"), previous = q.optDouble("f60");
        if (last > 0 && previous > 0 && Math.abs(100 * (last / previous - 1) - pct) <= 0.05) {
            out.put("boardChangePct", pct).put("boardLast", last).put("boardPreviousClose", previous);
            int up = q.optInt("f113", -1), down = q.optInt("f114", -1), flat = q.optInt("f115", -1);
            if (up >= 0 && down >= 0 && flat >= 0 && up + down + flat > 0 && up + down + flat < 10000) {
                out.put("breadth", new JSONObject().put("up", up).put("down", down).put("flat", flat));
            }
        }
    }

    static JSONArray selectPeers(JSONArray rows, String code, String reportIndustry, String reportDate) throws JSONException {
        JSONArray peers = new JSONArray();
        Set<String> seen = new HashSet<>();
        seen.add(code);
        boolean report = !reportDate.isEmpty();
        for (int i = 0; rows != null && i < Math.min(15, rows.length()) && peers.length() < 4; i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String candidate = row.optString(report ? "SECURITY_CODE" : "f12");
            String name = row.optString(report ? "SECURITY_NAME_ABBR" : "f14").trim();
            double measure = row.optDouble(report ? "TOTAL_OPERATE_INCOME" : "f6");
            if (name.isEmpty() || name.length() > 32 || name.matches(".*\\p{Cntrl}.*")
                    || "-".equals(name) || "null".equals(name)
                    || name.toUpperCase(Locale.ROOT).matches("^(S?\\*?ST|退市).*") || name.endsWith("退")
                    || !(measure > 0) || Double.isInfinite(measure)) continue;
            if (report && (!reportIndustry.equals(row.optString("PUBLISHNAME"))
                    || !(reportDate + " 00:00:00").equals(row.optString("REPORTDATE")))) continue;
            try {
                PhoneMarket.symbol(candidate);
            } catch (IOException unsupported) {
                continue;
            }
            if (seen.add(candidate)) peers.put(new JSONObject().put("code", candidate).put("name", name));
        }
        return peers;
    }

    // The full returned membership sample supports local matching. Comparative quote requests still use four peers.
    private static JSONArray currentMemberQuotes(JSONArray rows, long now) throws JSONException {
        JSONArray sample = new JSONArray();
        Set<String> seen = new HashSet<>();
        String today = PhoneMarket.iso(now).substring(0, 10), latestClose = PhoneMarket.lastCompletedDay(now);
        for (int i = 0; rows != null && i < Math.min(100, rows.length()); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String code = row.optString("f12"), name = row.optString("f14").trim();
            if (name.isEmpty() || name.length() > 32 || name.equals("-") || name.equals("null") || name.matches(".*\\p{Cntrl}.*")) continue;
            long stamp = row.optLong("f124");
            if (stamp <= 0 || stamp > now / 1000) continue;
            String asOf = PhoneMarket.iso(stamp * 1000).substring(0, 10);
            if (!today.equals(asOf) && !latestClose.equals(asOf)) continue;
            try {
                String symbol = PhoneMarket.symbol(code);
                if (row.optInt("f13", -1) == (symbol.startsWith("sh") ? 1 : 0) && seen.add(code))
                    sample.put(row);
            } catch (IOException invalid) { /* Non-A-share rows cannot match the imported ledger. */ }
        }
        return sample;
    }

    private static String safeIndustry(String value) {
        return value != null && value.matches("[\\p{L}\\p{N}·、＆&（）() /-]{1,32}")
                && !"-".equals(value) && !"null".equals(value) ? value : "";
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** Bounded public-data GET. The deadline uses System.nanoTime(). Failures return an empty object. */
    static JSONObject read(String url, long deadline) throws InterruptedIOException {
        return HistoricalQuoteCache.INSTANCE.read(url, deadline, System.currentTimeMillis(), SectorMembers::fetchPublic);
    }

    static JSONObject fetchPublic(String url, long deadline) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消");
        HttpsURLConnection conn = null;
        try {
            int remaining = (int) ((deadline - System.nanoTime()) / 1_000_000);
            if (remaining < 100) return new JSONObject();
            URL endpoint = new URL(url);
            String host = endpoint.getHost();
            String sohu = HistoricalQuoteCache.sohuCode(url);
            if (!"https".equals(endpoint.getProtocol()) || endpoint.getUserInfo() != null || endpoint.getPort() != -1
                    || !("push2.eastmoney.com".equals(host) || "push2his.eastmoney.com".equals(host)
                            || "web.ifzq.gtimg.cn".equals(host) || "emweb.securities.eastmoney.com".equals(host)
                            || "searchapi.eastmoney.com".equals(host)
                            || !sohu.isEmpty()
                            || "datacenter-web.eastmoney.com".equals(host))) return new JSONObject();
            conn = (HttpsURLConnection) endpoint.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(Math.min(1800, remaining));
            conn.setReadTimeout(Math.min(2000, remaining));
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "TradeCheck/Android");
            if (conn.getResponseCode() != 200) return new JSONObject();
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int size;
                while ((size = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消");
                    if (System.nanoTime() > deadline || bytes.size() + size > 65536) return new JSONObject();
                    bytes.write(buffer, 0, size);
                }
                String body = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                if (sohu.isEmpty()) return new JSONObject(body);
                JSONArray result = new JSONArray(body);
                JSONObject stock = result.length() == 1 ? result.optJSONObject(0) : null;
                return stock != null && stock.optInt("status", -1) == 0 && sohu.equals(stock.optString("code"))
                        && stock.optJSONArray("hq") != null ? stock : new JSONObject();
            }
        } catch (IOException | JSONException failed) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消");
            return new JSONObject();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
