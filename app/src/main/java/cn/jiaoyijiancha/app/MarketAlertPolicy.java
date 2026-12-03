package cn.jiaoyijiancha.app;

import java.util.Calendar;
import java.util.TimeZone;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

final class MarketAlertPolicy {
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static final String LEADERS_NOTIFIED = "reboundWithLeaders";

    private MarketAlertPolicy() {}

    static boolean duringTrading(long now) {
        Calendar day = Calendar.getInstance(SHANGHAI);
        day.setTimeInMillis(now);
        PhoneMarket.Phase phase = PhoneMarket.phase(PhoneMarket.minutes(day));
        return PhoneMarket.session(day) && (phase == PhoneMarket.Phase.MORNING || phase == PhoneMarket.Phase.AFTERNOON);
    }

    static long quoteTime(JSONObject snapshot) {
        return TradeTiming.timestamp(snapshot.optString("asOf"));
    }

    // Only a later, reliable neutral sample can re-arm another alert for the same signal.
    static String observedState(JSONObject snapshot, long stamp, long previousStamp, long now) {
        if (stamp <= previousStamp || !snapshot.optBoolean("live") || !snapshot.has("validUntilMs")
                || TradeTiming.expiredRadar(snapshot, now)) return "";
        String state = snapshot.optString("state");
        if ("watch".equals(state)) return state;
        return snapshot.optBoolean("alertable") && ("risk".equals(state) || "rebound".equals(state)) ? state : "";
    }

    static String notificationState(String state, JSONObject snapshot, String previous, long stamp, long previousStamp) {
        if (!"rebound".equals(state)) return state;
        if (LEADERS_NOTIFIED.equals(previous) && sameDay(stamp,previousStamp)) return previous;
        JSONArray stocks = snapshot.optJSONArray("stocks");
        for (int i = 0; stocks != null && i < stocks.length(); i++) {
            if (ReboundCandidates.leader(snapshot, stocks.optJSONObject(i))) return LEADERS_NOTIFIED;
        }
        return state;
    }

    private static boolean sameDay(long stamp, long previousStamp) {
        return PhoneMarket.iso(stamp).substring(0, 10).equals(PhoneMarket.iso(previousStamp).substring(0, 10));
    }

    static boolean shouldNotify(String next, String previous, long stamp, long previousStamp) {
        if (!"risk".equals(next) && !"rebound".equals(next) && !LEADERS_NOTIFIED.equals(next)) return false;
        return !next.equals(previous) || !sameDay(stamp,previousStamp);
    }

    static long expiresAt(JSONObject snapshot, long stamp) {
        Calendar close = Calendar.getInstance(SHANGHAI);
        close.setTimeInMillis(stamp);
        boolean morning = PhoneMarket.phase(PhoneMarket.minutes(close)) == PhoneMarket.Phase.MORNING;
        close.set(Calendar.HOUR_OF_DAY, morning ? 11 : 14);
        close.set(Calendar.MINUTE, morning ? 30 : 57);
        close.set(Calendar.SECOND, 0);
        close.set(Calendar.MILLISECOND, 0);
        return Math.min(close.getTimeInMillis(), Math.min(stamp + 180000L, snapshot.optLong("validUntilMs")));
    }

    static String notificationText(JSONObject snapshot) {
        String clock = snapshot.optString("asOf").substring(11, 16);
        if ("risk".equals(snapshot.optString("state"))) return clock + " 暂停新增，优先复核触发退出条件或持续弱于板块的持仓。";
        Set<String> sectors = new LinkedHashSet<>(), boardCodes = new LinkedHashSet<>(), candidates = new LinkedHashSet<>();
        JSONArray groups = snapshot.optJSONArray("sectors"), stocks = snapshot.optJSONArray("stocks");
        for (int i = 0; groups != null && i < groups.length() && sectors.size() < 2; i++) {
            JSONObject group = groups.optJSONObject(i);
            if (!ReboundCandidates.sector(snapshot, group) || group.optString("name").isEmpty()) continue;
            sectors.add(group.optString("name"));
            boardCodes.add(group.optString("code"));
        }
        for (int i = 0; stocks != null && i < stocks.length() && candidates.size() < 2; i++) {
            JSONObject stock = stocks.optJSONObject(i);
            if (!ReboundCandidates.leader(snapshot, stock) || !boardCodes.contains(stock.optString("sectorCode"))) continue;
            String code = stock.optString("code"), name = stock.optString("name");
            if (code.matches("[0-9]{6}") && !name.isEmpty()) candidates.add(name + " " + code);
        }
        String boards = sectors.isEmpty() ? "本轮暂无合格板块。" : "观察板块 " + list(sectors) + "。";
        String names = candidates.isEmpty() ? "本轮暂无合格个股。" : "观察个股 " + list(candidates) + "。";
        return clock + " " + boards + names;
    }

    private static String list(Set<String> entries) {
        StringBuilder names = new StringBuilder();
        for (String entry : entries) {
            if (names.length() > 0) names.append("、");
            names.append(entry);
        }
        return names.toString();
    }
}
