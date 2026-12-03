package cn.jiaoyijiancha.app;

import java.time.Instant;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

final class ReboundLeadersChecks {
    private static final long NOW = Instant.parse("2026-11-30T02:01:32Z").toEpochMilli();

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static JSONObject quote(int id, double day, double five, double millions) throws Exception {
        return new JSONObject().put("f12", String.format(Locale.ROOT, "%06d", 600000 + id))
                .put("f14", "股票" + id).put("f13", 1).put("f124", NOW / 1000)
                .put("f2", 100 + day).put("f18", 100).put("f3", day).put("f109", five).put("f6", millions * 1_000_000);
    }

    private static JSONObject sector() throws Exception {
        return new JSONObject().put("changePct", 1.0).put("fiveDayPct", 1.0).put("timeMs", NOW);
    }

    private static JSONArray peers() throws Exception {
        return new JSONArray().put(quote(1, 3.5, 8, 200)).put(quote(2, 3.4, 7.1, 180))
                .put(quote(3, 5, -2, 160)).put(quote(4, 2, 2.5, 170)).put(quote(5, 0, 0, 10))
                .put(quote(6, 2.8, 8.5, 20)).put(quote(7, -3, -6, 60)).put(quote(8, 2, 1.5, 100))
                .put(quote(9, 1, 1, 100));
    }

    private static JSONObject candidate(String code, JSONObject evidence, double five, double payoff) throws Exception {
        return new JSONObject().put("code", code).put("leaderEvidence", evidence).put("relativeFiveDayPct", five)
                .put("relativeDayPct", 1).put("payoff", new JSONObject().put("ratio", payoff));
    }

    private static JSONObject leg(double current) throws Exception {
        return new JSONObject().put("peak",100).put("atMarketLow",90).put("current",current).put("drawdownPct",10)
                .put("recoveredPct",10*(current-90)).put("reboundPct",100*(current/90-1));
    }

    private static JSONObject recovery(double price, double boardPrice) throws Exception {
        JSONObject own=leg(price), board=leg(boardPrice);
        return new JSONObject().put("available",true).put("marketCode","399317").put("subjectCode","600001").put("referenceCode","BK1122")
                .put("peakDate","2026-11-03").put("troughDate","2026-11-25").put("priorThrough","2026-11-27")
                .put("asOfMs",NOW).put("referenceAsOfMs",NOW).put("subject",own).put("reference",board)
                .put("reboundGapPp",own.getDouble("reboundPct")-board.getDouble("reboundPct"))
                .put("recoveryGapPp",own.getDouble("recoveredPct")-board.getDouble("recoveredPct"));
    }

    public static void main(String[] args) throws Exception {
        JSONArray rows = peers();
        ReboundLeaders.Ranking rank = ReboundLeaders.rank(rows, sector(), NOW);
        JSONObject first = rank.forCode("600001"), second = rank.forCode("600002");
        check(rank.count == 9 && first != null && second != null, "rank strong stocks against all comparable peers");
        check(first.getInt("dayRank") == 2 && first.getInt("fiveDayRank") == 2
                && first.getInt("amountRank") == 1, "day, five-day and traded amount have independent ranks");
        check(rank.forCode("600003") == null && rank.forCode("600006") == null,
                "an isolated day spike and low-participation stock both fail");
        check(rank.forCode("600004") == null && rank.forCode("600007") == null,
                "a laggard and an eligibility-filtered runner-up do not inherit leadership");
        check(ReboundLeaders.describe(first).contains("有效9/9") && first.getString("scope").contains("成交额前20"),
                "report the provider sample, not a whole-industry popularity rank");
        check(ReboundLeaders.qualified(first) && !ReboundLeaders.qualified(null)
                        && !ReboundLeaders.qualified(new JSONObject(first.toString()).put("dayRank", 3.5))
                        && !ReboundLeaders.qualified(new JSONObject(first.toString()).put("received", 1))
                        && !ReboundLeaders.qualified(new JSONObject(first.toString()).put("amountRank", 4)),
                "consumers verify coverage and integral ranks within the threshold");
        check(ReboundLeaders.rank(peers(), sector().put("fiveDayPct", 8.0), NOW).forCode("600001") == null,
                "even an excellent peer rank must strictly outperform the sector in both windows");
        JSONArray tie = peers();
        tie.getJSONObject(3).put("f109", 7.1);
        check(ReboundLeaders.rank(tie, sector(), NOW).forCode("600002") == null, "ties spanning the threshold fail closed");

        JSONArray missing = peers();
        missing.getJSONObject(1).put("f124", (NOW - 181000) / 1000);
        missing.getJSONObject(2).put("f109", "-");
        missing.getJSONObject(3).put("f14", "*ST测试");
        ReboundLeaders.Ranking limited = ReboundLeaders.rank(missing, sector(), NOW);
        check(limited.count == 6 && limited.forCode("600001").getInt("received") == 9, "two-thirds coverage boundary");
        missing.getJSONObject(4).put("f2", 11);
        check(ReboundLeaders.rank(missing, sector(), NOW).forCode("600001") == null, "five peers cannot establish leadership");
        JSONArray sparse = peers();
        for (int i = 10; i <= 15; i++) sparse.put(quote(i, 2, 3, 120).put("f6", "-"));
        check(ReboundLeaders.rank(sparse, sector(), NOW).forCode("600001") == null, "too few valid relative to fetched peers");
        JSONArray repeated = peers().put(quote(1, 3.5, 8, 200));
        rank = ReboundLeaders.rank(repeated, sector(), NOW);
        check(rank.count == 8 && rank.forCode("600001") == null, "duplicate codes count neither as peers nor as candidates");
        check(ReboundLeaders.rank(rows, sector().put("timeMs", NOW - 180000), NOW).count == 0,
                "a stale industry comparison cannot qualify");
        JSONArray aging = peers();
        aging.getJSONObject(6).put("f124", (NOW - 178000) / 1000);
        check(ReboundLeaders.rank(aging, sector(), NOW).forCode("600001").getLong("validUntilMs") == NOW + 2000,
                "even a losing peer bounds the lifetime of the leader's rank");
        JSONArray limit = peers();
        for (int i = 10; i <= 21; i++) limit.put(quote(i, 0, 0, 90));
        check(ReboundLeaders.rank(limit, sector(), NOW).count == 20, "a malformed oversized response stays within bounds");

        JSONObject a = candidate("600001", first, 7, 2), b = candidate("600002", second, 6, 20);
        check(ReboundLeaders.compare(a, b) < 0 && ReboundLeaders.compare(b, a) > 0,
                "a high hypothetical payoff cannot outrank stronger confirmed price and participation ranks");
        check(ReboundLeaders.compare(a, candidate("600003", first, 7, 10)) < 0, "code breaks exact ties deterministically");
        check(ReboundLeaders.validTurnover(first) && "missing".equals(first.getString("turnoverState")) && !first.has("turnoverPct"),
                "a missing turnover observation never masquerades as zero");
        JSONArray withRates=peers();
        for (int i=0;i<withRates.length();i++) withRates.getJSONObject(i).put("f8", i==0 ? 4 : i+1);
        JSONObject middle=ReboundLeaders.rank(withRates,sector(),NOW).forCode("600001");
        check(ReboundLeaders.validTurnover(middle) && middle.getDouble("turnoverPct")==4 && middle.getInt("turnoverTied")==2
                        && middle.getDouble("turnoverPercentile")==31.25, "normalize ties at their midpoint; traded amount has its own rank");
        withRates.getJSONObject(0).put("f8",18);
        JSONObject extreme=ReboundLeaders.rank(withRates,sector(),NOW).forCode("600001");
        JSONObject regular=candidate("600001",middle,7,2).put("volumeRatio",1.3);
        JSONObject crowded=candidate("600001",extreme,7,2).put("volumeRatio",3);
        JSONObject equallyActive=new JSONObject(regular.toString()).put("volumeRatio",2);
        crowded.put("asOf",PhoneMarket.iso(NOW)).put("sectorCode","BK1122");
        check(extreme.getDouble("turnoverPercentile")==100 && ReboundLeaders.compareParticipationQuality(equallyActive,crowded)==0
                && ReboundLeaders.describeParticipation(crowded).contains("分歧或拥挤待核"), "no penalty on extreme volume and turnover alone");
        crowded.put("recovery",recovery(94,98));
        check(ReboundLeaders.compareParticipationQuality(equallyActive,crowded)<0, "weak recovery on both axes, high turnover and high volume together lose a tie");
        crowded.put("recovery",recovery(95,98));
        check(ReboundLeaders.compareParticipationQuality(equallyActive,crowded)==0, "50% recovery avoids the caution tie-break");
        crowded.put("recovery",recovery(94,93));
        check(ReboundLeaders.compareParticipationQuality(equallyActive,crowded)==0, "a leading rebound avoids the caution tie-break");
        crowded.put("recovery",recovery(94,98).put("subjectCode","600002"));
        check(ReboundLeaders.compareParticipationQuality(equallyActive,crowded)==0, "another stock cannot provide weak-repair evidence");
        crowded.put("recovery",recovery(94,98)).put("asOf",PhoneMarket.iso(NOW-181000));
        check(ReboundLeaders.compareParticipationQuality(equallyActive,crowded)==0, "stale stock comparison cannot penalize an active leader");
        withRates.getJSONObject(0).put("f8",0.01);
        JSONObject lowRate=ReboundLeaders.rank(withRates,sector(),NOW).forCode("600001");
        check(lowRate.getDouble("turnoverPercentile")==0 && ReboundLeaders.compareParticipationQuality(equallyActive,
                candidate("600001",lowRate,7,2).put("volumeRatio",2))==0, "ordinary and low turnover have identical treatment at equal volume");
        check(ReboundLeaders.compareParticipationQuality(regular,new JSONObject(regular.toString()).put("volumeRatio",1.1))<0,
                "comparable turnover allows measured volume to help break a tie");
        for (int i=3;i<withRates.length();i++) withRates.getJSONObject(i).put("f8","-");
        withRates.getJSONObject(0).put("f8",0);
        JSONObject thin=ReboundLeaders.rank(withRates,sector(),NOW).forCode("600001");
        check(ReboundLeaders.validTurnover(thin) && thin.getDouble("turnoverPct")==0 && thin.getString("turnoverState").equals("observed")
                && !thin.has("turnoverPercentile"), "valid zero is observed; incomplete peers cannot give it a percentile");
        check(!ReboundLeaders.validTurnover(new JSONObject(middle.toString()).put("turnoverPercentile",99)), "reject fabricated percentile");
        System.out.println("ReboundLeadersChecks passed");
    }
}
