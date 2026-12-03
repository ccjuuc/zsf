package cn.jiaoyijiancha.app;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Calendar;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ReboundContextChecks {
    private static final long CLOSE = TradeTiming.timestamp("2026-11-30T15:01:00+08:00");
    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    private static JSONArray bar(String day, double px) {
        return new JSONArray().put(day).put(String.valueOf(px)).put(String.valueOf(px)).put(String.valueOf(px)).put(String.valueOf(px)).put("100");
    }
    private static JSONArray[] prices(long end, double last, double prev, double earlier) {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        cal.setTimeInMillis(end);
        JSONArray[] rows = new JSONArray[23];
        for(int i=0;i<rows.length;i++) {
            double close = i == 0 ? last : i == 1 ? prev : i == 2 ? earlier : 100;
            rows[i] = bar(PhoneMarket.iso(cal.getTimeInMillis()).substring(0,10),close);
            do { cal.add(Calendar.DAY_OF_MONTH,-1); } while (!PhoneMarket.session(cal));
        }
        return rows;
    }
    private static JSONObject layer(String code,String day) throws Exception {
        return new JSONObject().put("available",true).put("name",code).put("code",code).put("asOf",day);
    }
    private static JSONObject closed(JSONArray[] tape, JSONArray[] stock, JSONArray[] board) throws Exception {
        return ReboundContext.observe(stock,board,tape,layer("601228","2026-11-30"),layer("港口","2026-11-30"),layer("000300","2026-11-30"),CLOSE);
    }
    private static void historicalExample(String[] args) throws Exception {
        JSONObject source = new JSONObject(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8));
        JSONArray tape = source.getJSONArray("sh000300");
        for (String symbol : new String[]{"sh601228","sh601880","sh600008"}) {
            JSONArray equity = source.getJSONArray(symbol);
            String code = symbol.substring(2);
            JSONObject quote = layer(code,"2026-11-30").put("asOf","2026-11-30T15:00:00+08:00")
                    .put("last",equity.getJSONArray(equity.length()-1).getString(2))
                    .put("csi300",layer("000300","2026-11-30").put("asOf","2026-11-30T15:00:00+08:00")
                            .put("last",tape.getJSONArray(tape.length()-1).getString(2)));
            TrendContext.History[] raw = {null,null,new TrendContext.History(equity,"腾讯证券日K线"),new TrendContext.History(tape,"腾讯证券日K线")};
            JSONObject observed = TrendContext.assemble(code,quote,new JSONObject(),raw,CLOSE).getJSONObject("reboundWindow");
            if (args.length > 1) {
                String bk = "600008".equals(code) ? "BK1390" : "BK1481";
                JSONObject rawBoard = new JSONObject(new String(Files.readAllBytes(Paths.get(args[1],bk + ".json")),StandardCharsets.UTF_8));
                JSONObject sector = new JSONObject().put("boardCode",bk).put("name",rawBoard.getString("name"))
                        .put("membershipSource","东方财富F10三级行业");
                long replay = TradeTiming.timestamp("2026-12-01T08:00:00+08:00");
                JSONObject flow = SectorOrderFlow.measure(sector,new JSONObject().put("rc",0).put("data",rawBoard),replay);
                ReboundContext.addSectorHistory(observed,flow,sector,replay);
                check(observed.has("sector") && !observed.toString().contains("verifiedBoardCloses"),"settled public board prices join against the correct ranges");
            }
            check(observed.getString("triggerDate").equals("2026-11-27") && observed.getString("priorThrough").equals("2026-11-26")
                    && observed.getString("band").equals("3%"),"case uses Friday trigger and Thursday pre-window");
            System.out.println(code + " " + observed.getString("summary"));
        }
    }
    public static void main(String[] args) throws Exception {
        JSONArray[] stock = prices(CLOSE,102,100,100), board = prices(CLOSE,99,98,98);
        JSONObject deep = closed(prices(CLOSE,95.95,95,95),stock,board);
        check("5%".equals(deep.getString("band")) && deep.getJSONObject("market").getDouble("prior20Pct") == -5
                && deep.getJSONObject("market").getDouble("repairPct") == 1 && "2026-11-27".equals(deep.getString("priorThrough")),
                "exact inclusive percent bounds; exclude trigger return from formation");
        check("3%".equals(closed(prices(CLOSE,98,97,97),stock,board).getString("band"))
                && "3%".equals(closed(prices(CLOSE,98,95.01,95.01),stock,board).getString("band")), "disjoint descriptive bands");
        check(closed(prices(CLOSE,99,97.01,97.01),stock,board)==null
                && closed(prices(CLOSE,95.94,95,95),stock,board)==null, "do not round into either entry threshold");
        JSONObject second = closed(prices(CLOSE,100,98,94),stock,new JSONArray[0]);
        check(second.getString("triggerDate").equals("2026-11-27") && second.getString("priorThrough").equals("2026-11-26")
                && second.getJSONObject("market").getDouble("prior20Pct")==-6 && !second.has("sector"), "day two anchor; sector optional");
        long closeStamp=TradeTiming.timestamp("2026-11-30T15:00:00+08:00");
        JSONObject sectorQuote=new JSONObject().put("name","港口").put("boardCode","BK1481").put("asOf",PhoneMarket.iso(closeStamp))
                .put("quoteTimeMs",closeStamp).put("boardLast",99.3).put("boardPreviousClose",100).put("boardChangePct",-.7);
        ReboundContext.addSectorSpot(second,sectorQuote,CLOSE);
        check(!second.has("sector") && second.getDouble("sectorDayPct")==-.7 && second.getString("summary").contains("指数单日较昨收"),
                "only one verified day's return can supplement missing sector history");
        JSONObject prices=new JSONObject();
        for (JSONArray row : board) prices.put(row.getString(0),row.getDouble(2));
        JSONObject sameBoard=new JSONObject().put("boardName","港口").put("boardCode","BK1481").put("verifiedBoardCloses",prices);
        ReboundContext.addSectorHistory(second,sameBoard,sectorQuote,CLOSE);
        check(second.getJSONObject("sector").has("prior20Pct") && !second.has("sectorDayPct")
                && !second.getString("summary").contains("待核") && !second.has("verifiedBoardCloses"), "aligned board history replaces isolated spot once");
        JSONObject payload=ModelEvidence.compact(new JSONObject().put("trends",new JSONObject().put("reboundWindow",second)));
        check(payload.getJSONObject("trends").getJSONObject("reboundWindow").getJSONObject("market").has("triggerDayPct")
                && !payload.toString().contains("summary"), "compact anchored data reaches GPT without raw history");
        JSONArray[] wrong=prices(CLOSE,102,100,100);
        wrong[13]=bar("2026-01-01",100);
        check(closed(prices(CLOSE,95.95,95,95),wrong,board)==null, "missing/misaligned stock date suppresses comparison");
        long now=TradeTiming.timestamp("2026-11-30T10:21:00+08:00"), friday=TradeTiming.timestamp("2026-11-27T15:00:00+08:00");
        JSONObject s=layer("601228","2026-11-27"), m=layer("000300","2026-11-27"), b=layer("港口","2026-11-27");
        m.put("intraday",new JSONObject().put("asOf",PhoneMarket.iso(now)).put("price",98).put("referenceAsOf","2026-11-27"));
        s.put("intraday",new JSONObject().put("asOf",PhoneMarket.iso(now-1000)).put("price",100.2).put("referenceAsOf","2026-11-27"));
        JSONArray[] prior=prices(friday,96,96,96), target=prices(friday,100,100,100);
        JSONObject live=ReboundContext.observe(target,new JSONArray[0],prior,s,b,m,now);
        check(live.getBoolean("live") && live.getString("triggerDate").equals("2026-11-30")
                && live.getString("summary").contains("盘中"), "fresh provisional observation");
        s.getJSONObject("intraday").put("asOf",PhoneMarket.iso(now-181000));
        check(ReboundContext.observe(target,new JSONArray[0],prior,s,b,m,now)==null, "stale stock has no live indication");
        if (args.length>0) historicalExample(args);
        System.out.println("Pre-repair twenty-session and two-day phase checks passed.");
    }
}
