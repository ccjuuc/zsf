package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.Set;

/** Validates the exact sector/stock pair shared by the radar, order checks and notifications. */
final class ReboundCandidates {
    static final String HOLD = "本轮尚未核实该股属于前期回撤、领先大盘企稳的行业，并在该行业样本中量价领先。";
    private ReboundCandidates() {}

    static boolean sector(JSONObject radar, JSONObject group) {
        if (radar == null || group == null || !"rebound".equals(radar.optString("state"))
                || !radar.optBoolean("live") || !radar.optBoolean("alertable") || radar.optInt("reboundRuleVersion") != 4
                || !group.optString("code").matches("BK[0-9]{4,6}") || !group.optBoolean("earlyStabilized")) return false;
        long before = group.optLong("stabilizedAtMs"), market = radar.optLong("marketConfirmedAtMs");
        long at = TradeTiming.timestamp(radar.optString("asOf"));
        if (!(before > 0 && before < market && market == group.optLong("marketConfirmedAtMs") && market <= at && at < radar.optLong("validUntilMs")
                && formation(group, at))) return false;
        JSONObject participation = group.optJSONObject("participation");
        if (!BoardParticipation.qualified(participation) || !group.optString("code").equals(participation.optString("sectorCode"))
                || participation.optLong("asOfMs") != at || participation.optLong("confirmationAsOfMs") != market - 60000
                || participation.optLong("validUntilMs") < radar.optLong("validUntilMs")) return false;
        if (!recovery(group.optJSONObject("recovery"),group.optString("code"),"399317",at)) return false;
        String today = radar.optString("asOf").substring(0, 10), stabilized = PhoneMarket.iso(before);
        if (!PhoneMarket.iso(market).startsWith(today)) return false;
        return "intraday".equals(group.optString("stabilizationFrame")) && stabilized.startsWith(today)
                || "priorClose".equals(group.optString("stabilizationFrame")) && stabilized.equals(PhoneMarket.lastCompletedDay(at) + "T15:00:00+08:00");
    }

    private static boolean formation(JSONObject group, long at) {
        String frame = group.optString("formationFrame"), from = group.optString("formationFrom"), through = group.optString("priorThrough");
        if (!("window20".equals(frame) || "fromHigh".equals(frame)) || !PhoneMarket.lastCompletedDay(at).equals(through) || from.compareTo(through) >= 0) return false;
        long close = TradeTiming.timestamp(from + "T15:00:00+08:00");
        if (close <= 0 || !from.equals(PhoneMarket.lastCompletedDay(close))) return false;
        double sector = group.optDouble("formationSectorPct"), benchmark = group.optDouble("formationBenchmarkPct");
        // Both returns were rounded to two decimals for the radar snapshot.
        return sector > -100 && sector <= -5 && benchmark > -100 && !Double.isInfinite(benchmark) && benchmark - sector + 0.011 >= 2;
    }

    static boolean leader(JSONObject radar, JSONObject stock) {
        if (radar == null || stock == null || !stock.optString("code").matches("[0-9]{6}") || !stock.optBoolean("leaderQualified")
                || !ReboundLeaders.qualified(stock.optJSONObject("leaderEvidence")) || !ReboundLeaders.validTurnover(stock.optJSONObject("leaderEvidence"))) return false;
        JSONObject group = board(radar,stock);
        if (group==null || !recovery(stock.optJSONObject("recovery"),stock.optString("code"),group.optString("code"),TradeTiming.timestamp(radar.optString("asOf")))) return false;
        JSONObject member=stock.optJSONObject("recovery");
        return !member.optBoolean("available") || OrderComparison.sameWindow(group.optJSONObject("recovery"),member);
    }

    private static boolean recovery(JSONObject evidence,String subject,String reference,long at) {
        if(evidence==null || !(evidence.opt("available") instanceof Boolean)) return false;
        if(!evidence.optBoolean("available")) return !evidence.optString("reason").trim().isEmpty()
                && (!evidence.has("subjectCode") || subject.equals(evidence.optString("subjectCode")))
                && (!evidence.has("referenceCode") || reference.equals(evidence.optString("referenceCode")))
                && (!evidence.has("marketCode") || "399317".equals(evidence.optString("marketCode")));
        return OrderComparison.pair(evidence,subject,reference) && "399317".equals(evidence.optString("marketCode"))
                && Math.abs(evidence.optLong("asOfMs")-at)<180000 && Math.abs(evidence.optLong("referenceAsOfMs")-at)<180000;
    }

    static JSONObject board(JSONObject radar, JSONObject stock) {
        JSONArray groups = radar.optJSONArray("sectors");
        for (int i = 0; groups != null && i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group != null && stock.optString("sectorCode").equals(group.optString("code")) && sector(radar, group)) return group;
        }
        return null;
    }

    /** Radar order is the native strategy order. Keep an exact match and at most two other distinct leaders. */
    static JSONArray picks(JSONObject radar, String code, boolean includeMatch) {
        JSONArray stocks = radar.optJSONArray("stocks"), picks = new JSONArray();
        Set<String> seen = new HashSet<>();
        int others = 0;
        for (int i = 0; stocks != null && i < stocks.length(); i++) {
            JSONObject stock = stocks.optJSONObject(i);
            if (!leader(radar,stock) || stock.optString("name").isEmpty()) continue;
            String symbol = stock.optString("code");
            boolean match = symbol.equals(code);
            if ((match && !includeMatch) || (!match && others >= 2) || !seen.add(symbol)) continue;
            if (!match) others++;
            picks.put(stock);
        }
        return picks;
    }

    static JSONObject rotation(JSONObject radar, JSONObject order) throws JSONException {
        if (!missing(radar,order)) return null;
        JSONArray candidates = picks(radar,order.optString("code"),false), names = new JSONArray();
        StringBuilder labels = new StringBuilder();
        long expires = radar.optLong("validUntilMs");
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject stock = candidates.getJSONObject(i), group = board(radar,stock);
            String code = stock.getString("code"), name = stock.optString("name"), sector = group.optString("name");
            if (name.isEmpty() || sector.isEmpty()) continue;
            expires = Math.min(expires, Math.min(group.optLong("validUntilMs",expires),stock.optLong("validUntilMs",expires)));
            expires = Math.min(expires, stock.getJSONObject("leaderEvidence").optLong("validUntilMs",expires));
            names.put(new JSONObject().put("code",code).put("name",name).put("sectorCode",group.getString("code")).put("sector",sector));
            if (labels.length() > 0) labels.append("；其次 ");
            labels.append(sector).append("的").append(name).append("（").append(code).append("）");
        }
        String summary = names.length() == 0 ? "本轮暂无符合条件的替代股，等待下一次扫描。"
                : "替代标的首选" + labels + "。按替代股的现价重新核对入场时机、可用资金和风险预算。";
        double held = order.optDouble("heldShares"), value = order.optDouble("holding"), percent = order.optDouble("holdingPct"),
                sellable = order.optDouble("sellableShares");
        boolean positive = held > 0 || value > 0 || percent > 0 || sellable > 0, zero = held == 0 || value == 0;
        String holdingPlan;
        if (positive && !zero) {
            if (sellable == 0) holdingPlan = "当前持有原股，可卖为 0 股。暂不加仓，待可卖后结合原退出条件评估换出。";
            else holdingPlan = "当前持有原股，暂不加仓。先核对原退出条件" + (sellable > 0 ? "和已知可卖 " + (long)sellable + " 股"
                    : "及券商可卖股数") + "，条件满足时再评估换出。";
        } else if (zero && !positive) {
            holdingPlan = "当前未持有原股，放弃这笔买单。";
        } else {
            holdingPlan = "若未持有，放弃原买单；若已持有，暂停加仓，核对原退出条件和可卖股数后评估换出。";
        }
        return new JSONObject().put("alternatives",names).put("summary",summary).put("holdingPlan",holdingPlan)
                .put("holdingState",positive && !zero ? "held" : zero && !positive ? "flat" : "unknown")
                .put("validUntilMs",expires);
    }

    static String title(JSONObject rotation) throws JSONException {
        if (rotation.getJSONArray("alternatives").length() == 0) return "暂停原买单，等待替代标的";
        return "held".equals(rotation.optString("holdingState")) ? "暂停加仓，评估换仓" : "暂停原买单，优先改选标的";
    }

    static boolean missing(JSONObject radar, JSONObject order) {
        if (radar == null || order == null || !"买入".equals(order.optString("side")) || !"rebound".equals(radar.optString("state"))) return false;
        String code = order.optString("code");
        JSONArray stocks = radar.optJSONArray("stocks");
        for (int i = 0; stocks != null && i < stocks.length(); i++) {
            JSONObject stock = stocks.optJSONObject(i);
            if (stock != null && code.equals(stock.optString("code")) && leader(radar, stock)) return false;
        }
        return true;
    }
}
