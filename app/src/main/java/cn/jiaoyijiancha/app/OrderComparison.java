package cn.jiaoyijiancha.app;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A dated comparison for the actual ticket, including stocks outside the radar shortlist. */
final class OrderComparison {
    private OrderComparison() {}

    static JSONObject missing() throws JSONException {
        return new JSONObject().put("available",false).put("reason","同窗峰谷或同期价格待核实。");
    }

    private static JSONObject closes(JSONArray[] rows) throws JSONException {
        JSONObject out = new JSONObject();
        for (JSONArray row : rows) {
            double low = row.optDouble(4), high = row.optDouble(3), close = row.optDouble(2), open = row.optDouble(1);
            if (!(low > 0 && low <= Math.min(open,close) && Math.max(open,close) <= high && row.optDouble(5) > 0)) continue;
            out.put(row.getString(0),close);
        }
        return out;
    }

    static JSONObject history(String code, JSONObject stock, JSONArray[] stockRows, JSONObject board, JSONArray[] boardRows,
                              JSONObject index, JSONArray[] marketRows, long now) throws JSONException {
        String sectorCode = board.optString("code"), through = PhoneMarket.lastCompletedDay(now);
        JSONObject group = missing(), member = missing();
        JSONObject s = stock.optJSONObject("intraday"), b = board.optJSONObject("intraday"), m = index.optJSONObject("intraday");
        boolean live = b != null && m != null && (s != null || !stock.optBoolean("available"));
        long closeAt = TradeTiming.timestamp(through + "T15:00:00+08:00");
        long sectorAt = live ? TradeTiming.timestamp(b.optString("asOf")) : closeAt;
        long indexAt = live ? TradeTiming.timestamp(m.optString("asOf")) : closeAt;
        long stockAt = live && s != null ? TradeTiming.timestamp(s.optString("asOf")) : closeAt;
        if (sectorCode.matches("BK[0-9]{4,6}") && board.optBoolean("available") && index.optBoolean("available")) {
            long evaluation = live ? now : closeAt;
            group = ReboundRecovery.board(sectorCode,"000300",closes(boardRows),closes(marketRows),
                    live ? b.optDouble("price") : board.optDouble("close"),sectorAt,
                    live ? m.optDouble("price") : index.optDouble("close"),indexAt,evaluation);
            if (ReboundRecovery.valid(group) && stock.optBoolean("available") && (!live || s != null))
                member = ReboundRecovery.paired(code,closes(stockRows),live ? s.optDouble("price") : stock.optDouble("close"),stockAt,group,evaluation);
        }
        JSONObject result=new JSONObject().put("code",code).put("sectorCode",sectorCode).put("sectorName",board.optString("name"))
                .put("benchmarkCode","000300").put("asOf",PhoneMarket.iso(Math.min(indexAt,sectorAt)))
                .put("basis",live ? "盘中快照" : "已完成收盘").put("sectorRecovery",group).put("stockRecovery",member);
        if (!ReboundRecovery.valid(group) && sectorCode.matches("BK[0-9]{4,6}") && boardRows.length<21 && marketRows.length>=21
                && index.optBoolean("available")) {
            result.put("industryFallback",new JSONObject().put("indexCloses",closes(marketRows)).put("stockCloses",closes(stockRows))
                    .put("index",index).put("stock",stock));
        }
        return result;
    }

    /** Reuse already checked alternative index closes when the industry's ordinary K-line feed has a gap. */
    static void fillIndustry(JSONObject trends, JSONObject sector, JSONObject flow, long now) throws JSONException {
        JSONObject own=trends==null?null:trends.optJSONObject("orderRecovery");
        JSONObject backup=own==null?null:own.optJSONObject("industryFallback");
        if(backup==null)return;
        own.remove("industryFallback");
        String board=own.optString("sectorCode"),label=own.optString("sectorName");
        if(flow==null || !board.equals(sector.optString("boardCode")) || !board.equals(flow.optString("boardCode"))
                || !label.equals(sector.optString("name")) || !label.equals(flow.optString("boardName")))return;
        JSONObject closes=flow.optJSONObject("verifiedBoardCloses"),m=backup.getJSONObject("index"),s=backup.getJSONObject("stock");
        if(closes==null)return;
        String through=PhoneMarket.lastCompletedDay(now);
        long closeAt=TradeTiming.timestamp(through+"T15:00:00+08:00"),boardAt=sector.optLong("quoteTimeMs");
        JSONObject mi=m.optJSONObject("intraday"),si=s.optJSONObject("intraday");
        boolean live=mi!=null && (si!=null || !s.optBoolean("available")) && boardAt==TradeTiming.timestamp(sector.optString("asOf"))
                && PhoneMarket.comparableSnapshot(boardAt,now,180000) && Math.abs(closes.optDouble(through)-sector.optDouble("boardPreviousClose"))<=.005001;
        long evaluation=live?now:closeAt;
        if(!live)boardAt=closeAt;
        long indexAt=live?TradeTiming.timestamp(mi.optString("asOf")):closeAt;
        JSONObject group=ReboundRecovery.board(board,"000300",closes,backup.optJSONObject("indexCloses"),live?sector.optDouble("boardLast"):closes.optDouble(through),
                boardAt,live?mi.optDouble("price"):m.optDouble("close"),indexAt,evaluation);
        if(!ReboundRecovery.valid(group))return;
        own.put("sectorRecovery",group).put("basis",live?"盘中快照":"已完成收盘").put("asOf",PhoneMarket.iso(Math.min(boardAt,indexAt)));
        if(s.optBoolean("available") && (!live || si!=null)) own.put("stockRecovery",ReboundRecovery.paired(own.getString("code"),
                backup.optJSONObject("stockCloses"),live?si.optDouble("price"):s.optDouble("close"),
                live?TradeTiming.timestamp(si.optString("asOf")):closeAt,group,evaluation));
    }

    static boolean pair(JSONObject evidence, String subject, String reference) {
        return evidence != null && ReboundRecovery.valid(evidence) && subject.equals(evidence.optString("subjectCode"))
                && reference.equals(evidence.optString("referenceCode"));
    }

    private static JSONObject absence(JSONObject evidence,String subject,String reference,String market) throws JSONException {
        if(evidence==null || !Boolean.FALSE.equals(evidence.opt("available")) || evidence.optString("reason").trim().isEmpty()
                || evidence.has("subjectCode") && !subject.equals(evidence.optString("subjectCode"))
                || evidence.has("referenceCode") && !reference.equals(evidence.optString("referenceCode"))
                || evidence.has("marketCode") && !market.equals(evidence.optString("marketCode"))) return missing();
        return evidence;
    }

    static boolean sameWindow(JSONObject group, JSONObject member) {
        if (!ReboundRecovery.valid(group) || !ReboundRecovery.valid(member)) return false;
        JSONObject board = group.optJSONObject("subject"), reference = member.optJSONObject("reference");
        return group.optString("marketCode").equals(member.optString("marketCode")) && group.optLong("asOfMs")==member.optLong("referenceAsOfMs")
                && board.optDouble("peak")==reference.optDouble("peak") && board.optDouble("atMarketLow")==reference.optDouble("atMarketLow")
                && board.optDouble("current")==reference.optDouble("current") && group.optString("peakDate").equals(member.optString("peakDate"))
                && group.optString("troughDate").equals(member.optString("troughDate"))
                && group.optString("priorThrough").equals(member.optString("priorThrough"));
    }

    static JSONObject radar(String code, JSONObject radar) throws JSONException {
        if (radar == null) return null;
        JSONArray stocks = radar.optJSONArray("stocks"), sectors = radar.optJSONArray("sectors");
        for (int i = 0; stocks != null && i < stocks.length(); i++) {
            JSONObject stock = stocks.optJSONObject(i);
            if (stock == null || !code.equals(stock.optString("code")) || !ReboundCandidates.leader(radar,stock)) continue;
            for (int j = 0; sectors != null && j < sectors.length(); j++) {
                JSONObject group = sectors.optJSONObject(j);
                if (group == null || !stock.optString("sectorCode").equals(group.optString("code"))) continue;
                JSONObject comparison = new JSONObject().put("code",code).put("sectorCode",group.getString("code")).put("sectorName",group.optString("name"))
                        .put("benchmarkCode","399317").put("asOf",radar.optString("asOf")).put("basis","盘中快照")
                        .put("sectorRecovery",group.opt("recovery")).put("stockRecovery",stock.opt("recovery"));
                JSONObject leader = stock.optJSONObject("leaderEvidence");
                if (leader != null && !leader.isNull("turnoverPct")) comparison.put("turnoverPct",leader.getDouble("turnoverPct"))
                        .put("turnoverAsOf",stock.optString("asOf"));
                if (stock.optDouble("volumeRatio") >= 0) comparison.put("volumeRatio",stock.getDouble("volumeRatio"))
                        .put("volumeAsOf",stock.optString("volumeBarEnd")).put("referenceSessions",stock.opt("volumeReferenceDays"));
                return comparison;
            }
        }
        return null;
    }

    private static void addSectorParticipation(JSONObject out, JSONObject radar, long quoteAt) throws JSONException {
        if (radar == null || radar.optBoolean("expired") || quoteAt <= 0) return;
        JSONArray groups = radar.optJSONArray("sectors");
        String board = out.optString("sectorCode");
        long at = TradeTiming.timestamp(radar.optString("asOf"));
        long later = Math.max(quoteAt,at);
        if (!PhoneMarket.comparableSnapshot(Math.min(quoteAt,at),later,180000)) return;
        for (int i = 0; groups != null && i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group == null || !board.equals(group.optString("code")) || !ReboundCandidates.sector(radar,group)) continue;
            long until = Math.min(group.optLong("validUntilMs"),radar.optLong("validUntilMs"));
            if (until <= later) continue;
            JSONObject sample = group.getJSONObject("participation");
            out.put("boardParticipation", new JSONObject().put("sectorCode",board).put("asOfMs",at).put("validUntilMs",until)
                    .put("verified",sample.getInt("verified")).put("stable",sample.getInt("stable"))
                    .put("supportAmountPct",sample.getDouble("supportAmountPct")));
            return;
        }
    }

    static JSONObject assemble(String code, JSONObject trends, JSONObject quote, JSONObject minute, JSONObject radar) throws JSONException {
        JSONObject own = trends == null ? null : trends.optJSONObject("orderRecovery");
        JSONObject candidate = radar(code,radar);
        if (own == null || !code.equals(own.optString("code"))) own = new JSONObject().put("code",code);
        if (candidate != null && (ReboundRecovery.valid(candidate.optJSONObject("stockRecovery"))
                || !ReboundRecovery.valid(own.optJSONObject("stockRecovery")) && ReboundRecovery.valid(candidate.optJSONObject("sectorRecovery"))
                || !own.has("sectorRecovery")))
            own = candidate;
        JSONObject out = new JSONObject(own.toString());
        out.remove("industryFallback");
        String sector = out.optString("sectorCode"), benchmark = out.optString("benchmarkCode");
        JSONObject group = out.optJSONObject("sectorRecovery"), member = out.optJSONObject("stockRecovery");
        if (!pair(group,sector,benchmark)) { group = absence(group,sector,benchmark,benchmark); out.put("sectorRecovery",group); }
        if (!pair(member,code,sector) || !group.optBoolean("available") || !sameWindow(group,member)) {
            out.put("stockRecovery",absence(member,code,sector,benchmark));
        }
        if (candidate!=null) for (String k:new String[]{"turnoverPct","turnoverAsOf","volumeRatio","volumeAsOf","referenceSessions"})
            if (!out.has(k) && candidate.has(k)) out.put(k,candidate.get(k));
        if (quote != null && code.equals(quote.optString("code")) && quote.optBoolean("usableForReview")
                && quote.optDouble("turnoverPct") >= 0 && quote.optDouble("turnoverPct") <= 100)
            out.put("turnoverPct",quote.getDouble("turnoverPct")).put("turnoverAsOf",quote.optString("asOf"));
        JSONObject bar = minute == null || !code.equals(minute.optString("forStockCode")) ? null : minute.optJSONObject("stock");
        long quoteAt = quote==null || !code.equals(quote.optString("code")) || !quote.optBoolean("usableForReview") ? -1 : TradeTiming.timestamp(quote.optString("asOf"));
        addSectorParticipation(out,radar,quoteAt);
        long barAt = bar==null ? -1 : TrendContext.parse(bar.optString("asOf"),"yyyy-MM-dd HH:mm");
        if (barAt > 0 && quoteAt >= barAt && quoteAt-barAt < 7*60000 && bar.optBoolean("available")
                && bar.optInt("referenceSessions") >= 3 && bar.optInt("referenceSessions") <= 4 && bar.optDouble("slotVolumeRatio") >= 0)
            out.put("volumeRatio",bar.getDouble("slotVolumeRatio")).put("volumeAsOf",bar.optString("asOf")).put("referenceSessions",bar.getInt("referenceSessions"));
        return out.put("summary",summary(out));
    }

    private static String comparison(String name, JSONObject pair) {
        if (pair == null || !pair.optBoolean("available"))
            return name + "：" + (pair==null ? "同窗修复比例待核实。" : pair.optString("reason","同窗修复比例待核实。"));
        JSONObject a = pair.optJSONObject("subject"), b = pair.optJSONObject("reference");
        return String.format(Locale.ROOT,"%s收复同期跌幅 %.1f%% / %.1f%%，自低点反弹相差 %+.2f 个百分点。",name,
                a.optDouble("recoveredPct"),b.optDouble("recoveredPct"),pair.optDouble("reboundGapPp"));
    }

    private static String summary(JSONObject out) {
        String board = out.optString("sectorName","");
        if(board.isEmpty())board="行业";
        String benchmark = "399317".equals(out.optString("benchmarkCode")) ? "国证A指" : "000300".equals(out.optString("benchmarkCode")) ? "沪深300" : "大盘";
        JSONObject group = out.optJSONObject("sectorRecovery");
        String when = group != null && group.optBoolean("available") ? group.optString("peakDate") + " 至 " + group.optString("troughDate")
                + " 为大盘回撤窗，比较截至 " + out.optString("asOf").replace('T',' ').replace("+08:00","") + "。" : "";
        String turnover = out.isNull("turnoverPct") ? "当日累计换手率待核实。" : String.format(Locale.ROOT,"%s 累计换手率 %.2f%%。",
                out.optString("turnoverAsOf").replace('T',' ').replace("+08:00",""),out.optDouble("turnoverPct"));
        String volume = out.isNull("volumeRatio") ? "完整5分钟同刻量比待核实。" : String.format(Locale.ROOT,
                "%s 的5分钟成交量为前%d日同刻均量的 %.2f 倍。",out.optString("volumeAsOf"),out.optInt("referenceSessions"),out.optDouble("volumeRatio"));
        return when + comparison(board+" / "+benchmark,group) + comparison("本股 / "+board,out.optJSONObject("stockRecovery")) + turnover + volume;
    }

    static void holdingContext(JSONObject rotation, JSONObject evidence) throws JSONException {
        if (rotation==null || evidence==null || "flat".equals(rotation.optString("holdingState"))) return;
        JSONObject stock=evidence.optJSONObject("stockRecovery");
        if (!ReboundRecovery.valid(stock)) return;
        boolean slower=stock.optDouble("reboundGapPp")<0 && stock.optDouble("recoveryGapPp")<0;
        String note=slower ? "本股自低点的反弹和收复比例均落后于行业，优先复核已有退出条件。" : "本股与行业的修复差异仅供比较，换出仍须依据原退出计划。";
        rotation.put("holdingPlan",rotation.getString("holdingPlan")+note);
    }
}
