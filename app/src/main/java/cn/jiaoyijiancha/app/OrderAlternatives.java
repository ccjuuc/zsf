package cn.jiaoyijiancha.app;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Calendar;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Same-window comparisons for a screenshot, computed after the original order decision. */
final class OrderAlternatives {
    private OrderAlternatives() {}

    static String closeDate(long now) {
        Calendar clock = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        clock.setTimeInMillis(now);
        int minute = PhoneMarket.minutes(clock);
        return !PhoneMarket.session(clock) || minute < 555 || minute >= 900 ? PhoneMarket.lastCompletedDay(now) : "";
    }

    private static long nextAuction(String day) {
        Calendar clock = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        clock.setTimeInMillis(TradeTiming.timestamp(day+"T09:15:00+08:00"));
        do { clock.add(Calendar.DATE,1); } while (!PhoneMarket.session(clock));
        return clock.getTimeInMillis();
    }

    private static boolean closingStamp(long stamp,String day,long now) {
        if (stamp<=0 || stamp>now) return false;
        String iso = PhoneMarket.iso(stamp);
        return iso.startsWith(day+"T") && iso.substring(11,16).compareTo("15:00")>=0;
    }

    static JSONObject closeBasis(JSONObject input,JSONObject radar,long now) throws JSONException {
        String day = closeDate(now);
        if (day.isEmpty() || radar != null && "risk".equals(radar.optString("state")) && !TradeTiming.expiredRadar(radar,now)) return null;
        JSONObject order = input.optJSONObject("order"), quote = input.optJSONObject("market");
        JSONObject index = quote == null ? null : quote.optJSONObject("benchmark");
        if (order == null || index == null || !order.optString("code").equals(quote.optString("code")) || !quote.optBoolean("usableForReview")
                || !closingStamp(TradeTiming.timestamp(quote.optString("asOf")),day,now) || !finite(quote.optDouble("changePct"))
                || !closingStamp(TradeTiming.timestamp(index.optString("asOf")),day,now) || !finite(index.optDouble("changePct"))) return null;
        return new JSONObject().put("targetCode",order.optString("code")).put("date",day).put("side",order.optString("side"))
                .put("sectorCode",sectorCode(input.optJSONObject("sector"),order.optString("code")))
                .put("asOf",quote.optString("asOf")).put("changePct",quote.optDouble("changePct"))
                .put("indexAsOf",index.optString("asOf")).put("indexChangePct",index.optDouble("changePct"));
    }

    static JSONObject recheckClose(JSONObject basis,JSONObject table,long now) throws JSONException {
        String day=closeDate(now), code=basis.optString("targetCode");
        if (day.isEmpty() || !day.equals(basis.optString("date"))) return null;
        JSONObject quote = new JSONObject().put("code",code).put("usableForReview",true)
                .put("asOf",basis.opt("asOf")).put("changePct",basis.opt("changePct"))
                .put("benchmark",new JSONObject().put("asOf",basis.opt("indexAsOf")).put("changePct",basis.opt("indexChangePct")));
        JSONObject input = new JSONObject().put("order",new JSONObject().put("code",code).put("side",basis.opt("side"))).put("market",quote);
        input.put("sector",new JSONObject().put("forStockCode",code).put("boardCode",basis.optString("sectorCode")));
        return closeBasis(input,null,now)==null ? null : evaluate(input,null,table,now);
    }

    static JSONObject evaluate(JSONObject input, JSONObject radar, JSONObject close, long now) throws JSONException {
        JSONObject order = input.optJSONObject("order"), quote = input.optJSONObject("market");
        String code = order == null ? "" : order.optString("code");
        JSONArray rows = new JSONArray();
        JSONObject result = new JSONObject().put("targetCode",code).put("status","none").put("asOf","")
                .put("rows",rows).put("reason","原股行情或对照时点待核，暂无可比备选。");
        if (order == null || !("买入".equals(order.optString("side")) || "卖出".equals(order.optString("side")))
                || quote == null || !code.matches("[0-9]{6}") || !code.equals(quote.optString("code")) || !quote.optBoolean("usableForReview")) return result;
        long quoted = TradeTiming.timestamp(quote.optString("asOf"));
        double original = quote.optDouble("changePct");
        if (!finite(original)) return result;
        JSONObject sector = input.optJSONObject("sector");
        String today = PhoneMarket.iso(now).substring(0,10);
        String day = closeDate(now);
        if (!day.isEmpty()) {
            if (!closingStamp(quoted,day,now)) return result;
            result.put("asOf",day);
            JSONObject index = quote.optJSONObject("benchmark");
            if (radar != null && "risk".equals(radar.optString("state")) && !TradeTiming.expiredRadar(radar,now))
                return result.put("reason","大盘风险信号生效，本次不列换入备选。");
            if (index == null || !closingStamp(TradeTiming.timestamp(index.optString("asOf")),day,now)
                    || !finite(index.optDouble("changePct"))) return result.put("reason","同市场指数收盘行情待核。");
            closeRows(result,close,day,code,original,sectorCode(sector,code));
            if (rows.length()>0) return result.put("validUntilMs",nextAuction(day));
            if (peers(rows,sector,code,now)) return result.put("status","peers").put("session","close").put("validUntilMs",nextAuction(day))
                    .put("reason","收盘同业风险观察，下一时段入场条件待核。");
            return result;
        }
        Calendar clock=Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        clock.setTimeInMillis(now);
        int minute=PhoneMarket.minutes(clock);
        PhoneMarket.Phase phase=PhoneMarket.phase(minute);
        if (phase!=PhoneMarket.Phase.MORNING && phase!=PhoneMarket.Phase.AFTERNOON) {
            if (peers(rows,sector,code,now)) {
                String next=minute<570 ? "09:30:00" : minute<780 ? "13:00:00" : "15:00:00";
                return result.put("status","peers").put("session","reference").put("asOf",PhoneMarket.lastCompletedDay(now))
                        .put("validUntilMs",TradeTiming.timestamp(today+"T"+next+"+08:00"))
                        .put("reason","近60日历史风险比较，换入需重新核对可交易报价、量能和价格空间。");
            }
            return result.put("reason","现有资料未证实有同期风险更低的同业，尚无可核实的换入备选。");
        }
        if (!PhoneMarket.comparableSnapshot(quoted,now,180000)) return result;
        if (radar == null || !radar.optBoolean("live") || radar.optBoolean("expired") || TradeTiming.expiredRadar(radar,now))
            return result.put("reason","缺少当前连续竞价时段的大盘确认，暂无盘中备选。");
        String state = radar.optString("state");
        if ("risk".equals(state)) return result.put("reason","大盘风险信号生效，本次不列换入备选。");
        if (!"watch".equals(state) && !"rebound".equals(state)) return result;
        long at = TradeTiming.timestamp(radar.optString("asOf"));
        // Stop at the exchange session boundary even if the source quote still has time left.
        String endClock = radar.optString("asOf").substring(11,16).compareTo("12:00") < 0 ? "11:30:00" : "14:57:00";
        long limit = Math.min(TradeTiming.timestamp(today+"T"+endClock+"+08:00"),
                Math.min(quoted+180000, Math.min(at+180000,radar.optLong("validUntilMs"))));
        if (limit <= now) return result;
        if ("rebound".equals(state)) {
            JSONArray stocks = radar.optJSONArray("stocks");
            JSONArray candidates = new JSONArray();
            Set<String> seen = new HashSet<>();
            for (int i=0; stocks != null && i<stocks.length(); i++) {
                JSONObject stock = stocks.optJSONObject(i);
                if (stock == null || code.equals(stock.optString("code")) || !ReboundCandidates.leader(radar,stock)) continue;
                long observed = TradeTiming.timestamp(stock.optString("asOf")), expires = stock.optLong("validUntilMs");
                JSONObject board = ReboundCandidates.board(radar,stock);
                double change = stock.optDouble("changePct"), relative = board == null ? Double.NaN : change-board.optDouble("changePct");
                if (!PhoneMarket.comparableSnapshot(observed,now,180000) || observed/60000 != quoted/60000 || now >= expires
                        || !(change-original >= 0.009 && relative > 0) || !seen.add(stock.optString("code"))) continue;
                JSONObject review = AlternativeEntryChecks.live(stock,PhoneMarket.lastCompletedDay(observed));
                review.put("validUntilMs",Math.min(expires,observed+180000)).put("asOf",stock.getString("asOf"));
                append(candidates,stock,stock.optString("sector"),relation(sectorCode(sector,code),stock.optString("sectorCode")),String.format(Locale.ROOT,
                        "同分钟涨幅较原股高 %.2f 个百分点，较本行业高 %.2f 个百分点。",change-original,relative),review);
            }
            // Keep the original radar order among candidates with the same price evidence.
            for (String priceState : new String[]{"pass","unknown","fail"}) {
                for (int i=0; i<candidates.length() && rows.length()<2; i++) {
                    JSONObject row = candidates.getJSONObject(i);
                    if (!priceState.equals(row.getString("priceState"))) continue;
                    rows.put(row);
                    limit = Math.min(limit,row.getLong("validUntilMs"));
                }
            }
            if (rows.length()>0) return result.put("status","live").put("asOf",radar.getString("asOf")).put("validUntilMs",limit)
                    .put("reason","大盘反弹，本轮板块和个股相对强度已核。换入前按各股的价格与仓位条件复核。");
        }
        return watchPeers(result,input,sector,quote,code,state,limit,now);
    }

    private static String sectorCode(JSONObject sector,String code) {
        return sector!=null && code.equals(sector.optString("forStockCode")) ? sector.optString("boardCode") : "";
    }

    private static String relation(String own,String candidate) {
        if (!own.matches("BK[0-9]{4,6}") || !candidate.matches("BK[0-9]{4,6}")) return "unknown";
        return own.equals(candidate) ? "sameSector" : "otherSector";
    }

    private static JSONObject watchPeers(JSONObject out,JSONObject input,JSONObject sector,JSONObject quote,String code,String marketState,long end,long now) throws JSONException {
        String cutoff=quote.optString("asOf"), day=cutoff.substring(0,10);
        out.put("session","live").put("asOf",cutoff).put("validUntilMs",end);
        String board=sectorCode(sector,code);
        JSONObject index=quote.optJSONObject("benchmark");
        boolean indexReady=index!=null && comparable(index.optString("asOf"),cutoff,now) && finite(index.optDouble("changePct"));
        if (indexReady) end=Math.min(end,TradeTiming.timestamp(index.optString("asOf"))+180000);
        double industry=sector!=null && comparable(sector.optString("asOf"),cutoff,now) ? sector.optDouble("boardChangePct") : Double.NaN;
        if (finite(industry)) end=Math.min(end,TradeTiming.timestamp(sector.optString("asOf"))+180000);
        JSONArray rows=out.getJSONArray("rows"), members=sector==null ? null : sector.optJSONArray("peers");
        JSONArray snapshots=sector==null ? null : sector.optJSONArray("observedPeerQuotes");
        List<JSONObject> observations=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        for (int i=0;snapshots!=null && i<snapshots.length();i++) {
            JSONObject peer=snapshots.optJSONObject(i);
            if (peer==null || !peer.optBoolean("usableForCurrentMarket") || !comparable(peer.optString("asOf"),cutoff,now)) continue;
            String id=peer.optString("code");
            JSONObject member=members==null ? null : find(members,id);
            if (member!=null && member.optString("name").equals(peer.optString("name")) && !code.equals(id) && seen.add(id)) observations.add(peer);
        }
        // A current roster can add named peers already priced by this order's batched quote request.
        JSONObject monthly=input.optJSONObject("monthlyLinkage");
        if (!board.isEmpty() && monthly!=null && "ready".equals(monthly.optString("state")) && code.equals(monthly.optString("stockCode"))
                && board.equals(monthly.optString("sectorId")) && day.startsWith(monthly.optString("month")+"-")) {
            JSONArray linked=monthly.optJSONArray("peers");
            for (int i=0;linked!=null && i<linked.length();i++) {
                JSONObject r=linked.optJSONObject(i);
                if (r==null || !(r.optDouble("r")>0) || !comparable(r.optString("quoteAsOf"),cutoff,now)) continue;
                String id=r.optString("id");
                if (!code.equals(id) && finite(r.optDouble("changePct")) && seen.add(id))
                    observations.add(new JSONObject().put("code",id).put("name",r.optString("name")).put("changePct",r.optDouble("changePct")).put("asOf",r.getString("quoteAsOf")));
            }
        }
        double own=quote.optDouble("changePct");
        Collections.sort(observations,(a,b)-> {
            int space=Boolean.compare(b.optBoolean("spacePass"),a.optBoolean("spacePass"));
            if (space!=0) return space;
            int activity=Boolean.compare("pass".equals(b.optString("activity")),"pass".equals(a.optString("activity")));
            if (activity!=0) return activity;
            int volume=Boolean.compare(b.optLong("volumeUntilMs")>now && b.optDouble("volumeRatio")>=1,
                    a.optLong("volumeUntilMs")>now && a.optDouble("volumeRatio")>=1);
            return volume!=0 ? volume : Double.compare(b.optDouble("changePct"),a.optDouble("changePct"));
        });
        Set<String> failed=new HashSet<>();
        for (JSONObject row:observations) {
            String id=row.optString("code");
            if (Boolean.FALSE.equals(row.opt("spacePass")) || "block".equals(row.optString("activity"))
                    || row.optDouble("fiveDayChangePct")>MarketRadar.leaderFiveDayCap(id)+1e-9 || row.optDouble("riskPct")>12+1e-9) failed.add(id);
        }
        String coverage="本轮抽样核到 "+observations.size()+" 只同行的同期报价";
        if (!failed.isEmpty()) coverage+="，"+failed.size()+" 只未通过活跃度、价格空间或防追高条件";
        coverage+="。";
        out.put("coveredPeers",observations.size());
        if (!board.isEmpty() && indexReady) for (JSONObject row:observations) {
            double pct=row.optDouble("changePct");
            String id=row.optString("code"), name=row.optString("name").toUpperCase(Locale.ROOT);
            String peerStamp=row.optString("asOf");
            boolean alignedIndustry=finite(industry) && comparable(peerStamp,sector.optString("asOf"),now);
            if (failed.contains(id) || !comparable(peerStamp,index.optString("asOf"),now)
                    || !(pct>0 && pct<=MarketRadar.leaderDayCap(id) && pct-own>=.009) || alignedIndustry && pct-industry<.009
                    || name.matches("^(S?\\*?ST|N|C|退市).*") || name.endsWith("退")) continue;
            long stamp=TradeTiming.timestamp(peerStamp);
            String advantage=String.format(Locale.ROOT,"涨幅 %+.2f%%，较原股高 %.2f 个百分点",pct,pct-own)
                    +(alignedIndustry ? String.format(Locale.ROOT,"，较板块高 %.2f 个百分点。",pct-industry) : "。板块同期涨幅待核。");
            List<String> missing=new ArrayList<>();
            double ratio=row.optDouble("payoffRatio"), vol=row.optLong("volumeUntilMs")>now ? row.optDouble("volumeRatio") : Double.NaN;
            if (finite(ratio)) advantage+=String.format(Locale.ROOT,"盈亏比 %.2f∶1。",ratio); else missing.add("价格空间");
            if (finite(vol)) advantage+=String.format(Locale.ROOT,"同刻5分钟量比 %.2f 倍%s。",vol,vol<1?"，未放量":""); else missing.add("分时量");
            if ("pass".equals(row.optString("activity"))) advantage+="历史活跃度通过。"; else missing.add("活跃度");
            if (!missing.isEmpty()) {
                for (int i=0;i<missing.size();i++) advantage+=(i==0 ? "" : "、")+missing.get(i);
                advantage+="待核。";
            }
            JSONObject checks = AlternativeEntryChecks.watch(row,alignedIndustry,vol,marketState,PhoneMarket.lastCompletedDay(stamp));
            if (append(rows,row,sector.optString("name"),"sameSector",advantage,checks)) {
                rows.getJSONObject(rows.length()-1).put("asOf",row.getString("asOf"));
                end=Math.min(end,stamp+180000);
                if (finite(vol)) end=Math.min(end,row.getLong("volumeUntilMs"));
            }
            if (rows.length()==2) break;
        }
        if (rows.length()>0) return out.put("status","watchPeers").put("validUntilMs",end)
                .put("reason",coverage+"报价与原股相隔不超过60秒，仅作同行观察，换入条件待核。");
        if (peers(rows,sector,code,now,failed)) return out.put("status","peers").put("asOf",PhoneMarket.lastCompletedDay(now))
                .put("validUntilMs",end).put("reason",coverage+"本轮暂无核实可换入的同行，仅列近60日风险比较。");
        if (board.isEmpty()) return out.put("reason","尚未核准原股所属行业，无法比较同板块备选。");
        if (!indexReady) return out.put("reason","原股与对照指数的报价未对齐，同期风险更低的同行也未核实。");
        return out.put("reason",observations.isEmpty() ? "同行可比报价及更低的同期风险均未核实。"
                : coverage+"本轮尚无适合换入的证据。");
    }

    static boolean comparable(String stamp,String target,long now) {
        long observed=TradeTiming.timestamp(stamp), reference=TradeTiming.timestamp(target);
        return PhoneMarket.comparableSnapshot(observed,now,180000) && PhoneMarket.comparableSnapshot(reference,now,180000)
                && Math.abs(observed-reference)<=60000;
    }

    private static JSONObject closeRows(JSONObject out, JSONObject table,String day,String code,double original,String ownBoard) throws JSONException {
        JSONObject entries = table == null ? null : table.optJSONObject("entryScreen");
        if (entries == null || !day.equals(table.optString("date")) || !day.equals(entries.optString("date"))
                || entries.optInt("version") != StockDiscovery.ENTRY_VERSION)
            return out.put("reason","当日收盘筛选尚未就绪，可到选股中心更新。");
        JSONArray list = entries.optJSONArray("rows"), rows = out.getJSONArray("rows");
        JSONObject verdicts = entries.optJSONObject("byCode");
        if (list == null || verdicts == null) return out.put("reason","同日收盘筛选的逐股核验结果缺失。");
        Set<String> seen = new HashSet<>();
        for (int i=0; i<list.length() && rows.length()<2; i++) {
            JSONObject r = list.optJSONObject(i);
            if (r == null) continue;
            String symbol = r.optString("code");
            JSONObject v = verdicts.optJSONObject(symbol);
            if (code.equals(symbol) || v == null || !"pass".equals(v.optString("state")) || !seen.add(symbol)) continue;
            double change = r.optDouble("dayPct"), ratio = v.optDouble("ratio"), risk = v.optDouble("riskPct"), bias = v.optDouble("bias5Pct");
            double industry = r.optDouble("sectorDayPct");
            if (!finite(industry)) {
                JSONArray sectors = table.optJSONArray("sectors");
                for (int j=0;sectors!=null && j<sectors.length();j++) {
                    JSONObject board = sectors.optJSONObject(j);
                    if (board!=null && r.optString("sectorCode").equals(board.optString("sectorCode"))) {
                        industry=board.optDouble("dayPct");
                        break;
                    }
                }
            }
            if (!(change-original >= .009 && change-industry >= .009 && ratio >= 2 && risk > 0 && risk <= 12 && bias <= 7.5)) continue;
            append(rows,r,r.optString("sectorName"),relation(ownBoard,r.optString("sectorCode")),String.format(Locale.ROOT,
                    "收盘涨幅较原股高 %.2f、较行业高 %.2f 个百分点，测算盈亏比 %.2f∶1。",change-original,change-industry,ratio),AlternativeEntryChecks.close(ratio));
        }
        return rows.length()==0 ? out.put("reason",entries.optInt("pending") > 0 ? "已核样本中暂无符合比较条件的备选，部分收盘数据待补。"
                : "同日已核样本中，暂无通过入场筛选且涨幅强于原股的备选。")
                : out.put("status","close").put("reason","当日收盘观察，下一交易时段须重新核对。");
    }

    private static boolean peers(JSONArray rows,JSONObject sector,String code,long now) throws JSONException {
        return peers(rows,sector,code,now,Collections.emptySet());
    }

    private static boolean peers(JSONArray rows,JSONObject sector,String code,long now,Set<String> excluded) throws JSONException {
        if (sector == null || !code.equals(sector.optString("forStockCode"))) return false;
        JSONObject history = sector.optJSONObject("peerHistory");
        if (history == null) history = sector.optJSONObject("observationPeerHistory");
        if (history == null || !history.optBoolean("available") || !code.equals(history.optString("targetCode"))
                || history.optInt("sessions") != 60 || !PhoneMarket.lastCompletedDay(now).equals(history.optString("to"))) return false;
        JSONArray metrics = history.optJSONArray("rows"), steady = history.optJSONArray("steadierCodes");
        if (metrics == null || steady == null) return false;
        JSONObject target = find(metrics,code);
        if (target == null) return false;
        Set<String> seen = new HashSet<>();
        for (int i=0;i<steady.length() && rows.length()<2;i++) {
            String peer = steady.optString(i);
            JSONObject r = find(metrics,peer);
            if (r == null || code.equals(peer) || excluded.contains(peer) || !seen.add(peer)) continue;
            double v = r.optDouble("annualizedVolatilityPct"), d = r.optDouble("maxDrawdownPct"), ret = r.optDouble("returnPct");
            double tv = target.optDouble("annualizedVolatilityPct"), td = target.optDouble("maxDrawdownPct"), tr = target.optDouble("returnPct");
            if (!(v >= 0 && d >= 0 && v <= tv && d <= td && (v < tv || d < td)) || !finite(ret) || !finite(tr)) continue;
            append(rows,r,sector.optString("name"),"sameSector",String.format(Locale.ROOT,
                    "候选/原股：年化波动 %.2f%%/%.2f%%，最大回撤 %.2f%%/%.2f%%，同期收益 %+.2f%%/%+.2f%%。",v,tv,d,td,ret,tr),AlternativeEntryChecks.history());
        }
        return rows.length()>0;
    }

    private static JSONObject find(JSONArray rows,String code) {
        for (int i=0;i<rows.length();i++) {
            JSONObject row=rows.optJSONObject(i);
            if (row!=null && code.equals(row.optString("code"))) return row;
        }
        return null;
    }

    private static boolean finite(double value) { return !Double.isInfinite(value) && !Double.isNaN(value); }

    private static boolean append(JSONArray rows,JSONObject row,String sector,String relation,String advantage,JSONObject review) throws JSONException {
        String code=row.optString("code"), name=row.optString("name");
        if (!code.matches("[0-9]{6}") || name.isEmpty() || sector.isEmpty()) return false;
        rows.put(review.put("code",code).put("name",name).put("sector",sector).put("relation",relation).put("advantage",advantage));
        return true;
    }
}
