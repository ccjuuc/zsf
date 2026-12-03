package cn.jiaoyijiancha.app;

import org.json.JSONObject;
import java.util.Map;

public final class TzzbAuthChecks {
    private static final int PORT = 41783;
    private static final String STATE = "nonce-for-this-device";

    private static Map<String, String> callback(String target, String host) {
        String request = "GET " + target + " HTTP/1.1\r\nHost: " + host + "\r\n\r\n";
        return TzzbAuth.parseCallback(request, PORT, STATE);
    }

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1:" + PORT;
        String good = "/callback?state=" + STATE + "&code=abc%2B123";
        assert "abc+123".equals(callback(good, host).get("code"));
        assert callback(good, "127.0.0.1:40000") == null;
        assert callback(good, "example.com") == null;
        assert callback(good, host + "\r\nHost: " + host) == null;
        assert callback("http://" + host + good, host) == null;
        assert callback(good.replace("/callback", "/elsewhere"), host) == null;
        assert callback(good.replace(STATE, "another-device"), host) == null;
        assert callback(good + "&state=" + STATE, host) == null;
        assert callback(good + "&error=access_denied", host) == null;
        assert callback(good + "&iss=https%3A%2F%2Fother.example%2F", host) == null;
        assert callback(good + "&iss=https%3A%2F%2Ftzzb.10jqka.com.cn%2F", host) != null;
        assert callback("/callback?state=" + STATE + "&error=access_denied", host).containsKey("error");

        JSONObject response = new JSONObject().put("token_type", "Bearer").put("access_token", "current-token")
                .put("expires_in", 3600).put("refresh_token", "rotated-token");
        JSONObject session = TzzbAuth.nextSession(response, "device-client", "old-token", 123);
        assert session.getLong("expires") == 3600123;
        assert "device-client".equals(session.getString("client"));
        assert "rotated-token".equals(session.getString("refresh"));
        response.remove("refresh_token");
        response.remove("expires_in");
        session = TzzbAuth.nextSession(response, "device-client", "old-token", 123);
        assert Long.MAX_VALUE == session.getLong("expires");
        assert "old-token".equals(session.getString("refresh"));
        response.put("refresh_token", JSONObject.NULL);
        assert "".equals(TzzbAuth.nextSession(response, "client", "", 0).getString("refresh"));
        try {
            TzzbAuth.nextSession(response.put("access_token", "a\nb"), "client", "", 0);
            throw new AssertionError("malformed access token");
        } catch (TzzbAuth.Failure expected) { }
        try {
            TzzbAuth.nextSession(response.put("token_type", "other"), "client", "", 0);
            throw new AssertionError("wrong token type");
        } catch (TzzbAuth.Failure expected) { }
    }
}
