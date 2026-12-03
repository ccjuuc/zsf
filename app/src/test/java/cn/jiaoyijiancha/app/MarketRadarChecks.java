package cn.jiaoyijiancha.app;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the same minute and listing formats used by the two network providers. */
final class MarketRadarChecks {
    private static final String MON = "20261130";
    private static final long NOW = Instant.parse("2026-11-30T02:00:32Z").toEpochMilli();
    private static final int END = 600; // Shanghai 10:00
    private static final double[] BOUNCE = {100, 99.7, 99.2, 98.8, 98.7, 98.75, 98.82, 98.86,
            98.91, 98.96, 99.01, 99.07, 99.12, 99.20, 99.29, 99.36, 99.42};

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JSONObject minute(String symbol, String date, int end, double[] prices) throws Exception {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < prices.length; i++) {
            int m = end - prices.length + 1 + i;
            rows.put(String.format(Locale.ROOT, "%02d%02d %.3f %d", m / 60, m % 60, prices[i], i + 100));
        }
        JSONArray quote = new JSONArray().put(2, symbol.substring(2)).put(4, "100.00")
                .put(30, date + String.format(Locale.ROOT, "%02d%02d00", end / 60, end % 60));
        JSONObject series = new JSONObject().put("data", new JSONObject().put("date", date).put("data", rows))
                .put("qt", new JSONObject().put(symbol, quote));
        return new JSONObject().put("code", 0).put("data", new JSONObject().put(symbol, series));
    }

    private static JSONObject list(JSONObject... rows) throws Exception {
        return new JSONObject().put("rc", 0).put("data", new JSONObject().put("diff", new JSONArray(Arrays.asList(rows))));
    }

    private static JSONObject broad(long at) throws Exception {
        return new JSONObject().put("f12", "399317").put("f13", 0).put("f3", -0.6).put("f109", 1.5)
                .put("f104", 2500).put("f105", 2400).put("f106", 100).put("f124", at / 1000);
    }

    private static JSONObject[] feeds(String date, int end, double[] left, double[] right, long at) throws Exception {
        return new JSONObject[] {minute("sh000001", date, end, left), minute("sz399001", date, end, right), list(broad(at))};
    }

    private static JSONObject decision(double[] left, double[] right) throws Exception {
        return MarketRadar.classify(feeds(MON, END, left, right, NOW), NOW);
    }

    private static JSONObject sector(String code, String name, double day, double five, int up, long at) throws Exception {
        return new JSONObject().put("f13", 90).put("f12", code).put("f14", name).put("f3", day).put("f109", five)
                .put("f104", up).put("f105", 100 - up).put("f106", 0).put("f6", 6e8).put("f124", at / 1000);
    }

    private static JSONObject stock(String code, String name, double day) throws Exception {
        return new JSONObject().put("f13", 1).put("f12", code).put("f14", name).put("f2", 100 + day)
                .put("f15", 106).put("f16", 99).put("f17", 100).put("f18", 100).put("f6", 3e8)
                .put("f3", day).put("f109", 5.5).put("f124", NOW / 1000);
    }

    private static JSONObject volume(String code, int current, int reference) throws Exception {
        String symbol = "sh" + code;
        JSONArray days = new JSONArray();
        for (String day : new String[]{MON, "20261127", "20261126", "20261125", "20261124"}) {
            JSONArray rows = new JSONArray();
            int perMinute = day.equals(MON) ? current : reference;
            for (int m = 570; m <= END; m++) rows.put(String.format(Locale.ROOT, "%02d%02d 102 %.0f",
                    m / 60, m % 60, (m - 569.0) * perMinute));
            days.put(new JSONObject().put("date", day).put("data", rows));
        }
        JSONArray quote = new JSONArray().put(2, code);
        return new JSONObject().put("code", 0).put("data", new JSONObject().put(symbol,
                new JSONObject().put("data", days).put("qt", new JSONObject().put(symbol, quote))));
    }

    private static JSONObject history(String code, double high) throws Exception {
        String symbol = "sh" + code;
        JSONArray bars = new JSONArray();
        for (LocalDate date = LocalDate.of(2026, 11, 2); date.isBefore(LocalDate.of(2026, 11, 30)); date = date.plusDays(1)) {
            if (date.getDayOfWeek().getValue() > 5) continue;
            bars.put(new JSONArray(Arrays.asList(date.toString(), 100.0, 100.0, high, 99.0, 10000.0)));
        }
        JSONArray quote = new JSONArray().put(2, code).put(4, 100).put(30, MON + "100029");
        JSONObject series = new JSONObject().put("qfqday", bars).put("qt", new JSONObject().put(symbol, quote));
        JSONObject daily = new JSONObject().put("code", 0).put("data", new JSONObject().put(symbol, series));
        JSONArray hit = new JSONArray(Arrays.asList("2026-11-27", "100", "106", "6", "6.00%", "99", "108", "200"));
        JSONObject tape = new JSONObject().put("code", "cn_" + code).put("status", 0).put("hq", new JSONArray().put(hit));
        return new JSONObject().put("activity", ActivityScreen.measure(tape, code, NOW)).put("daily", daily);
    }

    private static void observedIndustryAmounts() throws Exception {
        JSONObject roster = new JSONObject();
        JSONArray rows = new JSONArray();
        for (int i = 0; i < 12; i++) {
            String code = "BK" + (3100 + i), name = "行业" + i;
            roster.put(code, new JSONObject().put("name", name));
            JSONObject row = sector(code, name, i < 2 ? 2-i : -2, 1, 61, NOW)
                    .put("f6", i == 0 ? 200_000_000 : i == 2 ? 400_000_000 : 100_000_000);
            if (i == 2) row.put("f104", 3).put("f105", 1); // A small, non-candidate industry belongs in the denominator.
            rows.put(row);
        }
        rows.put(new JSONObject(rows.getJSONObject(0).toString()));
        rows.put(sector("BK9999", "名册之外", 10, 10, 90, NOW).put("f6", 1e12));
        rows.put(sector("BK3101", "错误名称", 10, 10, 90, NOW).put("f6", 1e12));
        List<JSONObject> selected = MarketRadar.sectors(rows, roster, broad(NOW), NOW);
        JSONObject first = selected.get(0).getJSONObject("observedAmountShare");
        check(selected.size() == 2 && selected.get(0).getString("code").equals("BK3100")
                && selected.get(1).getString("code").equals("BK3101"), "observational share never changes membership or ordering");
        check(first.getDouble("sharePct") == 12.5 && first.getInt("rank") == 2 && first.getInt("verifiedIndustries") == 12
                && first.getLong("totalAmountYuan") == 1_600_000_000L && first.getLong("asOfMinuteMs") == NOW/60_000*60_000,
                "one observation per identified industry, same minute, also includes sectors outside the selection gates");
        check(selected.get(1).getJSONObject("observedAmountShare").getInt("rank") == 3, "equal traded amounts share their rank");
        rows.getJSONObject(11).put("f124", NOW/1000-60);
        first = MarketRadar.sectors(rows, roster, broad(NOW), NOW).get(0).getJSONObject("observedAmountShare");
        check(first.getInt("verifiedIndustries")==11 && first.getLong("totalAmountYuan")==1_500_000_000L,
                "different minute excluded even within freshness tolerance");
        rows.put(new JSONObject(rows.getJSONObject(9).toString()).put("f6", 100_100_000));
        selected = MarketRadar.sectors(rows, roster, broad(NOW), NOW);
        check(selected.size()==2 && !selected.get(0).has("observedAmountShare") && !selected.get(1).has("observedAmountShare")
                && !selected.get(0).getString("reason").contains("成交额中的占比"),
                "conflicting amount excluded; 10/12 coverage withholds amounts but retains both candidates");
        JSONObject onlyNine=new JSONObject();
        for(int i=0;i<9;i++) onlyNine.put("BK"+(3100+i),roster.get("BK"+(3100+i)));
        check(!MarketRadar.sectors(rows,onlyNine,broad(NOW),NOW).get(0).has("observedAmountShare"), "at least ten industries");
    }

    public static void main(String[] args) throws Exception {
        observedIndustryAmounts();
        double[] rapid = new double[12], weak = new double[12], steadyUp = new double[12];
        for (int i = 0; i < rapid.length; i++) {
            rapid[i] = 102 - i * .15;
            weak[i] = 97.5;
            steadyUp[i] = 100 + i * .08;
        }
        JSONObject risk = decision(rapid, rapid);
        check(risk.getBoolean("alertable") && risk.getString("market").contains("同步急跌"), "sharp fall even while day still positive");
        check(decision(weak, weak).getString("market").contains("较昨收均跌"), "large daily decline distinct from recent velocity");
        double[] drift = new double[12];
        for (int i = 0; i < drift.length; i++) drift[i] = 99.6 - i * .035;
        JSONObject[] soft = feeds(MON, END, drift, drift, NOW);
        soft[2] = list(broad(NOW).put("f104", 900).put("f105", 4000));
        check(MarketRadar.classify(soft, NOW).getString("market").contains("连续两个5分钟区间走弱"),
                "persistent moderate weakness with broad participation");
        check("watch".equals(decision(drift, drift).getString("state")), "moderate drift without broad weakness is not a risk alert");
        soft[1] = minute("sz399001", MON, END, steadyUp);
        check("watch".equals(MarketRadar.classify(soft, NOW).getString("state")), "one weak index is insufficient");
        JSONObject rebound = decision(BOUNCE, BOUNCE);
        check(rebound.getBoolean("live") && rebound.getBoolean("alertable") && "rebound".equals(rebound.getString("state")),
                "a drawdown, ten-minute bottom and two rising intervals");
        long confirm = rebound.getLong("marketConfirmedAtMs");
        check(confirm == Instant.parse("2026-11-30T01:58:00Z").toEpochMilli(), "first common confirmed minute precedes the latest quote");
        double[] later = BOUNCE.clone();
        later[14] = later[15] = 99.20; // one exchange first confirms at 10:00, the other's feed stops at 09:59
        JSONObject[] unmatched = feeds(MON, END, later, BOUNCE, NOW);
        unmatched[1] = minute("sz399001", MON, END - 1, BOUNCE);
        check("watch".equals(MarketRadar.classify(unmatched, NOW).getString("state")), "separate confirmations need a common minute");
        double[] broken = Arrays.copyOf(BOUNCE, BOUNCE.length + 1);
        broken[broken.length - 1] = 98.5;
        JSONObject reset = decision(broken, broken);
        check(!"rebound".equals(reset.getString("state")) && !reset.has("marketConfirmedAtMs"), "a lower low resets first confirmation");
        check("watch".equals(decision(steadyUp, steadyUp).getString("state")), "positive days alone do not establish a reversal");
        check("watch".equals(decision(BOUNCE, steadyUp).getString("state")), "both exchanges confirm");
        double[] oneTick = {100, 99.2, 98.6, 98.6, 98.6, 98.6, 98.6, 98.6, 98.6, 98.6, 98.6, 99.6};
        check("watch".equals(decision(oneTick, oneTick).getString("state")), "a last-minute spike lacks sustained recovery");
        JSONObject[] mixed = feeds(MON, END, BOUNCE, BOUNCE, NOW);
        mixed[2] = list(broad(NOW).put("f104", 300));
        check("watch".equals(MarketRadar.classify(mixed, NOW).getString("state")), "insufficient advancing breadth");
        mixed[2] = list(broad(NOW - 240000));
        check(!MarketRadar.classify(mixed, NOW).getBoolean("live"), "aged breadth cannot confirm rebound or reset a prior warning");
        mixed[1] = minute("sz399001", MON, END - 4, BOUNCE);
        check("unavailable".equals(MarketRadar.classify(mixed, NOW).getString("state")), "aged index rejected");
        mixed = feeds(MON, END + 1, BOUNCE, BOUNCE, NOW);
        check(!MarketRadar.classify(mixed, NOW).getBoolean("live"), "future quotes rejected");
        JSONObject[] forming = feeds(MON, END, BOUNCE, BOUNCE, NOW);
        for (int i = 0; i < 2; i++) {
            String symbol = i == 0 ? "sh000001" : "sz399001";
            JSONObject series = forming[i].getJSONObject("data").getJSONObject(symbol);
            series.getJSONObject("data").getJSONArray("data").put("1001 1.0 999");
            series.getJSONObject("qt").getJSONArray(symbol).put(30, MON + "100021");
        }
        JSONObject settled = MarketRadar.classify(forming, NOW);
        check("rebound".equals(settled.getString("state")) && settled.getString("asOf").endsWith("10:00:00+08:00"),
                "legitimate forming row cannot replace the completed index price or disable the scan");
        forming[0].getJSONObject("data").getJSONObject("sh000001").getJSONObject("data").getJSONArray("data").put("1002 2.0 999");
        check("unavailable".equals(MarketRadar.classify(forming, NOW).getString("state")), "multiple future rows rejected");
        JSONObject[] missing = feeds(MON, END, BOUNCE, BOUNCE, NOW);
        missing[0].getJSONObject("data").getJSONObject("sh000001").getJSONObject("data").getJSONArray("data").remove(10);
        check("watch".equals(MarketRadar.classify(missing, NOW).getString("state")), "a hole in the latest leg breaks confirmation");

        long lunch = Instant.parse("2026-11-30T04:00:00Z").toEpochMilli();
        JSONObject noon = MarketRadar.classify(feeds(MON, 690, BOUNCE, BOUNCE, lunch), lunch);
        check(!noon.getBoolean("alertable") && noon.getString("asOf").endsWith("11:30:00+08:00")
                && noon.getString("market").contains("2500 家"), "lunch snapshot and quotes refreshing in recess");
        long weekend = Instant.parse("2026-11-28T02:00:00Z").toEpochMilli();
        JSONObject[] fri = feeds("20261127", 900, BOUNCE, BOUNCE, Instant.parse("2026-11-27T07:01:00Z").toEpochMilli());
        JSONObject holiday = MarketRadar.classify(fri, weekend);
        check("watch".equals(holiday.getString("state")) && !holiday.getBoolean("live") && holiday.getString("market").contains("休市"),
                "previous close on a weekend is observational");
        check(!MarketRadar.classify(fri, lunch).getString("state").equals("watch"), "last Friday is not Monday's morning close");
        long reopen = Instant.parse("2026-11-30T05:00:05Z").toEpochMilli();
        check(!MarketRadar.classify(feeds(MON, 690, BOUNCE, BOUNCE, lunch), reopen).getBoolean("live"),
                "morning close never becomes actionable after the lunch break");

        JSONObject good = sector("BK1000", "测试行业", 1.7, 4.6, 72, NOW);
        JSONArray boards = new JSONArray().put(good).put(sector("BK1001", "少数股拉动", 2, 5, 30, NOW))
                .put(sector("BK1002", "异常涨幅", 1000, 9, 99, NOW)).put(sector("BK1003", "不在行业名册", 2, 5, 70, NOW))
                .put(sector("BK1004", "旧板块", 2.1, 6, 91, NOW - 190000));
        JSONObject roster = new JSONObject();
        for (int i = 0; i < boards.length(); i++) {
            JSONObject row = boards.getJSONObject(i);
            if (i != 3) roster.put(row.getString("f12"), new JSONObject().put("name", row.getString("f14")));
        }
        List<JSONObject> initial = MarketRadar.sectors(boards, roster, broad(NOW), NOW);
        check(initial.size() == 2 && initial.stream().anyMatch(g -> "BK1001".equals(g.optString("code"))),
                "few daily advancers can still be screened for actual intraday stabilization");
        JSONArray strongBoards = new JSONArray().put(sector("BK1200", "同步领涨", 6.1, 9, 99, NOW))
                .put(sector("BK1201", "率先修复", -0.2, -4, 70, NOW))
                .put(sector("BK1202", "同步下跌", -0.5, -6, 70, NOW));
        JSONObject strongRoster = new JSONObject();
        for (int i = 0; i < strongBoards.length(); i++) {
            JSONObject row = strongBoards.getJSONObject(i);
            strongRoster.put(row.getString("f12"), new JSONObject().put("name", row.getString("f14")));
        }
        List<JSONObject> strong = MarketRadar.sectors(strongBoards, strongRoster, broad(NOW), NOW);
        List<String> strongCodes = new ArrayList<>();
        for (JSONObject group : strong) strongCodes.add(group.getString("code"));
        check(strongCodes.size() == 2 && strongCodes.contains("BK1200") && strongCodes.contains("BK1201"),
                "allow a >5% industry rally and a still-negative early leader, retain the 0.3% relative-strength gate");
        JSONObject base = initial.stream().filter(g -> "BK1000".equals(g.optString("code"))).findFirst().get();
        JSONObject sector = new JSONObject(base.toString()).put("earlyStabilized", true)
                .put("stabilizationFrame", "intraday").put("formationFrame", "window20")
                .put("recovery",ReboundRecovery.missing("测例未提供对比窗口。"))
                .put("formationFrom", "2026-10-30").put("formationSectorPct", -10).put("formationBenchmarkPct", -5)
                .put("prior20Pct", -10).put("benchmarkPrior20Pct", -5).put("priorExcessPp", -5)
                .put("priorFrom", "2026-10-30").put("priorThrough", "2026-11-27")
                .put("marketConfirmedAtMs", confirm).put("stabilizedAtMs", confirm - 5 * 60000)
                .put("marketConfirmedAt", PhoneMarket.iso(confirm)).put("stabilizedAt", PhoneMarket.iso(confirm - 5 * 60000))
                .put("leadMinutes", 5).put("boardMinuteAsOfMs", NOW - 32000).put("validUntilMs", NOW + 100000)
                .put("participation", BoardParticipationChecks.fixture("BK1000", confirm, NOW - 32000));
        List<JSONObject> confirmed = Collections.singletonList(sector);
        Map<String,JSONObject> members = new HashMap<>(), minutes = new HashMap<>(), histories = new HashMap<>();
        members.put("BK1000", list(stock("600007", "例子股份", 2.3).put("f6", 5e8),
                stock("600002", "过热股", 7.8).put("f15", 109).put("f109", 6).put("f6", 6e8),
                stock("600003", "一字股", 2).put("f15", 102).put("f16", 102).put("f17", 102).put("f109", 5.1),
                stock("600004", "无量股", 2.2).put("f109", 5.2).put("f6", 1000), stock("600005", "ST样例", 2.1),
                stock("600006", "旧报价", 2.6).put("f124", (NOW - 181000) / 1000),
                stock("600008", "不起涨", 0).put("f109", -2), stock("600009", "盘跌", -1).put("f109", -1),
                stock("600010", "五日弱", 1.8).put("f109", -2), stock("600011", "板内弱", 0.5).put("f109", 0)));
        minutes.put("600007", volume("600007", 15, 12));
        histories.put("600007", history("600007", 115));
        JSONObject unconfirmed = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(unconfirmed, initial, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(unconfirmed.getJSONArray("stocks").length() == 0 && unconfirmed.getJSONArray("sectors").length() == 0,
                "fresh price, volume and payoff alone cannot substitute for prior drawdown and an earlier sector turn");
        JSONObject lateSupport = decision(BOUNCE, BOUNCE), lateBoard = new JSONObject(sector.toString());
        lateBoard.getJSONObject("participation").put("earlyStable", 1);
        MarketRadar.addCandidates(lateSupport, Collections.singletonList(lateBoard), members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(lateSupport.getJSONArray("stocks").length() == 0 && lateSupport.getJSONArray("sectors").length() == 0,
                "today's leaders and aggregate index strength cannot substitute for broad support before the market turn");
        JSONObject concurrent = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(concurrent, Collections.singletonList(new JSONObject(sector.toString()).put("stabilizedAtMs", confirm)),
                members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(concurrent.getJSONArray("sectors").length() == 0, "a simultaneous sector turn cannot qualify as earlier");
        JSONObject missingFormation = decision(BOUNCE, BOUNCE);
        JSONObject incomplete = new JSONObject(sector.toString());
        incomplete.remove("formationSectorPct");
        MarketRadar.addCandidates(missingFormation, Collections.singletonList(incomplete), members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(missingFormation.getJSONArray("sectors").length() == 0 && missingFormation.getJSONArray("stocks").length() == 0,
                "a stated early turn cannot replace measured prior drawdown");
        MarketRadar.addCandidates(rebound, confirmed, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(rebound.getJSONArray("sectors").length() == 1 && rebound.getJSONArray("stocks").length() == 1,
                "multi-horizon strength, breadth, session, liquidity, lock and heat filters");
        JSONObject candidate = rebound.getJSONArray("stocks").getJSONObject(0);
        check("600007".equals(candidate.getString("code")) && "测试行业".equals(candidate.getString("sector"))
                && candidate.getBoolean("leaderQualified") && "BK1000".equals(candidate.getString("sectorCode"))
                && candidate.getDouble("volumeRatio") == 1.25, "the ranked member has measured volume and an exact sector");
        JSONObject leaderEvidence = candidate.getJSONObject("leaderEvidence"), payoff = candidate.getJSONObject("payoff");
        OrderAlternativesChecks.live(rebound,candidate,NOW);
        check(ReboundLeaders.qualified(leaderEvidence) && leaderEvidence.getInt("sampleSize") == 8
                && leaderEvidence.getInt("dayRank") == 2 && leaderEvidence.getInt("fiveDayRank") == 2
                && leaderEvidence.getInt("amountRank") == 2, "rank against all valid peers, including ineligible hot and locked shares");
        check("pass".equals(candidate.getJSONObject("activityScreen").getString("state")), "measured activity evidence");
        check(payoff.getBoolean("qualified") && payoff.getDouble("entry") == 102.3 && payoff.getDouble("ratio") >= 2,
                "dated, adequate risk and reward evidence");
        check(Math.abs(candidate.getDouble("relativeDayPct") - (102.3 / 101.7 - 1) * 100) < 1e-9
                && Math.abs(candidate.getDouble("relativeFiveDayPct") - (105.5 / 104.6 - 1) * 100) < 1e-9
                && Math.abs(candidate.getDouble("amplitudePct") - 7) < 1e-9 && candidate.getInt("volumeReferenceDays") == 4
                && candidate.getString("volumeBarEnd").endsWith("09:55:00+08:00"), "actual period, benchmark and amplitude");
        check(Math.abs(sector.getDouble("relativeFiveDayPct") - (104.6 / 101.5 - 1) * 100) < 1e-9,
                "sector compares price ratio to broad index");
        check(rebound.getLong("validUntilMs") == NOW - 32000 + 60000, "bar rolling at 10:01 expires the actionable result");
        JSONObject fallback = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(fallback, confirmed, members, new HashMap<>(), histories, 5, 1, NOW, Long.MAX_VALUE);
        check(fallback.getJSONArray("sectors").length() == 1 && fallback.getJSONArray("stocks").length() == 0,
                "sector survives missing minute evidence");
        JSONObject missingLevels = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(missingLevels, confirmed, members, minutes, new HashMap<>(), 5, 1, NOW, Long.MAX_VALUE);
        check(missingLevels.getJSONArray("stocks").length() == 0, "missing daily history prevents recommendation");
        JSONObject evidence = histories.get("600007"), hit = evidence.getJSONObject("activity");
        evidence.put("activity", new JSONObject(hit.toString()).put("state", "block"));
        JSONObject noActivity = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(noActivity, confirmed, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(noActivity.getJSONArray("stocks").length() == 0, "relative strength and payoff cannot override failed activity");
        evidence.put("activity", hit);
        minutes.put("600007", volume("600010", 15, 12));
        JSONObject mismatch = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(mismatch, confirmed, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(mismatch.getJSONArray("stocks").length() == 0, "unrelated minute feed cannot confirm the ranked member");
        minutes.put("600007", volume("600007", 999, 1000));
        JSONObject thin = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(thin, confirmed, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(thin.getJSONArray("stocks").length() == 0, "sub-one same-slot volume fails even for a leader");

        List<JSONObject> peers = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String code = String.format(Locale.ROOT, "600%03d", 20 + i);
            peers.add(stock(code, "行业成员" + i, 3.3 - i * 0.2).put("f109", 8 - i * 0.4).put("f6", (20 - i) * 2e7));
            minutes.put(code, volume(code, 12, 12));
            histories.put(code, history(code, 120));
        }
        members.put("BK1000", list(peers.toArray(new JSONObject[0])));
        histories.put("600020", history("600020", 105));
        histories.put("600021", history("600021", 115));
        histories.put("600022", history("600022", 125));
        histories.put("600024", history("600024", 140));
        JSONObject ranked = decision(BOUNCE, BOUNCE);
        MarketRadar.addCandidates(ranked, confirmed, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        JSONArray winners = ranked.getJSONArray("stocks");
        check(winners.length() == 2 && winners.getJSONObject(0).getString("code").equals("600021")
                && winners.getJSONObject(1).getString("code").equals("600022"),
                "low payoff removes the first leader, and a larger payoff cannot overtake a stronger qualified member");
        JSONObject reranked = decision(BOUNCE, BOUNCE);
        histories.put("600020", history("600020", 115));
        MarketRadar.addCandidates(reranked, confirmed, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        winners = reranked.getJSONArray("stocks");
        check(winners.length() == 2 && winners.getJSONObject(0).getString("code").equals("600020")
                && winners.getJSONObject(1).getString("code").equals("600021"), "leaders order by within-industry strength and participation");
        MarketRadar.addCandidates(risk, confirmed, members, minutes, histories, 5, 1, NOW, Long.MAX_VALUE);
        check(risk.getJSONArray("stocks").length() == 0 && risk.getJSONArray("sectors").length() == 0, "risk clears candidates");
        if (args.length > 0 && "--live".equals(args[0])) System.out.println(MarketRadar.load(null).toString());
        System.out.println("Market radar checks passed.");
    }
}
