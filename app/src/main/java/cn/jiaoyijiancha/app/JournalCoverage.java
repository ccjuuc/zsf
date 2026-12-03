package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Coverage of the selected journal period on the active, immutable local snapshot. */
final class JournalCoverage {
    private JournalCoverage() {}

    static String day(String value) {
        return value.length() == 8 ? value.substring(0, 4) + "-" + value.substring(4, 6) + "-" + value.substring(6) : value;
    }

    static JSONObject imported(boolean broker) throws JSONException {
        return new JSONObject().put("kind", broker ? "broker" : "notes")
                .put("label", broker ? HistoryLedger.BROKER : HistoryLedger.NOTES).put("rangeState", "unknown")
                .put("detail", "仅统计当前导入文件中的成交，文件未提供可核验的完整日期范围。");
    }

    static JSONObject ledger(JSONObject h, String from, String to, String today,
                             int rawFlows, int repo, int dividends, int fills) throws JSONException {
        String start = from.isEmpty() ? "1990-12-19" : from;
        String end = to.isEmpty() || to.compareTo(today) > 0 ? today : to;
        String latest = day(h.optString("lastFlowDay"));
        JSONArray ranges = h.optJSONArray("ranges");
        boolean overlaps = false, full = false;
        for (int i = 0; ranges != null && i < ranges.length(); i++) {
            JSONArray range = ranges.getJSONArray(i);
            String left = day(range.getString(0)), right = day(range.getString(1));
            if (left.compareTo(end) <= 0 && right.compareTo(start) >= 0) overlaps = true;
            if (left.compareTo(start) <= 0 && right.compareTo(end) >= 0) full = true;
        }
        String state, detail;
        if (ranges == null || ranges.length() == 0) {
            state = "unknown"; detail = "本机账本缺少查询范围，成交完整性待核。";
        } else if (!overlaps) {
            state = "unqueried"; detail = "所选日期尚未同步到本机。";
        } else if (!full) {
            state = "partial"; detail = "所选日期仅部分已查询，笔数仅计本机已有记录。";
        } else if (latest.isEmpty() || latest.compareTo(end) < 0) {
            state = "awaitingFlows"; detail = "已查询本期，最新实际流水尚未到期末，成交待核。";
        } else {
            state = "covered"; detail = "所选日期已查询，成交按账本中有效的 A 股买卖逐笔统计。";
        }
        return new JSONObject().put("kind", "tzzb").put("label", h.optString("label", h.optString("source")))
                .put("lastFlowDay", latest).put("queriedTo", day(h.optString("queriedTo")))
                .put("rangeState", state).put("detail", detail)
                .put("flowCount", rawFlows).put("repoFlows", repo).put("dividendFlows", dividends)
                .put("otherFlows", rawFlows - fills - repo - dividends);
    }

    static boolean repoFlow(String code, String op) {
        if (HistoryLedger.side(op).isEmpty()) return false;
        switch (code) {
            case "204001": case "204002": case "204003": case "204004": case "204007": case "204014":
            case "204028": case "204091": case "204182": case "131810": case "131811": case "131800":
            case "131809": case "131801": case "131802": case "131803": case "131805": case "131806": return true;
            default: return false;
        }
    }
}
