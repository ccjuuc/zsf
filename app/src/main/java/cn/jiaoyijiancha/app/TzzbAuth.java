package cn.jiaoyijiancha.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;

/** The investment ledger is authorized by the device's browser. Its tokens stay in native code. */
final class TzzbAuth {
    private static final String ORIGIN = "https://tzzb.10jqka.com.cn";
    private static final String RESOURCE = ORIGIN + "/mcp";
    private static final String ALIAS = "tzzb-device-session-v1";
    private static final Object STORE_LOCK = new Object();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SharedPreferences prefs;
    private ServerSocket pending;

    interface Browser { void open(String url) throws Exception; }

    /** Only locally authored messages from this class are safe to show in the WebView. */
    static class Failure extends IOException {
        private Failure(String safeMessage) { super(safeMessage); }
    }

    TzzbAuth(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences("tzzb_oauth", Context.MODE_PRIVATE);
    }

    boolean hasSession() { return prefs.contains("session"); }

    void login(Browser browser) throws Exception {
        try (ServerSocket listener = new ServerSocket()) {
            listener.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0), 4);
            synchronized (this) {
                if (pending != null) throw new Failure("手机正在等待投资账本授权。");
                pending = listener;
            }
            try {
                String redirect = "http://127.0.0.1:" + listener.getLocalPort() + "/callback";
                String state = secret(), verifier = secret();
                JSONObject registered = post("/oauth2/register", "application/json",
                        new JSONObject().put("client_name", "择时笺")
                                .put("redirect_uris", new JSONArray().put(redirect))
                                .put("grant_types", new JSONArray().put("authorization_code").put("refresh_token"))
                                .put("response_types", new JSONArray().put("code"))
                                .put("token_endpoint_auth_method", "none").toString());
                String client = required(registered, "client_id");
                if (!"none".equals(registered.optString("token_endpoint_auth_method")))
                    throw new Failure("同花顺当前未接受手机公开客户端授权。");
                String challenge = url64(MessageDigest.getInstance("SHA-256")
                        .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
                String url = ORIGIN + "/oauth2/authorize?" + form("response_type", "code",
                        "client_id", client, "redirect_uri", redirect, "scope", "tools.read",
                        "resource", RESOURCE, "state", state, "code_challenge_method", "S256",
                        "code_challenge", challenge);
                ensurePending(listener);
                try { browser.open(url); }
                catch (Exception e) { throw new Failure("未能打开手机浏览器，请检查默认浏览器后重新连接。"); }
                String code = waitForCode(listener, state);
                ensurePending(listener);
                JSONObject response = token("grant_type", "authorization_code", "client_id", client,
                        "redirect_uri", redirect, "code", code, "code_verifier", verifier, "resource", RESOURCE);
                JSONObject session = nextSession(response, client, "", System.currentTimeMillis());
                synchronized (STORE_LOCK) {
                    synchronized (this) {
                        ensurePending(listener);
                        save(session);
                    }
                }
            } finally {
                synchronized (this) { if (pending == listener) pending = null; }
            }
        } catch (Failure e) { throw e; }
        catch (Exception e) { throw new Failure("未能建立本机投资账本授权回调，请重新连接。"); }
    }

    private synchronized void ensurePending(ServerSocket listener) throws IOException {
        if (pending != listener || Thread.currentThread().isInterrupted()) throw new Failure("已取消投资账本授权。");
    }

    synchronized void cancelLogin() {
        if (pending != null) {
            try { pending.close(); } catch (IOException ignored) { }
            pending = null;
        }
    }

    /** Disconnect this device only. An in-flight authorization cannot restore a forgotten token. */
    void disconnect() throws IOException {
        cancelLogin();
        synchronized (STORE_LOCK) {
            try {
                if (!prefs.edit().clear().commit()) throw new IOException();
                keyStore().deleteEntry(ALIAS);
            } catch (Exception e) { throw new Failure("未能完全清除本机投资账本授权，请解锁手机后重试。"); }
        }
    }

    String accessToken() throws Exception { return currentToken(null); }

    String refreshAfterUnauthorized(String rejectedToken) throws Exception {
        if (rejectedToken == null || rejectedToken.isEmpty()) throw new Failure("请重新连接投资账本。");
        return currentToken(rejectedToken);
    }

    private String currentToken(String rejected) throws Exception {
        synchronized (STORE_LOCK) {
            JSONObject session = load();
            String access = required(session, "access");
            if (!access.equals(rejected) && session.optLong("expires") > System.currentTimeMillis() + 15000) return access;
            String refresh = session.optString("refresh"), client = required(session, "client");
            if (refresh.isEmpty()) throw expired();
            JSONObject response;
            try {
                response = token("grant_type", "refresh_token", "refresh_token", refresh,
                        "client_id", client, "resource", RESOURCE);
            } catch (OAuthError e) {
                if ("invalid_grant".equals(e.code) || "invalid_client".equals(e.code)) throw expired();
                throw e;
            }
            JSONObject next = nextSession(response, client, refresh, System.currentTimeMillis());
            save(next);
            return required(next, "access");
        }
    }

    private IOException expired() {
        if (!prefs.edit().remove("session").commit()) return new Failure("未能清除过期的投资账本授权，请重新连接。");
        return new Failure("同花顺授权已到期，请重新连接投资账本。");
    }

    static JSONObject nextSession(JSONObject response, String client, String priorRefresh, long now) throws Exception {
        if (!"bearer".equalsIgnoreCase(required(response, "token_type"))) throw new Failure("投资账本返回了不支持的授权类型。");
        String access = required(response, "access_token");
        if (access.matches("(?s).*\\s.*")) throw new Failure("投资账本返回了异常的登录凭据。");
        String refresh = response.optString("refresh_token", "");
        long lifetime = response.optLong("expires_in", -1);
        // When the server omits a lifetime, its first HTTP 401 triggers refresh.
        long expires = lifetime < 0 || lifetime > (Long.MAX_VALUE - now) / 1000
                ? Long.MAX_VALUE : now + lifetime * 1000;
        return new JSONObject().put("client", client).put("access", access)
                .put("refresh", refresh.isEmpty() || response.isNull("refresh_token") ? priorRefresh : refresh)
                .put("expires", expires);
    }

    private static String secret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return url64(bytes);
    }

    private static String url64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String form(String... pairs) throws IOException {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            if (out.length() > 0) out.append('&');
            out.append(pairs[i]).append('=').append(URLEncoder.encode(pairs[i + 1], "UTF-8"));
        }
        return out.toString();
    }

    private static String required(JSONObject json, String name) throws IOException {
        Object value = json.opt(name);
        if (!(value instanceof String) || ((String) value).trim().isEmpty())
            throw new Failure("投资账本返回的授权数据不完整。");
        return (String) value;
    }

    private static final class OAuthError extends Failure {
        final String code;
        OAuthError(int status, String code) {
            super("投资账本授权服务返回 HTTP " + status + "，请稍后重试。");
            this.code = code;
        }
    }

    private static JSONObject token(String... pairs) throws IOException {
        return post("/oauth2/token", "application/x-www-form-urlencoded", form(pairs));
    }

    private static JSONObject post(String path, String type, String body) throws IOException {
        HttpsURLConnection http = (HttpsURLConnection) new URL(ORIGIN + path).openConnection();
        try {
            http.setRequestMethod("POST");
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(14000);
            http.setReadTimeout(20000);
            http.setUseCaches(false);
            http.setDoOutput(true);
            http.setRequestProperty("Accept", "application/json");
            http.setRequestProperty("Content-Type", type + "; charset=utf-8");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            http.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream stream = http.getOutputStream()) { stream.write(bytes); }
            int status = http.getResponseCode();
            boolean ok = status >= 200 && status < 300;
            try (InputStream stream = ok ? http.getInputStream() : http.getErrorStream()) {
                JSONObject json = new JSONObject();
                if (stream != null) {
                    try { json = new JSONObject(MonthlyLinkageDownload.read(stream, 65536)); }
                    catch (JSONException e) { if (ok) throw new Failure("授权响应格式异常。"); }
                }
                if (!ok) throw new OAuthError(status, json.optString("error"));
                return json;
            }
        } catch (Failure e) { throw e; }
        catch (IOException e) { throw new Failure("手机未能读取同花顺授权服务，请检查网络或代理后重试。"); }
        finally { http.disconnect(); }
    }

    private String waitForCode(ServerSocket listener, String state) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        listener.setSoTimeout(1200);
        while (System.nanoTime() < deadline) {
            ensurePending(listener);
            try (Socket socket = listener.accept()) {
                socket.setSoTimeout(1500);
                Map<String, String> callback = readCallback(socket, listener.getLocalPort(), state);
                if (callback == null) {
                    reply(socket, false, "此地址仅用于投资账本授权回调。");
                    continue;
                }
                if (callback.containsKey("error")) {
                    reply(socket, true, "授权未完成，可返回择时笺重新连接。");
                    throw new Failure("同花顺未完成本次授权，可重新连接。");
                }
                reply(socket, true, "已收到同花顺授权，请返回择时笺选择账本。");
                return callback.get("code");
            } catch (SocketTimeoutException ignored) { }
            catch (Failure e) { throw e; }
            catch (IOException e) {
                ensurePending(listener);
                if (listener.isClosed()) throw new Failure("本机授权回调已关闭，请重新连接。");
                // A speculative browser connection can close before sending a request.
            }
        }
        throw new Failure("等待同花顺授权已超时，请重新连接。");
    }

    private static Map<String, String> readCallback(Socket socket, int port, String state) throws IOException {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        int suffix = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        InputStream input = new java.io.BufferedInputStream(socket.getInputStream());
        while (header.size() < 16384 && System.nanoTime() < deadline) {
            int b = input.read();
            if (b == -1) return null;
            header.write(b);
            suffix = suffix << 8 | b;
            if (suffix == 0x0d0a0d0a) return parseCallback(header.toString("US-ASCII"), port, state);
        }
        return null;
    }

    static Map<String, String> parseCallback(String header, int port, String expectedState) {
        String[] lines = header.split("\r\n");
        if (lines.length < 2) return null;
        String[] request = lines[0].split(" ");
        if (request.length != 3 || !"GET".equals(request[0]) || !request[2].startsWith("HTTP/1.")) return null;
        boolean hostSeen = false;
        for (int i = 1; i < lines.length; i++) {
            if (!lines[i].regionMatches(true, 0, "Host:", 0, 5)) continue;
            if (hostSeen || !("127.0.0.1:" + port).equals(lines[i].substring(5).trim())) return null;
            hostSeen = true;
        }
        if (!hostSeen) return null;
        try {
            URI target = new URI(request[1]);
            if (target.isAbsolute() || target.getRawAuthority() != null || target.getRawFragment() != null
                    || !"/callback".equals(target.getRawPath()) || target.getRawQuery() == null) return null;
            Map<String, String> values = new HashMap<>();
            for (String pair : target.getRawQuery().split("&")) {
                String[] halves = pair.split("=", 2);
                if (halves.length != 2) return null;
                if (values.put(URLDecoder.decode(halves[0], "UTF-8"), URLDecoder.decode(halves[1], "UTF-8")) != null) return null;
            }
            if (!expectedState.equals(values.get("state")) || values.containsKey("iss") && !(ORIGIN + "/").equals(values.get("iss"))) return null;
            String code = values.get("code"), error = values.get("error");
            if (code != null && error != null || (code == null || code.isEmpty()) && (error == null || error.isEmpty())) return null;
            return values;
        } catch (Exception ignored) { return null; }
    }

    private static void reply(Socket socket, boolean ok, String message) {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + (ok ? "200 OK" : "400 Bad Request")
                + "\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store\r\n"
                + "Referrer-Policy: no-referrer\r\nConnection: close\r\nContent-Length: " + bytes.length + "\r\n\r\n";
        try {
            OutputStream out = socket.getOutputStream();
            out.write(header.getBytes(StandardCharsets.US_ASCII));
            out.write(bytes);
            out.flush();
        } catch (IOException ignored) { }
    }

    private static KeyStore keyStore() throws Exception {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        return keys;
    }

    private void save(JSONObject session) throws IOException {
        byte[] plain = session.toString().getBytes(StandardCharsets.UTF_8);
        try {
            SecretKey key = (SecretKey) keyStore().getKey(ALIAS, null);
            if (key == null) {
                KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256).build());
                key = generator.generateKey();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            String sealed = url64(cipher.getIV()) + "." + url64(cipher.doFinal(plain));
            if (!prefs.edit().putString("session", sealed).commit()) throw new IOException();
        } catch (Exception e) { throw new Failure("未能用手机密钥库保存投资账本授权，请解锁手机后重试。"); }
        finally { Arrays.fill(plain, (byte) 0); }
    }

    private JSONObject load() throws IOException {
        String sealed = prefs.getString("session", null);
        if (sealed == null) throw new Failure("请先在手机上连接同花顺投资账本。");
        try {
            String[] parts = sealed.split("\\.", -1);
            if (parts.length != 2) throw new IOException();
            byte[] iv = Base64.decode(parts[0], Base64.URL_SAFE);
            if (iv.length != 12) throw new IOException();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(ALIAS, null), new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(Base64.decode(parts[1], Base64.URL_SAFE));
            try { return new JSONObject(new String(plain, StandardCharsets.UTF_8)); }
            finally { Arrays.fill(plain, (byte) 0); }
        } catch (Exception e) { throw new Failure("无法读取本机投资账本授权，请解锁手机，或断开后重新连接。"); }
    }
}
