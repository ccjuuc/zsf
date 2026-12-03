package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;

final class OrderAlternativesChecks {
    private static final String ORIG="601228", DATE="2026-12-02";
    private static final long LIVE=TradeTiming.timestamp(DATE+"T10:15:21+08:00");

    private static void check(boolean ok,String reason) { if (!ok) throw new AssertionError(reason); }
    private static JSONObject input(long stamp,String side) throws Exception {
        return new JSONObject().put("order",new JSONObject().put("code",ORIG).put("side",side))
                .put("market",new JSONObject().put("code",ORIG).put("usableForReview",true)
                        .put("changePct",1).put("asOf",PhoneMarket.iso(stamp)));
    }
    static void live(JSONObject radar,JSONObject stock,long now) throws Exception {
        for (String side:new String[]{"买入","卖出"}) {
            JSONObject ticket=input(now,side);
            JSONObject result=OrderAlternatives.evaluate(ticket,radar,null,now);
            check("live".equals(result.getString("status")) && result.getLong("validUntilMs")<=radar.getLong("validUntilMs")
                    && stock.getString("code").equals(result.getJSONArray("rows").getJSONObject(0).getString("code")),"verified live alternative for "+side);
            String why=result.getJSONArray("rows").getJSONObject(0).getString("advantage");
            check(why.contains("1.30") && why.contains("0.60"),"arithmetic percentage point differences");
            ticket.getJSONObject("market").put("asOf",PhoneMarket.iso(now-60000));
            check(OrderAlternatives.evaluate(ticket,radar,null,now).getJSONArray("rows").length()==0,"mismatched minute");
            ticket.getJSONObject("market").put("asOf",PhoneMarket.iso(now)).put("changePct",9);
            check(OrderAlternatives.evaluate(ticket,radar,null,now).getJSONArray("rows").length()==0,"candidate lagging original");
            check(OrderAlternatives.evaluate(input(now,side),radar,null,radar.getLong("validUntilMs")).getJSONArray("rows").length()==0,"expired live evidence");
        }
    }
    private static JSONObject metric(String code,double vol,double dd,double ret) throws Exception {
        return new JSONObject().put("code",code).put("name",code).put("annualizedVolatilityPct",vol)
                .put("maxDrawdownPct",dd).put("returnPct",ret);
    }
    public static void main(String[] args) throws Exception {
        minuteQuote();
        watchPeers();
        JSONObject watch=new JSONObject().put("asOf",PhoneMarket.iso(LIVE)).put("live",true).put("validUntilMs",LIVE+90000).put("state","watch");
        JSONObject ticket=input(LIVE,"卖出");
        JSONObject peer=new JSONObject().put("available",true).put("targetCode",ORIG).put("sessions",60)
                .put("to",PhoneMarket.lastCompletedDay(LIVE)).put("steadierCodes",new JSONArray().put("600001").put(ORIG).put("600001"))
                .put("rows",new JSONArray().put(metric(ORIG,23,7,5)).put(metric("600001",20,6,-2)));
        JSONObject sector=new JSONObject().put("forStockCode",ORIG).put("name","行业").put("observationPeerHistory",peer);
        ticket.put("sector",sector);
        JSONObject p=OrderAlternatives.evaluate(ticket,watch,null,LIVE);
        check("peers".equals(p.getString("status")) && p.getJSONArray("rows").length()==1
                && p.getJSONArray("rows").getJSONObject(0).getString("advantage").contains("-2.00%/+5.00%"),"risk and return tradeoff");
        check(OrderAlternatives.evaluate(ticket,new JSONObject(watch.toString()).put("state","risk"),null,LIVE).getJSONArray("rows").length()==0,"risk market blocks peer ideas");
        peer.put("to","2026-11-30");
        check(OrderAlternatives.evaluate(ticket,watch,null,LIVE).getJSONArray("rows").length()==0,"historical period mismatch");
        long close=TradeTiming.timestamp(DATE+"T15:10:00+08:00");
        ticket=input(close,"买入");
        JSONObject index=new JSONObject().put("asOf",PhoneMarket.iso(close)).put("changePct",-.1);
        ticket.getJSONObject("market").put("benchmark",index);
        JSONObject entry=new JSONObject().put("code","600001").put("name","个股").put("sectorName","行业").put("sectorCode","BK1234").put("dayPct",3);
        JSONObject verdict=new JSONObject().put("state","pass").put("ratio",2.3).put("riskPct",5).put("bias5Pct",2);
        JSONObject entries=new JSONObject().put("date",DATE).put("version",StockDiscovery.ENTRY_VERSION)
                .put("byCode",new JSONObject().put("600001",verdict)).put("rows",new JSONArray().put(entry));
        JSONObject table=new JSONObject().put("date",DATE).put("entryScreen",entries)
                .put("sectors",new JSONArray().put(new JSONObject().put("sectorCode","BK1234").put("dayPct",2)));
        check("close".equals(OrderAlternatives.evaluate(ticket,null,table,close).getString("status")),"close winner in a slightly down index");
        long nextAuction=TradeTiming.timestamp("2026-12-03T09:15:00+08:00");
        check(OrderAlternatives.evaluate(ticket,null,table,nextAuction-1).getLong("validUntilMs")==nextAuction,"last close remains valid until next auction");
        JSONObject basis=OrderAlternatives.closeBasis(ticket,null,close);
        check(ORIG.equals(basis.getString("targetCode")) && DATE.equals(basis.getString("date"))
                && "close".equals(OrderAlternatives.recheckClose(basis,table,nextAuction-1).getString("status")),"refresh with original price window");
        check(OrderAlternatives.recheckClose(basis,table,nextAuction)==null,"no refresh into next auction");
        check(OrderAlternatives.closeBasis(input(LIVE,"买入"),watch,LIVE)==null,"never reprice live reports using close data");
        check("none".equals(OrderAlternatives.evaluate(ticket,null,table,nextAuction).getString("status")),"auction suppresses last close");
        verdict.put("bias5Pct",8);
        check("none".equals(OrderAlternatives.evaluate(ticket,null,table,close).getString("status")),"overextended");
        verdict.put("bias5Pct",2);
        table.put("date","2026-12-01");
        check("none".equals(OrderAlternatives.evaluate(ticket,null,table,close).getString("status")),"stale close cache");
        check("none".equals(OrderAlternatives.evaluate(ticket,null,null,close).getString("status")),"missing cache");
        peer.put("to",DATE);
        ticket.put("sector",sector);
        check("peers".equals(OrderAlternatives.evaluate(ticket,null,null,close).getString("status")),"same-day close fallback");
        System.out.println("Order alternative checks passed");
    }

    private static void minuteQuote() throws Exception {
        JSONArray fields=new JSONArray().put(1,"同业甲").put(2,"600001").put(3,"10.3").put(4,"10.00")
                .put(30,"20261202101521");
        JSONObject series=new JSONObject().put("qt",new JSONObject().put("sh600001",fields));
        JSONObject feed=new JSONObject().put("code",0).put("data",new JSONObject().put("sh600001",series));
        JSONObject quote=PhoneMarket.fromMinuteFeed(feed,"sh600001",LIVE);
        check(quote.getBoolean("usableForCurrentMarket") && quote.getDouble("changePct")==3 &&
                PhoneMarket.iso(LIVE).equals(quote.getString("asOf")),"same public five-day response supplies identifiable live quote");
        check(PhoneMarket.fromMinuteFeed(feed,"sz000001",LIVE)==null,"another symbol's feed cannot match");
        check(!PhoneMarket.fromMinuteFeed(feed,"sh600001",LIVE+180000).getBoolean("usableForCurrentMarket"),"stale source");
        fields.put(2,"600002");
        check(PhoneMarket.fromMinuteFeed(feed,"sh600001",LIVE)==null,"inner security ID must also match");
    }

    private static void watchPeers() throws Exception {
        long source=LIVE, reported=source+45000;
        JSONObject input=input(source,"买入"), market=input.getJSONObject("market");
        market.put("benchmark",new JSONObject().put("asOf",PhoneMarket.iso(source)).put("changePct",.2));
        JSONObject radar=new JSONObject().put("state","watch").put("live",true).put("asOf",PhoneMarket.iso(source)).put("validUntilMs",source+180000);
        JSONObject candidate=new JSONObject().put("code","600001").put("name","同业甲").put("asOf",PhoneMarket.iso(source+10000))
                .put("usableForCurrentMarket",true).put("changePct",3.1);
        JSONArray members=new JSONArray().put(new JSONObject().put("code","600001").put("name","同业甲"));
        JSONObject sector=new JSONObject().put("boardCode","BK1234").put("name","行业").put("forStockCode",ORIG)
                .put("boardChangePct",2.5).put("asOf",PhoneMarket.iso(source)).put("peers",members).put("observedPeerQuotes",new JSONArray().put(candidate));
        input.put("sector",sector);
        for(String state:new String[]{"watch","rebound"}) for(String side:new String[]{"买入","卖出"}) {
            radar.put("state",state);
            input.getJSONObject("order").put("side",side);
            JSONObject result=OrderAlternatives.evaluate(input,radar,null,reported);
            JSONObject winner=result.getJSONArray("rows").getJSONObject(0);
            check("watchPeers".equals(result.getString("status")) && result.getLong("validUntilMs")==source+180000 &&
                    !winner.getBoolean("entryEligible") && "sameSector".equals(winner.getString("relation")) &&
                    winner.getString("advantage").contains("0.60"),"concurrent same-industry price observation");
        }
        check("none".equals(OrderAlternatives.evaluate(input,radar,null,source+180000).getString("status")),"recommendation expires");
        sector.put("asOf",PhoneMarket.iso(source-55000));
        check(OrderAlternatives.evaluate(input,radar,null,reported).getJSONArray("rows").getJSONObject(0)
                .getString("advantage").contains("板块同期涨幅待核"),"board and candidate are over a minute apart despite sharing a reference");
        sector.put("asOf",PhoneMarket.iso(source));
        candidate.put("asOf",PhoneMarket.iso(source-61000));
        check(OrderAlternatives.evaluate(input,radar,null,reported).getJSONArray("rows").length()==0,"mismatched quotes");
        candidate.put("asOf",PhoneMarket.iso(source)).put("changePct",8);
        check(OrderAlternatives.evaluate(input,radar,null,reported).getJSONArray("rows").length()==0,"overextended");
        candidate.put("changePct",3.1).put("spacePass",false).put("payoffRatio",.82);
        JSONObject failed=OrderAlternatives.evaluate(input,radar,null,reported);
        check(failed.getJSONArray("rows").length()==0 && failed.getInt("coveredPeers")==1 && failed.getString("reason").contains("1 只未通过"),"insufficient reward/risk");
        candidate.put("spacePass",true).put("payoffRatio",3.47).put("volumeRatio",.20).put("volumeUntilMs",reported+18000).put("activity","pass");
        candidate.put("fiveDayChangePct",18.01);
        check(OrderAlternatives.evaluate(input,radar,null,reported).getJSONArray("rows").length()==0,"modest intraday gain after excessive recent runup");
        candidate.put("fiveDayChangePct",18).put("riskPct",12.01);
        check(OrderAlternatives.evaluate(input,radar,null,reported).getJSONArray("rows").length()==0,"overwide downside distance");
        candidate.put("riskPct",12);
        JSONObject filtered=OrderAlternatives.evaluate(input,radar,null,reported);
        String explanation=filtered.getJSONArray("rows").getJSONObject(0).getString("advantage");
        check(filtered.getLong("validUntilMs")==reported+18000 && explanation.contains("3.47") && explanation.contains("0.20 倍，未放量"),"current weak volume, bound to its source expiry");
        check(OrderAlternatives.evaluate(input,radar,null,reported+18000).getJSONArray("rows").getJSONObject(0).getString("advantage").contains("分时量待核"),"elapsed volume evidence omitted");
        radar.put("state","risk");
        check(OrderAlternatives.evaluate(input,radar,null,reported).getJSONArray("rows").length()==0,"suppress during verified risk");
        radar.put("state","watch");
        candidate.put("name","改名待核");
        check(OrderAlternatives.evaluate(input,radar,null,reported).getJSONArray("rows").length()==0,"identity mismatch");
        long pause=TradeTiming.timestamp(DATE+"T12:02:00+08:00");
        candidate.put("name","同业甲");
        check(OrderAlternatives.evaluate(input,radar,null,pause).getJSONArray("rows").length()==0,"no special price scan on break");
        JSONObject steadier=new JSONObject().put("available",true).put("targetCode",ORIG).put("sessions",60)
                .put("to",PhoneMarket.lastCompletedDay(pause)).put("steadierCodes",new JSONArray().put("600001"))
                .put("rows",new JSONArray().put(metric(ORIG,25,7,2)).put(metric("600001",20,4,-5)));
        sector.put("peerHistory",steadier);
        JSONObject history=OrderAlternatives.evaluate(input,null,null,pause);
        check("peers".equals(history.getString("status")) && "reference".equals(history.getString("session"))
                && history.getString("asOf").equals(PhoneMarket.lastCompletedDay(pause)),"reuse existing historical metrics outside continuous session");
    }
}
