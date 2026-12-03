package cn.jiaoyijiancha.app;

import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/** Offline membership/quote regressions. An optional --live CODE probes the public endpoints. */
public final class SectorMembersChecks {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static long time(String text) throws Exception {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return format.parse(text).getTime();
    }

    private static JSONObject row(String code, String name) throws Exception {
        return new JSONObject().put("f12", code).put("f14", name).put("f6", 100000);
    }

    private static JSONObject match(String board, String name) throws Exception {
        return new JSONObject().put("Code", board).put("Name", name).put("Classify", "BK")
                .put("QuoteID", "90." + board);
    }

    private static JSONObject typed(String code, String name, String board, String industry) throws Exception {
        return new JSONObject().put("SECURITY_CODE", code).put("SECUCODE", code + ".SH").put("SECURITY_NAME_ABBR", name)
                .put("BOARD_TYPE", "行业").put("BOARD_LEVEL", "3").put("NEW_BOARD_CODE", board).put("BOARD_NAME", industry);
    }

    private static void fineMembership() throws Exception {
        JSONObject peer = typed("601880", "辽港股份", "BK1481", "港口");
        JSONObject anchor = typed("601228", "广州港", "BK1481", "港口");
        JSONObject result = new JSONObject().put("count", 1).put("data", new JSONArray().put(anchor));
        check(SectorMembers.fineIndustry(result, "601228") == anchor, "exact exchange, code and explicit industry level");
        for (String[] wrong : new String[][] {{"BOARD_TYPE","概念"},{"BOARD_LEVEL","2"},{"SECUCODE","601228.SZ"},
                {"SECURITY_CODE","601880"},{"NEW_BOARD_CODE","1481"}}) {
            JSONObject bad = new JSONObject(anchor.toString()).put(wrong[0], wrong[1]).put("BOARD_RANK", 3);
            check(SectorMembers.fineIndustry(new JSONObject().put("count", 1).put("data", new JSONArray().put(bad)), "601228") == null,
                    "board rank alone cannot identify the third-level industry");
        }
        check(SectorMembers.fineIndustry(result.put("count", 2), "601228") == null, "ambiguous response rejected");
        JSONArray rows = new JSONArray().put(anchor).put(peer).put(peer)
                .put(typed("600008", "首创环保", "BK1390", "水务及水治理"))
                .put(typed("600017", "样本", "BK0450", "航运港口"))
                .put(typed("601000", "*ST样本", "BK1481", "港口")).put(typed("600001", "概念", "BK1481", "港口").put("BOARD_TYPE", "概念"));
        JSONObject out = new JSONObject();
        SectorMembers.addIndustryMembers(out, new JSONObject().put("data", rows), "601228", "BK1481", "港口", time("2026-11-30 14:30:00"));
        check(out.getJSONArray("membershipSample").length() == 3 && out.getJSONArray("peers").length() == 1
                && "601880".equals(out.getJSONArray("peers").getJSONObject(0).getString("code"))
                && "2026-11-30".equals(out.getString("membershipCheckedOn")), "same named and coded third-level members only");
    }

    private static void minuteQuotes() throws Exception {
        long at = time("2026-11-30 14:30:20");
        JSONArray rows = new JSONArray().put("2026-11-30 14:29,99,101.5,102,98,10,100,100")
                .put("2026-11-30 14:30,99,110,111,98,10,100,100");
        JSONObject data = new JSONObject().put("code", "BK1481").put("market", 90).put("name", "港口")
                .put("preClose", 100).put("trends", rows);
        JSONObject result = new JSONObject().put("rc", 0).put("data", data), out = new JSONObject();
        SectorMembers.applyMinuteQuote(out, result, "BK1481", "港口", at);
        check(out.getDouble("boardChangePct") == 1.5 && out.getLong("quoteTimeMs") == time("2026-11-30 14:29:00")
                && !out.has("breadth"), "closed minute uses its own prior close and carries no breadth");
        for (String[] wrong : new String[][] {{"market","1"},{"code","BK0450"},{"name","航运港口"},{"preClose","0"}}) {
            out = new JSONObject();
            SectorMembers.applyMinuteQuote(out, new JSONObject().put("rc", 0).put("data", new JSONObject(data.toString()).put(wrong[0], wrong[1])),
                    "BK1481", "港口", at);
            check(!out.has("boardChangePct"), "reject wrong market, industry or prior close");
        }
        for (String until : new String[] {"2026-11-30 14:35:00", "2026-12-01 14:30:00"}) {
            out = new JSONObject();
            SectorMembers.applyMinuteQuote(out, result, "BK1481", "港口", time(until));
            check(!out.has("boardChangePct"), "stale board minute unavailable");
        }
    }

    public static void main(String[] args) throws Exception {
        fineMembership();
        minuteQuotes();
        JSONArray matches = new JSONArray().put(match("BK0001", "银行概念")).put(match("BK0475", "银行Ⅱ"));
        JSONObject search = new JSONObject().put("QuotationCodeTable", new JSONObject().put("Data", matches));
        check("BK0475".equals(SectorMembers.findBoard(search, "银行Ⅱ")), "exact industry name only");
        matches.put(match("BK0999", "银行Ⅱ"));
        check(SectorMembers.findBoard(search, "银行Ⅱ").isEmpty(), "reject ambiguous board identifiers");
        JSONArray rows = new JSONArray().put(row("600000", "标的")).put(row("000001", "银行甲"))
                .put(row("000001", "重复")).put(row("601001", "*ST测试")).put(row("600003", "某某退"))
                .put(row("123456", "非A股")).put(row("600004", "停牌").put("f6", "-"))
                .put(row("601002", "银行乙"));
        JSONArray peers = SectorMembers.selectPeers(rows, "600000", "", "");
        check(peers.length() == 2 && peers.getJSONObject(1).getString("code").equals("601002"),
                "omit target, unsupported, halted and risk-warning stocks");
        JSONObject report = new JSONObject().put("SECURITY_CODE", "000001").put("SECURITY_NAME_ABBR", "银行甲")
                .put("PUBLISHNAME", "银行Ⅱ").put("REPORTDATE", "2026-09-30 00:00:00").put("TOTAL_OPERATE_INCOME", 1);
        check(SectorMembers.selectPeers(new JSONArray().put(report), "600000", "银行Ⅱ", "2026-09-30").length() == 1,
                "same reporting period accepted");
        check(SectorMembers.selectPeers(new JSONArray().put(report), "600000", "其他", "2026-09-30").length() == 0
                && SectorMembers.selectPeers(new JSONArray().put(report), "600000", "银行Ⅱ", "2026-06-30").length() == 0,
                "never mix industry definitions or reporting periods");
        long now = time("2026-11-25 10:05:10");
        JSONObject quote = new JSONObject().put("f57", "BK0475").put("f58", "银行Ⅱ").put("f43", 101)
                .put("f60", 100).put("f170", 1.0).put("f86", now / 1000 - 5)
                .put("f113", 20).put("f114", 22).put("f115", 0);
        JSONObject out = new JSONObject();
        SectorMembers.applyQuote(out, quote, "BK0475", "银行Ⅱ", now);
        check(out.getDouble("boardChangePct") == 1 && out.getJSONObject("breadth").getInt("down") == 22
                && out.getLong("quoteTimeMs") == now - 5000, "fresh matching quote and breadth");
        for (long delayed : new long[]{now + 180000, time("2026-11-26 10:05:10")}) {
            out = new JSONObject();
            SectorMembers.applyQuote(out, quote, "BK0475", "银行Ⅱ", delayed);
            check(!out.has("boardChangePct") && !out.has("breadth"), "no stale percentage or breadth");
        }
        out = new JSONObject();
        SectorMembers.applyQuote(out, quote, "BK0479", "其他", now);
        check(!out.has("quoteTimeMs"), "different quote not attributed to target industry");
        for (String[] sample : new String[][] {{"2026-11-25 13:00:01", "2026-11-25 12:59:59"},
                {"2026-11-25 15:00:01","2026-11-25 14:59:59"}, {"2026-10-05 10:00:00","2026-10-05 10:00:00"}}) {
            out = new JSONObject();
            quote.put("f86", time(sample[1]) / 1000);
            SectorMembers.applyQuote(out, quote, "BK0475", "银行Ⅱ", time(sample[0]));
            check(!out.has("boardChangePct") && !out.has("breadth"), "sector prices require a matching phase");
        }
        check(SectorMembers.lookup("123456", now).getJSONArray("peers").length() == 0, "unsupported stock");
        if (args.length == 2 && "--live".equals(args[0])) {
            JSONObject live = SectorMembers.lookup(args[1], System.currentTimeMillis());
            System.out.println(live.toString());
            check(live.getJSONArray("peers").length() > 0, "no live peer sample");
        }
        System.out.println("Sector membership, quote timing and sample checks passed.");
    }
}
