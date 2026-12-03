package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Cross-check the existing, limited trade sample against the sector's actual returned member codes. */
final class SectorBuyingPattern {
    private SectorBuyingPattern() {}

    private static BigDecimal buyAmount(JSONObject fill) {
        double price = fill.optDouble("price"), quantity = fill.optDouble("quantity");
        if (!(price > 0 && price <= 10000000 && quantity > 0 && quantity <= Integer.MAX_VALUE)
                || quantity != Math.rint(quantity)) return null;
        return BigDecimal.valueOf(price).multiply(BigDecimal.valueOf((long) quantity));
    }

    private static String yuan(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static Set<String> recentSessions(long now) {
        Set<String> sessions = new HashSet<>();
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(now);
        while (sessions.size() < 5) {
            if (PhoneMarket.session(day)) sessions.add(PhoneMarket.iso(day.getTimeInMillis()).substring(0, 10));
            day.add(Calendar.DAY_OF_MONTH, -1);
        }
        return sessions;
    }

    private static boolean recentBuy(JSONObject fill, Set<String> sessions, String today, String time) {
        if (fill == null || !"买入".equals(fill.optString("side"))) return false;
        String date = fill.optString("date"), when = fill.optString("time");
        return sessions.contains(date) && (!today.equals(date)
                || when.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\\.[0-9]{1,3})?") && when.compareTo(time) <= 0);
    }

    /** Verified incoming buy fills only; dates are not a current holdings ledger. */
    static Map<String, String> recentBrokerBuys(JSONObject history, long now) {
        Map<String, String> dates = new LinkedHashMap<>();
        if (history == null || history.optBoolean("hasReversals")) return dates;
        String source = history.optString("source");
        if (!HistoryLedger.BROKER.equals(source) && !TzzbHistory.AUTO.equals(source)) return dates;
        JSONArray trades = history.optJSONArray("recentTrades");
        if (trades == null || trades.length() == 0) return dates;
        Set<String> sessions = recentSessions(now);
        String today = PhoneMarket.iso(now).substring(0,10), time = HistoryLedger.formatted(now, "HH:mm:ss.SSS", true);
        for (int i = 0; i < Math.min(20, trades.length()); i++) {
            JSONObject fill = trades.optJSONObject(i);
            if (!recentBuy(fill, sessions, today, time) || fill.optBoolean("buyAmountUnverified") || buyAmount(fill) == null) continue;
            String code = fill.optString("code"), date = fill.optString("date");
            if (!dates.containsKey(code) || dates.get(code).compareTo(date) < 0) dates.put(code, date);
        }
        return dates;
    }

    static JSONObject evaluate(String code, String name, JSONObject history, JSONObject sector, long now) throws JSONException {
        if (history == null || sector == null || code == null || !code.matches("[0-9]{6}")) return null;
        JSONArray trades = history.optJSONArray("recentTrades"), members = sector.optJSONArray("membershipSample");
        String industry = sector.optString("name"), board = sector.optString("boardCode");
        String today = PhoneMarket.iso(now).substring(0, 10), time = HistoryLedger.formatted(now, "HH:mm:ss.SSS", true);
        if (trades == null || members == null || members.length() == 0 || industry.isEmpty() || !board.matches("BK[0-9]{4,6}")
                || !today.equals(sector.optString("membershipCheckedOn"))) return null;
        String source = history.optString("source");
        boolean cloud = TzzbHistory.AUTO.equals(source) || TzzbHistory.MANUAL.equals(source);
        if (!HistoryLedger.BROKER.equals(source) && !HistoryLedger.NOTES.equals(source) && !cloud) return null;
        if (history.optBoolean("hasReversals")) return null;
        Map<String, String> names = new HashMap<>();
        for (int i = 0; i < Math.min(100, members.length()); i++) {
            JSONObject member = members.optJSONObject(i);
            if (member != null) names.put(member.optString("code"), member.optString("name"));
        }
        // The anchor itself was looked up by exact stock code and board name even if it ranked below the first page.
        names.put(code, name == null ? "" : name);
        Set<String> sessions = recentSessions(now);
        Map<String, String> dates = new LinkedHashMap<>();
        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        int incomplete = 0;
        for (int i = 0; i < Math.min(20, trades.length()); i++) {
            JSONObject fill = trades.optJSONObject(i);
            if (!recentBuy(fill, sessions, today, time)) continue;
            String bought = fill.optString("code"), date = fill.optString("date");
            if (!names.containsKey(bought)) continue;
            BigDecimal amount = buyAmount(fill);
            if (amount == null || fill.optBoolean("buyAmountUnverified")) {
                incomplete++;
                continue;
            }
            BigDecimal priorAmount = amounts.get(bought);
            amounts.put(bought, priorAmount == null ? amount : priorAmount.add(amount));
            String prior = dates.get(bought);
            if (prior == null || prior.compareTo(date) < 0) dates.put(bought, date);
        }
        int distinct = dates.size();
        if (distinct == 0 || distinct == 1 && dates.containsKey(code)) return null;
        StringBuilder examples = new StringBuilder();
        int count = 0;
        for (Map.Entry<String, String> e : dates.entrySet()) {
            if (count++ == 3) break;
            if (examples.length() > 0) examples.append("、");
            examples.append(e.getValue().substring(5)).append(" ").append(names.get(e.getKey())).append("（").append(e.getKey()).append("）");
        }
        String records = cloud ? source + "买卖流水" : HistoryLedger.BROKER.equals(source) ? "券商成交明细" : "股票笔记手工记录";
        String evidence = distinct >= 2 ? "有 " + distinct + " 只该板块股票的买入记录" : "已有另一只该板块股票的买入记录";
        String amountsSummary;
        if (history.optBoolean("buyAmountAmbiguous")) {
            amountsSummary = "。旧版明细中有可能重复的分笔，买入金额待核";
        } else {
            BigDecimal total = BigDecimal.ZERO, largest = BigDecimal.ZERO;
            String largestCode = "";
            boolean tied = false;
            for (Map.Entry<String, BigDecimal> entry : amounts.entrySet()) {
                BigDecimal bought = entry.getValue();
                total = total.add(bought);
                int comparison = bought.compareTo(largest);
                if (comparison > 0) {
                    largest = bought;
                    largestCode = entry.getKey();
                    tied = false;
                } else if (comparison == 0) {
                    tied = true;
                }
            }
            amountsSummary = "，按成交价和股数计算，样本内已识别的同业买入合计 " + yuan(total) + " 元";
            if (distinct >= 2) {
                BigDecimal percent = largest.movePointRight(2).divide(total, 1, RoundingMode.HALF_UP);
                amountsSummary += "，其中" + names.get(largestCode) + "（" + largestCode + "）累计买入 "
                        + yuan(largest) + " 元，占上述买入金额的 " + percent.stripTrailingZeros().toPlainString() + "%"
                        + (tied ? "（并列最高）" : "（最高）");
            }
        }
        String summary = "按东方财富本次行业分类，本单标的属于“" + industry + "”。最近至多20条" + records
                + "中，近5个交易日" + evidence + amountsSummary + "。记录包括 " + examples + "。"
                + (incomplete > 0 ? "另有 " + incomplete + " 条同业买入记录的金额或分笔待核，已略过。" : "")
                + "卖出另计，当前行业仓位仍需单独核对。";
        return new JSONObject().put("summary", summary).put("sector", industry).put("boardCode", board)
                .put("matchedStockCount", distinct).put("source", source);
    }
}
