package cn.jiaoyijiancha.app;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Replays a sector base using only the data known at each comparison minute. */
final class ReboundBoardsChecks {
    private static final long OPEN = Instant.parse("2026-11-30T01:30:00Z").toEpochMilli();
    private static final long M = 60_000L, CONFIRM = OPEN + 18*M, AS_OF = OPEN + 25*M;
    private static final String DAY = "2026-11-30";

    private static void check(boolean test, String label) { if (!test) throw new AssertionError(label); }

    private static JSONObject history(double start, double end) throws Exception {
        JSONObject result = new JSONObject();
        LocalDate date = LocalDate.of(2026, 11, 27);
        for (int i = 0; i <= 20; i++) {
            result.put(date.toString(), end + (start-end)*i/20);
            do { date = date.minusDays(1); } while (date.getDayOfWeek().getValue() > 5);
        }
        return result;
    }

    private static final double[] PRICES = {100,99.8,99.6,99.4,99.2,99.0,99.1,99.2,99.3,99.4,
            99.5,99.6,99.7,99.8,99.9,100.0,100.1,100.2,100.3,100.4,100.5,100.6,100.7,100.8,100.9,101.0};

    private static JSONObject minutes(double[] prices) throws Exception {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < prices.length; i++) {
            double p = prices[i];
            rows.put(String.format(Locale.ROOT, "%s 09:%02d,%.2f,%.2f,%.2f,%.2f,120,12000,100", DAY, i+30, p,p,p+.01,p-.01));
        }
        return new JSONObject().put("rc",0).put("data",new JSONObject().put("code","BK1001").put("market",90)
                .put("name","行业甲").put("preClose",100).put("trends",rows));
    }

    private static JSONObject sector() throws Exception {
        return new JSONObject().put("code","BK1001").put("name","行业甲").put("breadthPct",64);
    }

    private static JSONObject evaluate(JSONObject board, JSONObject market, JSONObject minute, long confirm) throws Exception {
        return ReboundBoards.measure(sector(), board, market, minute, confirm, AS_OF, AS_OF+25_000);
    }

    private static void priorSessions() throws Exception {
        JSONObject market = history(104,100), board = history(108,100);
        board.put("2026-11-25",98).put("2026-11-26",99);
        double[] gapUp = new double[26];
        for (int i = 0; i < gapUp.length; i++) gapUp[i] = 101 + .02*i;
        JSONObject pass = evaluate(board, market, minutes(gapUp), CONFIRM);
        check(pass != null && "priorClose".equals(pass.getString("stabilizationFrame"))
                && pass.getLong("stabilizedAtMs") == Instant.parse("2026-11-27T07:00:00Z").toEpochMilli()
                && "2026-11-25".equals(pass.getString("priorBaseDate")) && !pass.has("leadMinutes"),
                "yesterday's independently established recovery survives a gap up without an intraday dip");
        JSONObject priorMarketTurn = new JSONObject(market.toString()).put("2026-11-26",99.5);
        check(evaluate(board,priorMarketTurn,minutes(gapUp),CONFIRM)==null,"benchmark already turned up on the confirmation day");
        priorMarketTurn = new JSONObject(market.toString()).put("2026-11-25",99.5);
        check(evaluate(board,priorMarketTurn,minutes(gapUp),CONFIRM)==null,"benchmark already rose across the two sessions");
        JSONObject noNewLow = new JSONObject(board.toString()).put("2026-11-20",97.9);
        check(evaluate(noNewLow,market,minutes(gapUp),CONFIRM)==null,"two rising closes without a local base");
        JSONObject broken = minutes(gapUp);
        JSONArray ticks = broken.getJSONObject("data").getJSONArray("trends");
        ticks.put(20, ticks.getString(20).replace("101.39,", "97.90,"));
        check(evaluate(board,market,broken,CONFIRM)==null,"intrabar low pierced the prior base despite strong closing minute");
        JSONObject missingOpen = minutes(gapUp);
        missingOpen.getJSONObject("data").getJSONArray("trends").remove(0);
        check(evaluate(board,market,missingOpen,CONFIRM)==null,"cannot certify an all-day hold with opening minute missing");
    }

    private static void formation() throws Exception {
        JSONObject minute = minutes(PRICES), board = history(108,100), flat = history(100,100);
        for (int indexStart : new int[]{99,100,101}) {
            JSONObject result = evaluate(board,history(indexStart,100),minute,CONFIRM);
            check(result != null && "window20".equals(result.getString("formationFrame")),
                    "market now turning can have positive, flat, or negative twenty-session return");
        }
        JSONObject distinctPeak = history(95,100).put("2026-11-09",110).put("2026-11-16",110);
        flat.put("2026-11-09",120);
        JSONObject fromHigh = evaluate(distinctPeak,flat,minute,CONFIRM);
        check(fromHigh != null && "fromHigh".equals(fromHigh.getString("formationFrame"))
                && fromHigh.getString("formationFrom").equals("2026-11-16") && fromHigh.getDouble("formationSectorPct")==-9.09
                && fromHigh.getDouble("formationBenchmarkPct")==0 && fromHigh.getDouble("prior20Pct")==5.26,
                "latest tied closing high, aligned benchmark, fixed-window factual return");
        check(evaluate(distinctPeak,new JSONObject(flat.toString()).put("2026-11-16",112),minute,CONFIRM)==null,
                "from-high board must lag benchmark from board peak, even when overall benchmark is flat");
        board.put("2026-11-16",116);
        check("window20".equals(evaluate(board,flat,minute,CONFIRM).getString("formationFrame")),
                "prefer fixed horizon when both formations qualify");
        JSONObject recovered = history(100,100).put("2026-11-09",81).put(DAY,150);
        check(evaluate(recovered,flat,minute,CONFIRM)==null,"already recovered from past drawdown; today's incomplete high cannot create a decline");
    }

    public static void main(String[] args) throws Exception {
        priorSessions();
        formation();
        JSONObject board = history(108,100), market = history(104,100), minute = minutes(PRICES);
        JSONObject pass = evaluate(board, market, minute, CONFIRM);
        check(pass != null && pass.getBoolean("earlyStabilized"),"qualified earlier recovery");
        check(pass.getString("priorFrom").equals("2026-10-30") && pass.getString("priorThrough").equals("2026-11-27"),"21 exact closes");
        check(pass.getDouble("prior20Pct") == -7.41 && pass.getDouble("benchmarkPrior20Pct") == -3.85,"same-period returns");
        check(pass.getLong("stabilizedAtMs") == OPEN+11*M && pass.getInt("leadMinutes")==7,"first completed recovery, before market");
        check(pass.getLong("boardMinuteAsOfMs")==AS_OF && pass.getLong("validUntilMs")==AS_OF+3*M,"completed minutes only");
        // Same-minute or later board confirmation is not an earlier base.
        check(evaluate(board,market,minute,OPEN+11*M)==null && evaluate(board,market,minute,OPEN+10*M)==null,"strict lead");
        check(evaluate(history(103,100),market,minute,CONFIRM)==null,"no material board decline");
        check(evaluate(history(106,100),history(105,100),minute,CONFIRM)==null,"too little relative weakness");
        JSONObject gapped = new JSONObject(board.toString());
        gapped.remove("2026-11-11");
        check(evaluate(gapped,market,minute,CONFIRM)==null,"historical session gap");
        board.put(DAY,50);
        check(evaluate(board,market,minute,CONFIRM).getDouble("prior20Pct")==-7.41,"intraday data excluded from prior window");
        JSONObject wrong = minutes(PRICES);
        wrong.getJSONObject("data").put("preClose",102);
        check(evaluate(board,market,wrong,CONFIRM)==null,"minute and previous close disagree");
        wrong.getJSONObject("data").put("preClose",100).put("code","BK1002");
        check(evaluate(board,market,wrong,CONFIRM)==null,"wrong board");
        check(ReboundBoards.measure(sector().put("breadthPct",25),board,market,minute,CONFIRM,AS_OF,AS_OF)!=null,
                "daily advancers are descriptive; widespread intraday stabilization is checked from constituent tape");
        double[] failed = PRICES.clone();
        failed[20] = 98.8;
        check(evaluate(board,market,minutes(failed),CONFIRM)==null,"broke the base after initial confirmation");
        failed = PRICES.clone(); failed[24]=99.1;
        check(evaluate(board,market,minutes(failed),CONFIRM)==null,"gave up nearly all of the recovery");
        failed = PRICES.clone(); failed[25]=98.5;
        check(evaluate(board,market,minutes(failed),CONFIRM)!=null,"not-yet-completed reversal does not leak");
        check(ReboundBoards.measure(sector(),board,market,minutes(failed),CONFIRM,AS_OF,AS_OF+M)==null,"later completed new low invalidates the older index snapshot");
        JSONObject missing = minutes(PRICES);
        missing.getJSONObject("data").getJSONArray("trends").remove(12);
        check(evaluate(board,market,missing,CONFIRM)==null,"observation gap after the low");
        check(evaluate(board,market,minutes(java.util.Arrays.copyOf(PRICES,18)),CONFIRM)==null,"early board feed cannot certify the later hold");
        check(ReboundBoards.measure(sector(),board,market,minute,CONFIRM,AS_OF,AS_OF+3*M)==null,"stale common snapshot");
        check(evaluate(board,market,minute,CONFIRM-24*60*M)==null,"different trading date");
    }
}
