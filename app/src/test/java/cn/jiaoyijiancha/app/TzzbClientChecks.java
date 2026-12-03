package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class TzzbClientChecks {
    private static void check(boolean passed) { if (!passed) throw new AssertionError(); }

    private static JSONObject page(int p, int size, int max, JSONArray rows) throws Exception {
        return new JSONObject().put("page", "" + p).put("count", "" + size).put("maxPage", "" + max).put("list", rows);
    }

    private static JSONObject accounts() throws Exception {
        JSONObject manual = new JSONObject().put("param", "manualId").put("name", "我的手工本").put("id", "sampleAAA");
        JSONObject broker = new JSONObject().put("param", "fundKey").put("name", "我的证券账户").put("id", "sampleAAA")
                .put("lastSyncTime", JSONObject.NULL);
        return new JSONObject().put("fund_key", new JSONArray().put(broker)).put("manual_id", new JSONArray().put(manual))
                .put("rzrq_fund_key", new JSONArray()).put("fund_id", new JSONArray().put("不支持的资产类别"));
    }

    private static final class Server extends URLStreamHandler {
        final List<String> methods = new ArrayList<>();
        int attempts;
        int toolStatus = 200;
        String mode = "";
        JSONObject args;

        @Override protected URLConnection openConnection(URL url) {
            return new HttpURLConnection(url) {
                final ByteArrayOutputStream sent = new ByteArrayOutputStream();
                String text = "", mime = "application/json", newSession;
                int status;

                @Override public void connect() { }
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public OutputStream getOutputStream() { return sent; }
                @Override public String getHeaderField(String key) { return newSession; }
                @Override public String getContentType() { return mime; }
                @Override public InputStream getInputStream() {
                    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
                }
                @Override public int getResponseCode() {
                    try {
                        check(!getInstanceFollowRedirects() && "POST".equals(getRequestMethod()));
                        check("Bearer test-token".equals(getRequestProperty("Authorization")));
                        JSONObject req = new JSONObject(sent.toString("UTF-8"));
                        String method = req.getString("method");
                        methods.add(method);
                        status = 200;
                        JSONObject answer = new JSONObject().put("jsonrpc", "2.0").put("id", req.opt("id"));
                        if ("initialize".equals(method)) {
                            check(getRequestProperty("Mcp-Session-Id") == null);
                            newSession = "session-" + ++attempts;
                            text = answer.put("result", new JSONObject().put("protocolVersion", "2025-06-18")).toString();
                        } else {
                            check(("session-" + attempts).equals(getRequestProperty("Mcp-Session-Id")));
                            check("2025-06-18".equals(getRequestProperty("MCP-Protocol-Version")));
                            if ("notifications/initialized".equals(method)) return 202;
                            check("tools/call".equals(method));
                            JSONObject params = req.getJSONObject("params");
                            args = params.getJSONObject("arguments");
                            if ("once404".equals(mode)) {
                                mode = "";
                                return 404;
                            }
                            JSONObject result = new JSONObject();
                            if ("promptAccountSelection".equals(params.getString("name"))) {
                                check("all".equals(args.getString("scope")));
                                JSONObject choices = accounts();
                                if ("badGroup".equals(mode))
                                    choices.getJSONArray("fund_key").getJSONObject(0).put("param", "manualId");
                                result.put("content", new JSONArray().put(new JSONObject().put("type", "text")
                                        .put("text", choices.toString())));
                            } else {
                                check("queryMoneyHistory".equals(params.getString("name")));
                                check(args.length() == 7);
                                JSONObject fill = new JSONObject().put("entryDate", "2026-01-19").put("opName", "买入");
                                result.put("structuredContent", page(1, 2, 1, new JSONArray().put(fill).put(fill)));
                            }
                            if ("toolError".equals(mode)) result.put("isError", true);
                            if ("jsonRpcError".equals(mode)) answer.put("error", new JSONObject().put("code", -32000));
                            else answer.put("result", result);
                            mime = "text/event-stream; charset=UTF-8";
                            text = ": comment\n\nid: 2\nevent: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n"
                                    + "event: message\ndata: " + answer.toString().replaceFirst(",", ",\ndata: ") + "\n\n";
                            if ("truncated".equals(mode)) text = text.trim();
                            status = toolStatus;
                        }
                        return status;
                    } catch (Exception e) { throw new AssertionError(e); }
                }
            };
        }
    }

    public static void main(String[] args) throws Exception {
        Server server = new Server();
        URL endpoint = new URL(null, "https://test.invalid/mcp", server);
        TzzbClient client = new TzzbClient("test-token", endpoint);
        List<TzzbClient.Account> choices = client.accounts();
        check(choices.size() == 2 && choices.get(0).type.equals("fundKey") && choices.get(0).lastSyncTime.isEmpty());
        check(choices.get(1).name.equals("我的手工本"));
        check(choices.get(1).key.matches("[a-f0-9]{64}") && !choices.get(0).key.equals(choices.get(1).key));
        server.mode = "once404";
        TzzbClient.Page history = client.history(choices.get(1), "19901219", "20260119", 1, 2);
        check(history.rows.length() == 2 && history.count == 2 && history.maxPage == 1);
        check(server.attempts == 2 && server.args.getString("manualId").equals("sampleAAA"));
        check("".equals(server.args.getString("fundKey")) && "".equals(server.args.getString("rzrqFundKey")));
        check("19901219".equals(server.args.getString("startDate")) && "2".equals(server.args.get("count")));
        client.history(choices.get(0), "20260119", "20260119", 1, 2);
        check("".equals(server.args.getString("manualId")) && "sampleAAA".equals(server.args.getString("fundKey")));
        server.toolStatus = 401;
        try { client.accounts(); throw new AssertionError(); } catch (TzzbClient.Unauthorized expected) { }
        server.toolStatus = 200;
        for (String mode : new String[]{"truncated", "badGroup", "jsonRpcError", "toolError"}) {
            server.mode = mode;
            try { client.accounts(); throw new AssertionError(mode); } catch (IOException expected) { }
        }
        client.close();
        server.mode = "";
        try { client.accounts(); throw new AssertionError(); } catch (IOException expected) { }
        TzzbClient.Page empty = TzzbClient.parsePage(page(0, 0, 0, new JSONArray()), 1, 200);
        check(empty.maxPage == 0 && empty.rows.length() == 0);
        JSONArray one = new JSONArray().put(new JSONObject());
        for (JSONObject invalid : new JSONObject[]{page(0, 0, 0, new JSONArray()), page(2, 2, 3, one),
                page(2, 1, 2, one), page(1, 2, 2, one), page(2, 2, 1, one),
                page(2, 2, 2, new JSONArray()), page(2, 2, 2, new JSONArray().put("bad"))}) {
            try { TzzbClient.parsePage(invalid, 2, 2); throw new AssertionError(); } catch (IOException expected) { }
        }
        check(TzzbClient.parsePage(page(2, 2, 2, one), 2, 2).rows.length() == 1);
        System.out.println("TzzbClientChecks passed");
    }
}
