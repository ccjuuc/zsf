package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Price leadership and traded-value participation within an industry's turnover sample. */
final class ReboundLeaders {
    static final int SAMPLE_LIMIT = 20;
    private static final int MIN_PEERS = 6;
    private static final long FRESH_MS = 180_000;

    private ReboundLeaders() {}

    static final class Ranking {
        final int count;
        private final Map<String, JSONObject> leaders = new HashMap<>();
        Ranking(int count) { this.count = count; }
        JSONObject forCode(String code) { return leaders.get(code); }
    }

    private static final class Member {
        final String code;
        final double day, five, amount, turnover;
        final long stamp;

        Member(String code, double day, double five, double amount, double turnover, long stamp) {
            this.code = code;
            this.day = day;
            this.five = five;
            this.amount = amount;
            this.turnover = turnover;
            this.stamp = stamp;
        }
    }

    private static boolean validReturn(double value) {
        return value > -100 && value <= 999;
    }

    private static Member member(JSONObject row, JSONObject sector, long now) {
        String code = row.optString("f12"), name = row.optString("f14").trim();
        if (name.isEmpty() || name.equals("-") || name.equals("null") || name.length() > 32
                || name.matches(".*\\p{Cntrl}.*") || name.toUpperCase(Locale.ROOT).matches("^(S?\\*?ST|N|C|退市).*")
                || name.endsWith("退")) return null;
        String symbol;
        try { symbol = PhoneMarket.symbol(code); } catch (IOException invalid) { return null; }
        if (row.optInt("f13", -1) != (symbol.startsWith("sh") ? 1 : 0)) return null;
        long stamp = row.optLong("f124", 0) * 1000L;
        if (!PhoneMarket.comparableSnapshot(stamp, now, FRESH_MS)
                || Math.abs(stamp - sector.optLong("timeMs")) >= FRESH_MS) return null;
        double day = row.optDouble("f3"), five = row.optDouble("f109"), amount = row.optDouble("f6");
        double last = row.optDouble("f2"), previous = row.optDouble("f18");
        if (!(validReturn(day) && validReturn(five) && amount > 0 && amount < Double.MAX_VALUE
                && last > 0 && previous > 0 && Math.abs((last / previous - 1) * 100 - day) <= 0.08)) return null;
        double turnover = row.optDouble("f8");
        return new Member(code, day, five, amount, turnover >= 0 && turnover <= 100 ? turnover : Double.NaN, stamp);
    }

    static Ranking rank(JSONArray rows, JSONObject sector, long now) throws JSONException {
        int received = rows == null ? 0 : Math.min(SAMPLE_LIMIT, rows.length());
        if (sector == null || !validReturn(sector.optDouble("changePct")) || !validReturn(sector.optDouble("fiveDayPct"))
                || !PhoneMarket.comparableSnapshot(sector.optLong("timeMs"), now, FRESH_MS)) return new Ranking(0);
        Set<String> codes = new HashSet<>(), duplicates = new HashSet<>();
        List<Member> members = new ArrayList<>();
        for (int i = 0; i < received; i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            if (!codes.add(row.optString("f12"))) duplicates.add(row.optString("f12"));
            Member peer = member(row, sector, now);
            if (peer != null) members.add(peer);
        }
        for (int i = members.size() - 1; i >= 0; i--) {
            if (duplicates.contains(members.get(i).code)) members.remove(i);
        }
        Ranking result = new Ranking(members.size());
        if (!adequateCoverage(result.count, received)) return result;
        int topThird = topThird(result.count);
        long oldest = sector.getLong("timeMs");
        for (Member peer : members) oldest = Math.min(oldest, peer.stamp);
        for (Member stock : members) {
            if (stock.day <= sector.getDouble("changePct") || stock.five <= sector.getDouble("fiveDayPct")
                    || stock.amount < 50_000_000) continue;
            int dayRank = 0, fiveRank = 0, amountRank = 0;
            // Use the last position in each tie. A cluster of identical returns cannot create artificial leaders.
            for (Member peer : members) {
                if (peer.day >= stock.day) dayRank++;
                if (peer.five >= stock.five) fiveRank++;
                if (peer.amount >= stock.amount) amountRank++;
            }
            if (Math.max(dayRank, Math.max(fiveRank, amountRank)) > topThird) continue;
            JSONObject evidence = new JSONObject().put("sampleSize", result.count).put("received", received)
                    .put("dayRank", dayRank).put("fiveDayRank", fiveRank).put("amountRank", amountRank)
                    .put("scope", "行业成交额前20只内的有效样本").put("validUntilMs", oldest + FRESH_MS);
            measureTurnover(evidence, members, stock);
            result.leaders.put(stock.code, evidence);
        }
        return result;
    }

    private static void measureTurnover(JSONObject evidence, List<Member> peers, Member stock) throws JSONException {
        int valid = 0, below = 0, tied = 0;
        for (Member peer : peers) {
            if (Double.isNaN(peer.turnover)) continue;
            valid++;
            if (peer.turnover < stock.turnover) below++;
            if (peer.turnover == stock.turnover) tied++;
        }
        evidence.put("turnoverSampleSize", valid);
        if (Double.isNaN(stock.turnover)) {
            evidence.put("turnoverState","missing");
        } else {
            evidence.put("turnoverPct",stock.turnover);
            if (!adequateCoverage(valid,peers.size())) {
                evidence.put("turnoverState","observed");
            } else {
                evidence.put("turnoverState","ranked").put("turnoverBelow",below).put("turnoverTied",tied)
                        .put("turnoverPercentile",percentile(below,tied,valid));
            }
        }
    }

    private static double percentile(int below, int tied, int size) {
        return 100.0 * (below + (tied - 1) / 2.0) / (size - 1);
    }

    static boolean validTurnover(JSONObject e) {
        if (e == null) return false;
        int size=e.optInt("sampleSize"), valid=e.optInt("turnoverSampleSize",-1);
        if (size < MIN_PEERS || size > SAMPLE_LIMIT || e.optDouble("turnoverSampleSize") != valid || valid < 0 || valid > size) return false;
        boolean ranksAbsent = !e.has("turnoverBelow") && !e.has("turnoverTied") && !e.has("turnoverPercentile");
        String state=e.optString("turnoverState");
        if ("missing".equals(state)) return !e.has("turnoverPct") && ranksAbsent && valid < size;
        double rate=e.optDouble("turnoverPct");
        if (!(rate >= 0 && rate <= 100 && valid >= 1)) return false;
        if ("observed".equals(state)) return ranksAbsent && !adequateCoverage(valid,size);
        int below=e.optInt("turnoverBelow",-1), tied=e.optInt("turnoverTied",-1);
        return "ranked".equals(state) && adequateCoverage(valid,size) && below >= 0 && tied >= 1 && below+tied <= valid
                && e.optDouble("turnoverBelow")==below && e.optDouble("turnoverTied")==tied
                && Math.abs(percentile(below,tied,valid)-e.optDouble("turnoverPercentile")) < 1e-7;
    }

    // Hot turnover and volume alone do not distinguish a leader from a weak rebound.
    private static int participationBand(JSONObject stock) {
        JSONObject evidence = stock.optJSONObject("leaderEvidence");
        if (!(stock.optDouble("volumeRatio") >= 2) || !validTurnover(evidence)
                || !"ranked".equals(evidence.optString("turnoverState")) || evidence.optDouble("turnoverPercentile") < 90) return 0;
        JSONObject recovery = stock.optJSONObject("recovery");
        if (!ReboundRecovery.valid(recovery) || !stock.optString("code").equals(recovery.optString("subjectCode"))
                || !stock.optString("sectorCode").equals(recovery.optString("referenceCode"))
                || Math.abs(TradeTiming.timestamp(stock.optString("asOf")) - recovery.optLong("asOfMs")) >= FRESH_MS) return 0;
        return recovery.optDouble("reboundGapPp") < -1e-8
                && recovery.optJSONObject("subject").optDouble("recoveredPct") < 50-1e-8 ? 1 : 0;
    }

    static int compareParticipationQuality(JSONObject a, JSONObject b) {
        int band=Integer.compare(participationBand(a),participationBand(b));
        if (band != 0) return band;
        double left=a.optDouble("volumeRatio"), right=b.optDouble("volumeRatio");
        boolean knownLeft=left>=1 && left<Double.MAX_VALUE, knownRight=right>=1 && right<Double.MAX_VALUE;
        if (!knownLeft || !knownRight) return Boolean.compare(knownRight,knownLeft);
        return Double.compare(Math.min(right,2),Math.min(left,2));
    }

    static String describeParticipation(JSONObject stock) {
        JSONObject e=stock.optJSONObject("leaderEvidence");
        double ratio=stock.optDouble("volumeRatio");
        String volume=ratio>=0 && ratio<Double.MAX_VALUE ? String.format(Locale.ROOT,"，同刻5分钟量比%.2f倍",ratio) : "";
        if (!validTurnover(e) || "missing".equals(e.optString("turnoverState"))) return "当日累计换手率待核"+volume+"。";
        String rate=String.format(Locale.ROOT,"当日累计换手率%.2f%%",e.optDouble("turnoverPct"));
        if (!"ranked".equals(e.optString("turnoverState"))) return rate+"，同行换手样本不足"+volume+"。";
        double pct=e.optDouble("turnoverPercentile");
        String note=pct>=90 ? (ratio>=2 ? "。高换手伴随放量，分歧或拥挤待核" : "。换手位于样本高位，延续性待核") : "";
        return rate+String.format(Locale.ROOT,"，%d只有效样本中位于%.0f分位",e.optInt("turnoverSampleSize"),pct)+volume+note+"。";
    }

    private static boolean adequateCoverage(int count, int received) {
        return count >= MIN_PEERS && received >= count && received <= SAMPLE_LIMIT && count * 3 >= received * 2;
    }

    private static int topThird(int count) { return (count + 2) / 3; }

    private static boolean inRange(double rank, int last) {
        return rank >= 1 && rank <= last && rank == Math.floor(rank);
    }

    static boolean qualified(JSONObject evidence) {
        if (evidence == null) return false;
        int count = evidence.optInt("sampleSize"), received = evidence.optInt("received");
        if (evidence.optDouble("sampleSize") != count || evidence.optDouble("received") != received
                || !adequateCoverage(count, received)) return false;
        int last = topThird(count);
        return inRange(evidence.optDouble("dayRank"), last) && inRange(evidence.optDouble("fiveDayRank"), last)
                && inRange(evidence.optDouble("amountRank"), last);
    }

    private static double meanRankFraction(JSONObject evidence) {
        if (!qualified(evidence)) return Double.POSITIVE_INFINITY;
        return (evidence.optInt("dayRank") + evidence.optInt("fiveDayRank") + evidence.optInt("amountRank") - 3)
                / (3.0 * (evidence.optInt("sampleSize") - 1));
    }

    /** Ascending mean percentile rank across all three dimensions, then five-day and intraday relative strength. */
    static int compare(JSONObject a, JSONObject b) {
        int rank = Double.compare(meanRankFraction(a.optJSONObject("leaderEvidence")), meanRankFraction(b.optJSONObject("leaderEvidence")));
        if (rank != 0) return rank;
        int participation = compareParticipationQuality(a,b);
        if (participation != 0) return participation;
        int five = Double.compare(b.optDouble("relativeFiveDayPct", 0), a.optDouble("relativeFiveDayPct", 0));
        if (five != 0) return five;
        int day = Double.compare(b.optDouble("relativeDayPct", 0), a.optDouble("relativeDayPct", 0));
        return day != 0 ? day : a.optString("code").compareTo(b.optString("code"));
    }

    static String describe(JSONObject evidence) {
        if (evidence == null) return "";
        return String.format(Locale.ROOT, "行业成交额前20只中，有效%d/%d只；当日强度第%d、五日强度第%d、成交额第%d。",
                evidence.optInt("sampleSize"), evidence.optInt("received"), evidence.optInt("dayRank"),
                evidence.optInt("fiveDayRank"), evidence.optInt("amountRank"));
    }
}
