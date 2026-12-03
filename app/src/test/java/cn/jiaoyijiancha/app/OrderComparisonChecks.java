package cn.jiaoyijiancha.app;

import java.time.LocalDate;
import org.json.JSONArray;
import org.json.JSONObject;

public final class OrderComparisonChecks {
    private static void check(boolean pass,String message){if(!pass)throw new AssertionError(message);}
    private static final String CODE="600001",BOARD="BK0001";
    private static final long AT=TradeTiming.timestamp("2026-11-30T10:16:00+08:00");

    private static JSONArray[] rows(int drop) throws Exception {
        LocalDate date=LocalDate.of(2026,11,27);
        JSONArray[] result=new JSONArray[23];
        for (int i=0;i<result.length;i++) {
            double price=i>=5 ? 100 : i==4 ? 100-drop*.4 : i==3 ? 100-drop : 100-drop+(3-i)*.2;
            result[i]=new JSONArray().put(date.toString()).put(price).put(price).put(price+.1).put(price-.1).put(10000);
            do {date=date.minusDays(1);} while(date.getDayOfWeek().getValue()>5);
        }
        return result;
    }

    private static JSONObject series(String code,double price,boolean live,JSONArray[] rows)throws Exception{
        JSONObject out=new JSONObject().put("code",code).put("name",code).put("available",true).put("close",rows[0].getDouble(2));
        if(live)out.put("intraday",new JSONObject().put("price",price).put("asOf",PhoneMarket.iso(AT)));
        return out;
    }

    public static void main(String[] args)throws Exception{
        JSONArray[] s=rows(10),b=rows(6),m=rows(4);
        JSONObject stock=series(CODE,95,true,s),board=series(BOARD,99,true,b),market=series("000300",98,true,m);
        JSONObject history=OrderComparison.history(CODE,stock,s,board,b,market,m,AT);
        JSONObject quote=new JSONObject().put("code",CODE).put("asOf",PhoneMarket.iso(AT)).put("usableForReview",true).put("turnoverPct",0);
        JSONObject minutes=new JSONObject().put("forStockCode",CODE).put("stock",new JSONObject().put("available",true).put("referenceSessions",4)
                .put("slotVolumeRatio",1.42).put("asOf","2026-11-30 10:15"));
        JSONObject trends=new JSONObject().put("orderRecovery",history);
        JSONObject reviewed=OrderComparison.assemble(CODE,trends,quote,minutes,null);
        check(ReboundRecovery.valid(reviewed.getJSONObject("sectorRecovery")) && ReboundRecovery.valid(reviewed.getJSONObject("stockRecovery")),"both legs available outside the radar list");
        check(Math.abs(reviewed.getJSONObject("stockRecovery").getJSONObject("subject").getDouble("recoveredPct")-50)<1e-7
                && Math.abs(reviewed.getJSONObject("sectorRecovery").getJSONObject("subject").getDouble("recoveredPct")-83.333333)<.0001,"same market anchors for all three layers");
        check(reviewed.has("turnoverPct") && reviewed.getDouble("turnoverPct")==0 && reviewed.getDouble("volumeRatio")==1.42,"observed zero turnover is distinct from missing; complete slot ratio preserved");
        JSONObject rebound=MarketAlertChecks.reboundLeader(AT);
        JSONObject qualifiedBoard=rebound.getJSONArray("sectors").getJSONObject(0);
        qualifiedBoard.put("validUntilMs", AT+90000);
        JSONObject participation=OrderComparison.assemble(CODE,trends,quote,minutes,rebound).getJSONObject("boardParticipation");
        check(BOARD.equals(participation.getString("sectorCode")) && participation.getLong("validUntilMs")==AT+90000
                && participation.getInt("stable")<=participation.getInt("verified") && participation.getDouble("supportAmountPct")>50,
                "a stock outside the radar list can still have exact verified industry participation");
        qualifiedBoard.put("validUntilMs",AT);
        check(!OrderComparison.assemble(CODE,trends,quote,minutes,rebound).has("boardParticipation"),"expired sector evidence cannot support a stock");
        qualifiedBoard.put("validUntilMs",AT+90000);
        qualifiedBoard.getJSONObject("participation").put("sectorCode","BK0812");
        check(!OrderComparison.assemble(CODE,trends,quote,minutes,rebound).has("boardParticipation"),"other sector must not supply breadth");
        JSONObject wire=ModelEvidence.orderComparison(reviewed,true),small=ModelEvidence.orderComparison(reviewed,false);
        check(wire.getJSONObject("stockRecovery").getJSONObject("subject").has("peak") && !small.getJSONObject("stockRecovery").getJSONObject("subject").has("peak"),"PC can recompute from actual prices; GPT receives compact metrics");
        JSONArray[] flatRows=rows(0);
        JSONObject flat=OrderComparison.history(CODE,series(CODE,101,true,flatRows),flatRows,board,b,market,m,AT);
        JSONObject unavailable=OrderComparison.assemble(CODE,new JSONObject().put("orderRecovery",flat),quote,minutes,null);
        check(!unavailable.getJSONObject("stockRecovery").getBoolean("available") && unavailable.getString("summary").contains("回落未达到1%")
                && ModelEvidence.orderComparison(unavailable,false).getJSONObject("stockRecovery").getString("reason").contains(CODE),
                "verified tiny decline retains the actual same-window movement in the report and model evidence");
        flat.getJSONObject("stockRecovery").put("subjectCode","601228");
        check(!OrderComparison.assemble(CODE,new JSONObject().put("orderRecovery",flat),quote,minutes,null).getString("summary").contains("回落未达到1%"),
                "another stock's unavailable numeric observation cannot be reused");
        JSONObject wrong = new JSONObject(history.toString());
        wrong.getJSONObject("stockRecovery").put("referenceCode","BK9999");
        minutes.getJSONObject("stock").put("asOf","2026-11-27 10:15");
        quote.remove("turnoverPct");
        reviewed=OrderComparison.assemble(CODE,new JSONObject().put("orderRecovery",wrong),quote,minutes,null);
        check(!reviewed.getJSONObject("stockRecovery").getBoolean("available") && !reviewed.has("volumeRatio") && !reviewed.has("turnoverPct")
                && reviewed.getString("summary").contains("换手率待核实"),"mismatched industry, stale volume and absent turnover are not treated as observations");
        JSONObject absentBoard=new JSONObject().put("code",BOARD).put("name",BOARD).put("available",false);
        JSONObject partial=new JSONObject().put("orderRecovery",OrderComparison.history(CODE,stock,s,absentBoard,new JSONArray[0],market,m,AT));
        JSONObject alternate=new JSONObject();
        for(JSONArray row:b)alternate.put(row.getString(0),row.getDouble(2));
        JSONObject sector=new JSONObject().put("boardCode",BOARD).put("name",BOARD).put("asOf",PhoneMarket.iso(AT)).put("quoteTimeMs",AT)
                .put("boardLast",99).put("boardPreviousClose",b[0].getDouble(2));
        JSONObject flow=new JSONObject().put("boardCode",BOARD).put("boardName",BOARD).put("verifiedBoardCloses",alternate);
        OrderComparison.fillIndustry(partial,sector,flow,AT);
        check(!partial.getJSONObject("orderRecovery").has("industryFallback") && ReboundRecovery.valid(partial.getJSONObject("orderRecovery").getJSONObject("stockRecovery")),
                "the independently checked official industry closes rescue both legs without sending daily rows to GPT");
        stock.remove("intraday");board.remove("intraday");market.remove("intraday");
        history=OrderComparison.history(CODE,stock,s,board,b,market,m,TradeTiming.timestamp("2026-11-30T09:05:00+08:00"));
        check(history.getString("basis").equals("已完成收盘") && history.getString("asOf").equals("2026-11-27T15:00:00+08:00")
                && ReboundRecovery.valid(history.getJSONObject("stockRecovery")),"premarket uses the preceding verified close and labels it");
        System.out.println("Order recovery and turnover comparison checks passed.");
    }
}
