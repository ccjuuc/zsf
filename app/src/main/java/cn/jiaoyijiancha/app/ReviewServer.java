package cn.jiaoyijiancha.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** One paired HTTPS origin. The pairing fingerprint authenticates its exact leaf certificate. */
final class ReviewServer {
    private final URL endpoint;
    private final String token;
    private final byte[] fingerprint;

    ReviewServer(String url, String token, String hex) throws Exception {
        URI origin = new URI(url);
        if (!"https".equalsIgnoreCase(origin.getScheme()) || origin.getHost() == null
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                || origin.getRawFragment() != null || origin.getPort() == 0 || origin.getPort() > 65535
                || !(origin.getRawPath().isEmpty() || origin.getRawPath().equals("/"))
                || !token.matches("[A-Za-z0-9._~-]{16,256}") || !hex.matches("[a-fA-F0-9]{64}")) {
            throw new IllegalArgumentException("配对信息无效");
        }
        this.endpoint = origin.resolve("/v1/review").toURL();
        this.token = token;
        fingerprint = new byte[32];
        for (int i = 0; i < fingerprint.length; i++) {
            fingerprint[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
    }

    private static boolean matches(byte[] fingerprint, X509Certificate cert) throws GeneralSecurityException {
        return MessageDigest.isEqual(fingerprint, MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    }

    private SSLContext pinnedContext() throws GeneralSecurityException {
        X509TrustManager pinned = new X509TrustManager() {
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("服务器未提供证书");
                chain[0].checkValidity();
                try {
                    if (matches(fingerprint, chain[0])) return;
                } catch (GeneralSecurityException e) {
                    throw new CertificateException(e);
                }
                throw new CertificateException("服务器证书与配对信息不符");
            }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("仅支持验证服务器");
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {pinned}, null);
        return context;
    }

    static final class Reply {
        final int status;
        final String body;
        Reply(int status, String body) { this.status = status; this.body = body; }
    }

    final class Request {
        private volatile HttpsURLConnection connection;
        private volatile boolean cancelled;

        void cancel() {
            cancelled = true;
            HttpsURLConnection active = connection;
            if (active != null) active.disconnect();
        }

        Reply post(byte[] payload) throws IOException, GeneralSecurityException {
            HttpsURLConnection http = (HttpsURLConnection) endpoint.openConnection(Proxy.NO_PROXY);
            connection = http;
            try {
                if (cancelled) throw new InterruptedIOException();
                http.setSSLSocketFactory(pinnedContext().getSocketFactory());
                http.setHostnameVerifier((host, session) -> {
                    if (!endpoint.getHost().equalsIgnoreCase(host)) return false;
                    try {
                        return matches(fingerprint, (X509Certificate) session.getPeerCertificates()[0]);
                    } catch (Exception e) {
                        return false;
                    }
                });
                http.setConnectTimeout(8_000);
                http.setReadTimeout(180_000);
                http.setInstanceFollowRedirects(false);
                http.setUseCaches(false);
                http.setRequestMethod("POST");
                http.setDoOutput(true);
                http.setRequestProperty("Authorization", "Bearer " + token);
                http.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                http.setRequestProperty("Accept", "application/json");
                http.setFixedLengthStreamingMode(payload.length);
                if (cancelled) throw new InterruptedIOException();
                try (OutputStream out = http.getOutputStream()) {
                    if (cancelled) throw new InterruptedIOException();
                    out.write(payload);
                }
                int status = http.getResponseCode();
                if (status >= 300 && status < 400) return new Reply(status, "");
                try (InputStream in = status < 400 ? http.getInputStream() : http.getErrorStream()) {
                    if (in == null) return new Reply(status, "");
                    ByteArrayOutputStream result = new ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        if (cancelled) throw new InterruptedIOException();
                        if (result.size() + count > 128 * 1024) throw new IOException("回复过长");
                        result.write(buffer, 0, count);
                    }
                    return new Reply(status, new String(result.toByteArray(), StandardCharsets.UTF_8));
                }
            } finally {
                http.disconnect();
                connection = null;
            }
        }
    }
}
