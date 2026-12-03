package cn.jiaoyijiancha.app;

import java.time.Instant;
import java.time.LocalDate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

final class ReboundRecoveryChecks {
    private static final long AT = Instant.parse("2026-11-30T02:16:00Z").toEpochMilli();
    private static final String BOARD = "BK1481", STOCK = "601228", MARKET = "399317";
    private static final String[] DAYS = days();
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static String[] days() {
        String[] dates = new String[21];
        LocalDate d = LocalDate.of(2026, 11, 27);
        for (int i = 20; i >= 0; i--) {
            dates[i] = d.toString();
            do {
                d = d.minusDays(1);
            } while (d.getDayOfWeek().getValue() > 5);
        }
        return dates;
    }
    private static JSONObject path(double high, double low) throws Exception {
        JSONObject out = new JSONObject();
        for (int i = 0; i < DAYS.length; i++)
            out.put(DAYS[i], i < 17 ? high : i == 17 ? (high + low) / 2 : i == 18 ? low : low + .1 * (i - 18));
        return out;
    }
    private static JSONObject board(JSONObject sector, JSONObject index, double sectorNow, double indexNow) throws Exception {
        return ReboundRecovery.board(BOARD, MARKET, sector, index, sectorNow, AT, indexNow, AT, AT + 22_000);
    }
    static JSONObject fixture(String subject, String market, long at) throws Exception {
        JSONObject s = path(100, 95), m = path(100, 97);
        return ReboundRecovery.board(subject, market, s, m, 99, at, 98, at, at);
    }
    private static JSONObject raw(JSONObject stock, int splitIndex) throws Exception {
        JSONArray lines = new JSONArray();
        double previous = 100;
        for (int i = 0; i < DAYS.length; i++) {
            double close = stock.getDouble(DAYS[i]);
            double reference = i == splitIndex ? previous / 2 : previous;
            lines.put(new JSONArray()
                              .put(DAYS[i])
                              .put(close)
                              .put(close)
                              .put(String.format(Locale.ROOT, "%.2f", close - reference))
                              .put(String.format(Locale.ROOT, "%.2f%%", 100 * (close / reference - 1)))
                              .put(close - .1)
                              .put(close + .1)
                              .put(100));
            previous = close;
        }
        return new JSONObject().put("status", 0).put("code", "cn_" + STOCK).put("hq", lines);
    }
    private static JSONObject adjusted(JSONObject stock) throws Exception {
        JSONArray bars = new JSONArray();
        for (String day : DAYS) {
            double p = stock.getDouble(day);
            bars.put(new JSONArray()
                             .put(day)
                             .put(p)
                             .put(p)
                             .put(String.format(Locale.ROOT, "%.2f", p + .1))
                             .put(String.format(Locale.ROOT, "%.2f", p - .1))
                             .put(100));
        }
        return new JSONObject().put("code", 0).put(
                "data", new JSONObject().put("sh" + STOCK, new JSONObject().put("qfqday", bars)));
    }
    private static void anchors() throws Exception {
        JSONObject b = path(100, 97), m = path(100, 97);
        JSONObject fast = board(b, m, 99.5, 98);
        check(ReboundRecovery.valid(fast), "common dated leg");
        check(DAYS[16].equals(fast.getString("peakDate")) && DAYS[18].equals(fast.getString("troughDate")),
                "last tied peak, same low");
        JSONObject s = fast.getJSONObject("subject"), r = fast.getJSONObject("reference");
        check(Math.abs(s.getDouble("recoveredPct") - 83.333333) < .00001
                        && Math.abs(r.getDouble("recoveredPct") - 33.333333) < .00001,
                "three-point declines repaired by 2.5 and 1, distinct from percentage gains");
        b.put(DAYS[19], 94);
        check(board(b, m, 99.5, 98).getJSONObject("subject").getDouble("atMarketLow") == 97,
                "later industry low cannot move market anchor");
        m.put("2026-11-30", 10);
        check(ReboundRecovery.valid(board(b, m, 99.5, 98)), "partial session excluded");
        check(!ReboundRecovery.valid(board(b, m, 99.5, 96)), "intraday new low is not a completed closing anchor");
        JSONObject noDrop = path(100, 98);
        check(!ReboundRecovery.valid(board(b, noDrop, 99.5, 99)), "no material market event");
        JSONObject tiny = board(path(100, 99.6), m, 100, 98);
        check(!ReboundRecovery.valid(tiny) && !tiny.has("subject") && BOARD.equals(tiny.getString("subjectCode"))
                && MARKET.equals(tiny.getString("marketCode")) && MARKET.equals(tiny.getString("referenceCode"))
                && DAYS[16].equals(tiny.getString("peakDate")) && DAYS[18].equals(tiny.getString("troughDate"))
                && DAYS[20].equals(tiny.getString("priorThrough")) && tiny.getLong("asOfMs") == AT
                && tiny.getLong("referenceAsOfMs") == AT && tiny.getDouble("subjectPeak") == 100
                && tiny.getDouble("subjectAtMarketLow") == 99.6 && Math.abs(tiny.getDouble("formationChangePct") + .4) < 1e-8,
                "tiny denominator carries identified, dated, independently recomputable facts and no recovery rate");
        check(!ReboundRecovery.valid(board(path(100, 102), m, 104, 98)), "industry did not decline with the market");
        JSONObject gap = new JSONObject(m.toString());
        gap.remove(DAYS[4]);
        check(!ReboundRecovery.valid(board(b, gap, 99.5, 98)), "missing benchmark history");
        JSONObject later = path(100, 97);
        later.put(DAYS[9], 88).put(DAYS[10], 91).put(DAYS[11], 93).put(DAYS[12], 96);
        for (int i = 13; i < 17; i++)
            later.put(DAYS[i], 96);
        later.put(DAYS[17], 94).put(DAYS[18], 91.5).put(DAYS[19], 92).put(DAYS[20], 92.25);
        JSONObject latest = board(path(100, 95), later, 99.5, 93);
        check(latest.getString("peakDate").equals(DAYS[16]) && latest.getString("troughDate").equals(DAYS[18]),
                "fresh swing replaces deeper old decline");
        check(!ReboundRecovery.valid(ReboundRecovery.board(BOARD, MARKET, b, m, 99.5, AT - 180_000, 98, AT, AT)),
                "noncontemporaneous snapshots");
    }
    private static void tiers() throws Exception {
        JSONObject market = path(100, 97);
        JSONObject both = board(path(100, 95), market, 99, 98);
        JSONObject bounceOnly = board(path(100, 90), market, 91, 97.3);
        JSONObject repairedOnly = board(path(100, 97), market, 98.7, 99.9);
        JSONObject neither = board(path(100, 95), market, 95.2, 99.9);
        JSONObject falling = board(path(100, 95), market, 94, 99.9);
        check(ReboundRecovery.compare(both, bounceOnly) < 0 && ReboundRecovery.compare(bounceOnly, repairedOnly) == 0
                        && ReboundRecovery.compare(repairedOnly, neither) < 0 && ReboundRecovery.compare(neither, falling) < 0
                        && ReboundRecovery.compare(falling, null) < 0,
                "independent loss recapture and relative bounce tiers, then original ordering");
        check(bounceOnly.getDouble("reboundGapPp") > 0 && bounceOnly.getJSONObject("subject").getDouble("recoveredPct") == 10,
                "beating a weak market still leaves 90% of the previous loss");
        JSONObject over = board(path(100, 95), market, 103, 99);
        check(over.getJSONObject("subject").getDouble("recoveredPct") > 100 && ReboundRecovery.compare(over, both) == 0,
                "no clamping or mechanical reward for overshoot");
    }
    private static void stock() throws Exception {
        JSONObject s = path(100, 95), m = path(100, 97),
                   sector = new JSONObject().put("code", BOARD).put("recovery", board(s, m, 99, 98));
        JSONObject prices = path(100, 96),
                   stock = new JSONObject()
                                   .put("code", STOCK)
                                   .put("sectorCode", BOARD)
                                   .put("asOf", PhoneMarket.iso(AT))
                                   .put("entryPrice", 99)
                                   .put("previousClose", prices.getDouble(DAYS[20]));
        JSONObject valid = ReboundRecovery.stock(sector, stock, raw(prices, -1), null, AT);
        check(ReboundRecovery.valid(valid) && BOARD.equals(valid.getString("referenceCode"))
                        && valid.getJSONObject("reference").getDouble("atMarketLow") == 95,
                "raw stock plus exactly the industry evidence at the benchmark trough");
        JSONObject beforeSplit = raw(prices, 19);
        check(!ReboundRecovery.valid(ReboundRecovery.stock(sector, stock, beforeSplit, null, AT)),
                "ex-right reference breaks raw price continuity");
        check(ReboundRecovery.valid(ReboundRecovery.stock(sector, stock, beforeSplit, adjusted(prices), AT)),
                "independently validated forward-adjusted history");
        JSONObject wrong = adjusted(prices);
        wrong.getJSONObject("data")
                .getJSONObject("sh" + STOCK)
                .put("qt", new JSONObject().put("sh" + STOCK, new JSONArray().put(2, "600001")));
        check(!ReboundRecovery.valid(ReboundRecovery.stock(sector, stock, beforeSplit, wrong, AT)),
                "contradictory symbol metadata in adjusted feed");
        JSONObject missing = raw(prices, -1);
        missing.getJSONArray("hq").remove(19);
        check(!ReboundRecovery.valid(ReboundRecovery.stock(sector, stock, missing, null, AT)),
                "no interpolating missing stock session");
        stock.put("previousClose", 48.1);
        check(!ReboundRecovery.valid(ReboundRecovery.stock(sector, stock, beforeSplit, adjusted(prices), AT)),
                "ex-date mismatch with live previous close");
    }
    private static void replay(Path folder) throws Exception {
        String day = "2026-11-30";
        long close = Instant.parse("2026-11-30T07:00:00Z").toEpochMilli();
        JSONObject market = new JSONObject(Files.readString(folder.resolve("index.json")));
        for (String code : new String[] {BOARD, "BK0458"}) {
            JSONObject sector = new JSONObject(Files.readString(folder.resolve(code + ".json")));
            JSONObject pair = ReboundRecovery.board(
                    code, MARKET, sector, market, sector.getDouble(day), close, market.getDouble(day), close, close);
            System.out.println(code + " " + pair);
            if (code.equals(BOARD)) {
                JSONObject raw = new JSONObject(Files.readString(folder.resolve("stock.json")));
                JSONArray h = raw.getJSONArray("hq"), latest = h.getJSONArray(h.length() - 1),
                          prior = h.getJSONArray(h.length() - 2);
                check(latest.getString(0).equals(day) && prior.getString(0).equals("2026-11-27"), "source dates");
                JSONObject order = new JSONObject()
                                           .put("code", STOCK)
                                           .put("sectorCode", code)
                                           .put("entryPrice", latest.getDouble(2))
                                           .put("previousClose", prior.getDouble(2))
                                           .put("asOf", PhoneMarket.iso(close));
                System.out.println(STOCK + " "
                        + ReboundRecovery.stock(
                                new JSONObject().put("code", code).put("recovery", pair), order, raw, null, close));
            }
        }
    }
    public static void main(String[] args) throws Exception {
        anchors();
        tiers();
        stock();
        if (args.length == 2 && "--replay".equals(args[0])) replay(Path.of(args[1]));
    }
}
