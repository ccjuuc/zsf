package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** The two read-only MCP operations used by on-device ledger sync. */
final class TzzbClient implements Closeable {
    private static final String SERVICE = "https://tzzb.10jqka.com.cn/mcp";
    private static final String PROTOCOL = "2025-06-18";
    private static final int MAX_BODY = 8 * 1024 * 1024;
    private final String token;
    private final URL endpoint;
    private String version = "";
    private String session = "";
    private int sequence;
    private volatile boolean closed;
    private volatile HttpURLConnection pending;

    TzzbClient(String accessToken) throws IOException {
        this(accessToken, new URL(SERVICE));
    }

    TzzbClient(String accessToken, URL endpoint) throws IOException {
        if (accessToken == null || !accessToken.matches("[!-~]+")) throw new Unauthorized();
        this.token = accessToken;
        this.endpoint = endpoint;
    }

    static final class Unauthorized extends IOException {
        Unauthorized() { super("同花顺授权已失效，请重新连接投资账本。"); }
    }

    private static final class ExpiredSession extends IOException { }

    static final class Account {
        final String key, type, name, lastSyncTime;
        private final String id;

        private Account(String type, String id, String name, String lastSyncTime) {
            this.id = id;
            this.type = type;
            this.key = accountKey(type, id);
            this.name = name.replace(id, "当前账户");
            this.lastSyncTime = lastSyncTime;
        }
    }

    static final class Page {
        final int page, count, maxPage;
        final JSONArray rows;

        Page(int page, int count, int maxPage, JSONArray rows) {
            this.page = page;
            this.count = count;
            this.maxPage = maxPage;
            this.rows = rows;
        }
    }

    List<Account> accounts() throws IOException {
        try {
            JSONObject data = call("promptAccountSelection", new JSONObject().put("scope", "all"));
            ArrayList<Account> result = new ArrayList<>();
            Set<String> keys = new HashSet<>();
            readGroup(data, "fund_key", "fundKey", result, keys);
            readGroup(data, "rzrq_fund_key", "rzrqFundKey", result, keys);
            readGroup(data, "manual_id", "manualId", result, keys);
            return Collections.unmodifiableList(result);
        } catch (JSONException e) { throw badData(); }
    }

    private static void readGroup(JSONObject data, String group, String param, List<Account> out,
                                  Set<String> keys) throws JSONException, IOException {
        JSONArray records = data.getJSONArray(group);
        for (int i = 0; i < records.length(); i++) {
            JSONObject row = records.getJSONObject(i);
            Object id = row.opt("id");
            if (!param.equals(row.opt("param")) || !(id instanceof String)
                    || ((String) id).trim().isEmpty()) throw badData();
            String name = row.isNull("name") ? "" : row.getString("name").trim();
            String lastSync = row.isNull("lastSyncTime") ? "" : row.getString("lastSyncTime");
            Account account = new Account(param, (String) id, name, lastSync);
            if (!keys.add(account.key)) throw badData();
            out.add(account);
        }
    }

    private static String accountKey(String type, String id) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest((type + "\n" + id).getBytes(StandardCharsets.UTF_8));
            StringBuilder text = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                text.append(Character.forDigit((b >>> 4) & 15, 16));
                text.append(Character.forDigit(b & 15, 16));
            }
            return text.toString();
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    Page history(Account account, String from, String to, int page, int count) throws IOException {
        if (account == null || from == null || to == null || !from.matches("[0-9]{8}")
                || !to.matches("[0-9]{8}") || from.compareTo(to) > 0 || page < 1 || count < 1)
            throw new IOException("账本查询的日期范围或分页参数有误。");
        try {
            JSONObject args = accountArgs(account).put("page", Integer.toString(page))
                    .put("count", Integer.toString(count)).put("startDate", from).put("endDate", to);
            return parsePage(call("queryMoneyHistory", args), page, count);
        } catch (JSONException e) { throw badData(); }
    }

    private static JSONObject accountArgs(Account account) throws JSONException {
        return new JSONObject().put("fundKey", "").put("rzrqFundKey", "").put("manualId", "").put(account.type, account.id);
    }
    JSONObject performance(Account account, String from, String to) throws Exception {
        return call("queryPnlSummary", accountArgs(account).put("fundId", "").put("custId", "")
                .put("startDate", from).put("endDate", to));
    }
    JSONObject closedStocks(Account account, String from, String to) throws Exception {
        return call("queryClearedPosition", accountArgs(account).put("groupBy", "stock")
                .put("openDate", from).put("closeDate", to));
    }
    JSONObject positions(Account account) throws Exception {
        return call("queryStockPosition", accountArgs(account));
    }

    static Page parsePage(JSONObject data, int requestedPage, int requestedCount) throws IOException {
        try {
            int page = number(data, "page"), count = number(data, "count"), maxPage = number(data, "maxPage");
            JSONArray rows = data.getJSONArray("list");
            if (rows.length() == 0 && requestedPage == 1 && maxPage == 0
                    && (page == 0 || page == 1) && (count == 0 || count == requestedCount))
                return new Page(page, count, 0, rows);
            if (page != requestedPage || count != requestedCount || page > maxPage || rows.length() == 0
                    || rows.length() > count || (page < maxPage && rows.length() != count))
                throw new IOException("投资账本返回的分页不完整，请重新同步。");
            for (int i = 0; i < rows.length(); i++) rows.getJSONObject(i);
            return new Page(page, count, maxPage, rows);
        } catch (JSONException e) { throw badData(); }
    }

    private static int number(JSONObject data, String key) throws JSONException, IOException {
        String value = data.getString(key);
        if (!value.matches("[0-9]{1,10}")) throw badData();
        try { return Integer.parseInt(value); }
        catch (NumberFormatException e) { throw badData(); }
    }

    private JSONObject call(String name, JSONObject args) throws IOException, JSONException {
        JSONObject params = new JSONObject().put("name", name).put("arguments", args);
        for (int attempt = 0; ; attempt++) {
            try {
                if (version.isEmpty()) initialize();
                JSONObject answer = post("tools/call", params, ++sequence);
                if (answer.optBoolean("isError")) throw new IOException("投资账本查询失败，请检查账户后重试。");
                JSONObject structured = answer.optJSONObject("structuredContent");
                if (structured != null && (structured.has("fund_key") || structured.has("list") ||
                        structured.has("totalProfitLoss") || structured.has("netValueTrend") || structured.has("holdings"))) return structured;
                JSONArray content = answer.getJSONArray("content");
                if (content.length() == 1) {
                    JSONObject block = content.getJSONObject(0);
                    if ("text".equals(block.optString("type"))) return new JSONObject(block.getString("text"));
                }
                throw badData();
            } catch (ExpiredSession e) {
                session = "";
                version = "";
                if (attempt > 0) throw new IOException("账本连接已中断，请重新同步。");
            }
        }
    }

    private void initialize() throws IOException, JSONException {
        JSONObject init = new JSONObject().put("protocolVersion", PROTOCOL)
                .put("capabilities", new JSONObject()).put("clientInfo", new JSONObject()
                        .put("name", "ZeshiJian-Android").put("version", "1"));
        JSONObject reply = post("initialize", init, ++sequence);
        String agreed = reply.getString("protocolVersion");
        if (!PROTOCOL.equals(agreed) && !"2025-03-26".equals(agreed) && !"2025-11-25".equals(agreed))
            throw new IOException("投资账本接口版本已更新，请升级择时笺。");
        version = agreed;
        try { post("notifications/initialized", null, 0); }
        catch (Exception e) {
            version = "";
            throw e;
        }
    }

    private JSONObject post(String method, JSONObject params, int id) throws IOException, JSONException {
        JSONObject payload = new JSONObject().put("jsonrpc", "2.0").put("method", method);
        if (id != 0) payload.put("id", id);
        if (params != null) payload.put("params", params);
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        if (closed || Thread.currentThread().isInterrupted()) throw new IOException("已取消账本同步。");
        HttpURLConnection conn = (HttpURLConnection)endpoint.openConnection();
        pending = conn;
        try {
            if (closed) throw new IOException("已取消账本同步。");
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Accept", "application/json, text/event-stream");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (!version.isEmpty()) conn.setRequestProperty("MCP-Protocol-Version", version);
            if (!session.isEmpty()) conn.setRequestProperty("Mcp-Session-Id", session);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            int status = conn.getResponseCode();
            if (status == 401) throw new Unauthorized();
            if (status == 404 && !session.isEmpty()) throw new ExpiredSession();
            if (status < 200 || status >= 300)
                throw new IOException("投资账本服务返回 HTTP " + status + "，请稍后再试。");
            if (id == 0) return null;
            if ("initialize".equals(method)) {
                String header = conn.getHeaderField("Mcp-Session-Id");
                if (header != null && !header.matches("[!-~]{1,4096}")) throw badData();
                session = header == null ? "" : header;
            }
            try (InputStream stream = conn.getInputStream()) {
                return readResult(stream, conn.getContentType(), id);
            }
        } finally {
            pending = null;
            conn.disconnect();
        }
    }

    private static JSONObject readResult(InputStream stream, String contentType, int id) throws IOException, JSONException {
        String type = (contentType == null ? "" : contentType.split(";", 2)[0]).trim().toLowerCase(Locale.ROOT);
        // Bound reads before the decoder, including a single excessively long line.
        InputStream limited = new FilterInputStream(stream) {
            int total;
            @Override public int read(byte[] bytes, int off, int count) throws IOException {
                int n = super.read(bytes, off, count);
                if (n > 0 && (total += n) > MAX_BODY) throw new IOException("本页账本数据过大。");
                return n;
            }
        };
        BufferedReader reader = new BufferedReader(new InputStreamReader(limited, StandardCharsets.UTF_8));
        if ("application/json".equals(type)) {
            char[] chunk = new char[4096];
            StringBuilder json = new StringBuilder();
            int n;
            while ((n = reader.read(chunk)) != -1) json.append(chunk, 0, n);
            JSONObject result = matchingResult(json.toString(), id);
            if (result != null) return result;
        } else if ("text/event-stream".equals(type)) {
            StringBuilder event = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (event.length() > 0) {
                        JSONObject result = matchingResult(event.toString(), id);
                        if (result != null) return result;
                        event.setLength(0);
                    }
                } else if (line.startsWith("data:")) {
                    int start = line.startsWith("data: ") ? 6 : 5;
                    event.append(line, start, line.length()).append('\n');
                }
            }
        }
        throw new IOException("投资账本未返回完整的查询结果，请重试。");
    }

    private static JSONObject matchingResult(String raw, int expected) throws IOException, JSONException {
        JSONObject msg = new JSONObject(raw);
        if (!"2.0".equals(msg.optString("jsonrpc"))) throw badData();
        if (msg.has("method") || !Integer.toString(expected).equals(msg.optString("id"))) return null;
        if (msg.has("error")) throw new IOException("投资账本未能完成查询，请稍后重试。");
        return msg.getJSONObject("result");
    }

    private static IOException badData() {
        return new IOException("投资账本返回的数据格式异常，未完成本次查询。");
    }

    @Override public void close() {
        closed = true;
        HttpURLConnection active = pending;
        if (active != null) active.disconnect();
    }
}
