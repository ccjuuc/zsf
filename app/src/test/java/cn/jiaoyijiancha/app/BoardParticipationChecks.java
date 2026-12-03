package cn.jiaoyijiancha.app;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

final class BoardParticipationChecks {
    private static final long M = 60_000L, AT = Instant.parse("2026-11-30T02:15:00Z").toEpochMilli(), CONFIRM = AT - 12 * M;
    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }
    private static int slot(long at) {
        String time = PhoneMarket.iso(at);
        return Integer.parseInt(time.substring(11, 13)) * 60 + Integer.parseInt(time.substring(14, 16));
    }

    private static JSONObject tape(String symbol, long confirm, long end, int type, double unit) throws Exception {
        String date = PhoneMarket.iso(end).substring(0, 10).replace("-", "");
        JSONArray rows = new JSONArray();
        double price = 100, amount = 100_000;
        for (int m = slot(confirm) - 11; m <= slot(end); m++) {
            boolean weak = type == 1 || type == 2 && m < slot(confirm) || type == 3 && m >= slot(confirm);
            price += weak ? -.05 : .05;
            double cash = unit;
            if (type == 4 && (m == slot(end) || m == slot(confirm) - 1)) cash = 100 * unit;
            amount += cash;
            rows.put(String.format(Locale.ROOT, "%02d%02d %.2f %d %.2f", m / 60, m % 60, price, m, amount));
        }
        int b = slot(end);
        JSONArray quote = new JSONArray()
                                  .put(2, symbol.substring(2))
                                  .put(30, date + String.format(Locale.ROOT, "%02d%02d00", b / 60, b % 60));
        return new JSONObject().put("code", 0).put("data",
                new JSONObject().put(symbol,
                        new JSONObject()
                                .put("qt", new JSONObject().put(symbol, quote))
                                .put("data", new JSONObject().put("date", date).put("data", rows))));
    }

    static final class Market {
        final String code;
        final long confirm, end;
        final JSONObject board, monthly = new JSONObject();
        final JSONArray members = new JSONArray();
        final Map<String, JSONObject> replies = new HashMap<>();
        Market(String code, long confirm, long end, int total) throws Exception {
            this.code = code;
            this.confirm = confirm;
            this.end = end;
            board = new JSONObject().put("code", code).put("marketConfirmedAtMs", confirm);
            for (int i = 0; i < total; i++) {
                String stock = Integer.toString(600001 + i);
                members.put(stock);
                monthly.put(stock, new JSONObject().put("sector", code));
                change(i, 0, 100);
            }
        }
        void change(int i, int type, double amount) throws Exception {
            String stock = members.getString(i);
            replies.put(stock, tape("sh" + stock, confirm, end, type, amount));
        }
        JSONObject proof() throws Exception {
            return BoardParticipation.measure(
                    new BoardParticipation.Sample(board, members, monthly), replies, end, end + 15000);
        }
        boolean passes() throws Exception {
            return BoardParticipation.qualified(proof());
        }
    }

    // Use for v3 downstream alert/order integration fixtures in the same JVM suite.
    static JSONObject fixture(String sectorCode, long confirmedAt, long asOf) throws Exception {
        return new Market(sectorCode, confirmedAt, asOf, 12).proof();
    }

    private static void regressions() throws Exception {
        JSONObject a = new JSONObject()
                               .put("SECURITY_CODE", "600001")
                               .put("SECUCODE", "600001.SH")
                               .put("SECURITY_NAME_ABBR", "甲")
                               .put("BOARD_TYPE", "行业")
                               .put("BOARD_LEVEL", 3)
                               .put("BOARD_NAME", "港口")
                               .put("NEW_BOARD_CODE", "BK1481");
        JSONObject excludedB = new JSONObject(a.toString()).put("SECURITY_CODE", "201872").put("SECUCODE", "201872.SZ");
        JSONObject raw = new JSONObject()
                                 .put("success", true)
                                 .put("result",
                                         new JSONObject()
                                                 .put("pages", 1)
                                                 .put("count", 2)
                                                 .put("data", new JSONArray().put(a).put(excludedB)));
        check(BoardParticipation.currentMembers(raw, "BK1481", "港口").size() == 1,
                "published roster includes B shares, denominator covers only A shares");
        raw.getJSONObject("result").getJSONArray("data").put(1, a);
        check(BoardParticipation.currentMembers(raw, "BK1481", "港口").isEmpty(),
                "duplicate A share invalidates reported complete membership");
        Market m = new Market("BK1481", CONFIRM, AT, 12);
        check(m.passes() && m.proof().getInt("verified") == 12, "two matched windows across all constituents");
        for (int i = 0; i < 5; i++)
            m.change(i, 2, 100);
        check(!m.passes(), "late followers do not establish an earlier broad turn");
        for (int i = 0; i < 5; i++)
            m.change(i, 3, 100);
        check(!m.passes(), "a prior majority cannot replace current holding power");
        for (int i = 0; i < 5; i++)
            m.change(i, 4, 100);
        check(!m.passes(), "concentration of turnover in just the last minute");
        m = new Market("BK1481", CONFIRM, AT, 12);
        for (int i = 8; i < 12; i++)
            m.change(i, 1, 400);
        m.change(0, 0, 3000);
        JSONObject proof = m.proof();
        check(proof.getDouble("supportAmountPct") > 50 && proof.getDouble("exLargestAmountPct") < 50 && !m.passes(),
                "single heavy constituent creates a misleading cash-weighted majority");
        m = new Market("BK1481", CONFIRM, AT, 12);
        for (int i = 0; i < 5; i++)
            m.monthly.getJSONObject(m.members.getString(i)).put("sector", "BK0000");
        check(m.proof().getInt("verified") == 7 && !m.passes(), "monthly membership disagreement remains in denominator");
        m = new Market("BK1481", CONFIRM, AT, 12);
        JSONObject response = m.replies.get("600001").getJSONObject("data").getJSONObject("sh600001");
        response.getJSONObject("data").getJSONArray("data").remove(3);
        check(m.proof().getInt("verified") == 11, "one missing early minute loses both windows for that constituent");
        response = m.replies.get("600002").getJSONObject("data").getJSONObject("sh600002");
        response.getJSONObject("qt").getJSONArray("sh600002").put(30, "20261130101400");
        check(m.proof().getInt("verified") == 10, "stale individual quote");
        m = new Market("BK1481", CONFIRM, AT, 48);
        BoardParticipation.Sample sample = new BoardParticipation.Sample(m.board, m.members, m.monthly);
        check(sample.chosen.size() == 24 && sample.chosen.get(0).equals("600002") && sample.chosen.get(23).equals("600048"),
                "systematic sample covers entire sorted current roster");
        for (int i = 0; i < 5; i++)
            m.replies.remove(sample.chosen.get(i));
        check(m.proof().getInt("verified") == 19 && !m.passes(), "large-sample double-window minimum");
        check(!BoardParticipation.qualified(new JSONObject()), "missing raw cash evidence");
        JSONObject original = fixture("BK1481", CONFIRM, AT);
        check(!BoardParticipation.qualified(new JSONObject(original.toString()).put("exLargestAmountPct", 50)),
                "rounded or contradictory cash proof cannot qualify");
        check(!BoardParticipation.qualified(new JSONObject(original.toString()).put("confirmationAsOfMs", AT)),
                "early proof cannot use current observations");
        check(!BoardParticipation.qualified(new JSONObject(original.toString()).put("validUntilMs", AT + 4 * M)),
                "expiry cannot be extended");
        check(!BoardParticipation.qualified(fixture("BK1481", AT - 39 * M, AT)), "early window cannot straddle opening");
    }

    // Replay unmodified intraday feeds: file names roster.json and <code>.json contain actual public provider responses.
    private static void replay(Path folder) throws Exception {
        JSONObject roster = read(folder.resolve("roster.json"));
        List<String> members = BoardParticipation.currentMembers(roster, "BK1481", "港口");
        JSONObject monthly = read(Path.of("app/src/main/assets/linkage/monthly.json")).getJSONObject("stocks");
        Map<String, JSONObject> replies = new HashMap<>();
        for (String code : members)
            if (Files.exists(folder.resolve(code + ".json"))) replies.put(code, read(folder.resolve(code + ".json")));
        long earlyConfirmation = Instant.parse("2026-11-30T06:23:00Z").toEpochMilli();
        long end = earlyConfirmation + 12 * M, captured = Instant.parse("2026-11-30T09:00:00Z").toEpochMilli();
        JSONObject board = new JSONObject().put("code", "BK1481").put("marketConfirmedAtMs", earlyConfirmation);
        BoardParticipation.Sample sample = new BoardParticipation.Sample(board, new JSONArray(members), monthly);
        JSONObject measured = BoardParticipation.measure(sample, replies, end, captured);
        check(measured != null && measured.optInt("verified") >= 10, "real, same-symbol completed turnover windows");
        System.out.println("Shanghai 2026-11-30, port industry, hypothetical comparison clocks 14:22 / 14:35. " + measured
                + " qualified=" + BoardParticipation.qualified(measured));
    }
    private static JSONObject read(Path file) throws Exception {
        return new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
    }
    public static void main(String[] args) throws Exception {
        regressions();
        if (args.length == 2 && "--replay".equals(args[0])) replay(Path.of(args[1]));
    }
}
