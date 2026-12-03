package cn.jiaoyijiancha.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import org.json.*;
import java.io.IOException;
import java.util.*;

/** Reconciles complete, ordinary A-share rounds. Each comparison uses the actual previous-close position. */
final class ExposureAttribution {
    private static final String[] PARTS={"market","industry","stock","execution","adjustment"};
    private static final class Gap extends Exception {
        Gap(String reason) { super(reason); }
    }
    private static double money(double v) { return Math.round(v*100)/100.0; }
    private static boolean inRange(String date,String from,String to) {
        return from.isEmpty() || date.compareTo(from)>=0 && date.compareTo(to)<=0;
    }
    static final class Round {
        final String code,first,last;
        final TreeMap<String,JSONArray> trades=new TreeMap<>();
        final long gross;
        Round(JSONObject input) throws JSONException {
            code=input.getString("code");
            JSONArray rows=input.getJSONArray("days");
            for (int i=0;i<rows.length();i++) {
                JSONArray row=rows.getJSONArray(i);
                trades.put(row.getString(0),row);
            }
            first=trades.firstKey(); last=trades.lastKey(); gross=input.getLong("grossCents");
        }
    }
    interface MonthlyBars {
        Map<String,TreeMap<String,double[]>> load(String month,Set<String> symbols) throws Exception;
    }
    static double[] round(Round round,List<String> industry,int universe,MonthlyBars source) throws Exception {
        String symbol="cn_"+round.code;
        Set<String> symbols=new LinkedHashSet<>();
        symbols.add(ExposureQuotes.INDEX);
        symbols.add(symbol);
        symbols.addAll(industry);
        String month=round.first.substring(0,7), endMonth=round.last.substring(0,7);
        long held=0;
        int matched=0;
        double prev=0, previousIndexClose=0;
        double[] sums=new double[PARTS.length];
        while (month.compareTo(endMonth)<=0) {
            Map<String,TreeMap<String,double[]>> bars=source.load(month,symbols);
            TreeMap<String,double[]> market=bars.get(ExposureQuotes.INDEX), stock=bars.get(symbol);
            if (market==null || market.isEmpty() || stock==null || stock.isEmpty()) throw new Gap("个股或指数日线不足");
            for (TreeMap<String,double[]> series:bars.values()) {
                for (String date:series.subMap(round.first,true,round.last,true).keySet())
                    if (!market.containsKey(date)) throw new Gap("指数交易日缺失");
            }
            for (Map.Entry<String,double[]> daily:market.subMap(round.first,true,round.last,true).entrySet()) {
                String date=daily.getKey();
                double[] index=daily.getValue();
                if (previousIndexClose>0 && Math.abs(previousIndexClose-index[4])>.021)
                    throw new Gap("指数前收与前一日收盘不连续");
                double[] bar=stock.get(date);
                if (bar==null) throw new Gap("轮内个股日线缺失");
                double close=bar[1];
                if (held>0) {
                    double peerSum=0;
                    int peers=0;
                    for (String other:industry) {
                        if (symbol.equals(other)) continue;
                        TreeMap<String,double[]> series=bars.get(other);
                        double[] peer=series==null?null:series.get(date);
                        if (peer!=null) { peers++; peerSum+=peer[0]; }
                    }
                    if (peers<3 || 3*(peers+1)<2*universe) throw new Gap("有效同行不足");
                    double m=daily.getValue()[0]/100, p=peerSum/peers/100, s=close/bar[4]-1;
                    double exposure=held*prev;
                    sums[0]+=exposure*m;
                    sums[1]+=exposure*(p-m);
                    sums[2]+=exposure*(s-p);
                    sums[4]+=held*(close-prev)-exposure*s;
                }
                JSONArray trade=round.trades.get(date);
                if (trade!=null) {
                    if (trade.getDouble(5)<bar[2]-.011 || trade.getDouble(6)>bar[3]+.011) throw new Gap("成交价与日线不匹配");
                    long buy=trade.getLong(1), sell=trade.getLong(2);
                    sums[3]+=(buy-sell)*close+(trade.getLong(4)-trade.getLong(3))/100.0;
                    held+=buy-sell;
                    if (held<0) throw new Gap("持仓无法核对");
                    matched++;
                }
                prev=close;
                previousIndexClose=index[1];
            }
            month=ExposureQuotes.nextMonth(month);
        }
        if (matched!=round.trades.size() || held!=0) throw new Gap("买卖日期或数量未对齐");
        double total=0;
        for (double v:sums) total+=v;
        if (Math.abs(total-round.gross/100.0)>.011) throw new Gap("归因金额未对平");
        return sums;
    }

    static JSONObject run(Context ctx,TzzbSync sync,String from,String to,boolean fetch) throws Exception {
        if (!(from.isEmpty() && to.isEmpty()) && !(from.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") &&
                to.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && from.compareTo(to)<=0)) throw new IOException("周期无效");
        JSONObject src=sync.attributionInput();
        if (!src.has("account")) return new JSONObject().put("state","inactive");
        JSONArray inputs=src.optJSONArray("rounds");
        String label=src.optString("accountLabel");
        if (inputs==null) return new JSONObject().put("state","needsLedger").put("reason",src.optString("reason")).put("accountLabel",label);
        List<Round> rounds=new ArrayList<>();
        for (int i=0;i<inputs.length();i++) {
            Round r=new Round(inputs.getJSONObject(i));
            if (inRange(r.last,from,to)) rounds.add(r);
        }
        Collections.sort(rounds,(a,b)->{
            int byDate=b.last.compareTo(a.last);
            return byDate!=0?byDate:a.code.compareTo(b.code);
        });
        int missingLegacy=0, ambiguousLegacy=0;
        JSONArray legacy=src.optJSONArray("legacyUnresolved");
        for (int i=0;legacy!=null && i<legacy.length();i++) {
            JSONObject unknown=legacy.getJSONObject(i);
            if (inRange(unknown.getString("closeDate"),from,to)) {
                if ("ambiguous".equals(unknown.getString("state"))) ambiguousLegacy++; else missingLegacy++;
            }
        }
        int total=rounds.size()+missingLegacy+ambiguousLegacy;
        JSONObject report=new JSONObject().put("state","ready").put("total",total).put("identified",rounds.size())
                .put("accountLabel",label)
                .put("missingLegacy",missingLegacy).put("ambiguousLegacy",ambiguousLegacy);
        if (rounds.isEmpty()) return report;
        JSONObject roster=MonthlyLinkageStore.snapshot(ctx);
        if (roster==null) return report.put("state","needsRoster");
        String vintage=roster.getString("membershipDate");
        String key=src.getString("account")+"|"+from+"|"+to;
        SharedPreferences prefs=ctx.getSharedPreferences("exposure-attribution",Context.MODE_PRIVATE);
        JSONObject old=new JSONObject(prefs.getString(key,"{}"));
        boolean same=vintage.equals(old.optString("membership")) && src.getString("revision").equals(old.optString("revision"))
                && old.optInt("total",-1)==total && old.optInt("identified",-1)==rounds.size()
                && old.optInt("ambiguousLegacy",-1)==ambiguousLegacy && old.has("covered");
        JSONArray carry=old.optJSONArray("subtotal");
        old.remove("subtotal");
        if (!fetch) {
            return same && sync.sameAttributionSource(src)?old.put("accountLabel",label):report;
        }
        JSONObject stocks=roster.getJSONObject("stocks"), sectors=roster.getJSONObject("sectors");
        Map<String,List<String>> groups=new HashMap<>();
        for (Iterator<String> it=stocks.keys();it.hasNext();) {
            String code=it.next(), id=stocks.getJSONObject(code).getString("sector");
            List<String> group=groups.get(id);
            if (group==null) { group=new ArrayList<>(); groups.put(id,group); }
            group.add("cn_"+code);
        }
        ExposureQuotes quotes=new ExposureQuotes(ctx);
        long deadline=SystemClock.elapsedRealtime()+65000L;
        double[] sums=new double[PARTS.length];
        long gross=0;
        int covered=0, processed=0;
        JSONObject gaps=new JSONObject();
        if (same && old.optInt("pending")>0 && carry!=null && carry.length()==sums.length
                && System.currentTimeMillis()-old.optLong("savedAt")<7L*86400000L) {
            processed=rounds.size()-old.getInt("pending");
            covered=old.getInt("covered");
            gross=Math.round(old.getDouble("gross")*100);
            gaps=old.getJSONObject("gaps");
            for (int i=0;i<sums.length;i++) sums[i]=carry.getDouble(i);
        }
        for (;processed<rounds.size();processed++) {
            Round r=rounds.get(processed);
            MonthlyLinkageDownload.checkActive();
            if (SystemClock.elapsedRealtime()>deadline) { report.put("notice","已保存本次进度，可继续核算。"); break; }
            try {
                JSONObject entry=stocks.optJSONObject(r.code);
                if (entry==null) throw new Gap("名册缺少行业");
                if (r.last.compareTo(quotes.cutoff)>0) throw new Gap("收盘日线待发布");
                String id=entry.getString("sector");
                double[] parts=round(r,groups.get(id),sectors.getJSONObject(id).getInt("size"),
                        (month,symbols)->quotes.month(month,symbols,deadline));
                for (int i=0;i<sums.length;i++) sums[i]+=parts[i];
                gross+=r.gross;
                covered++;
            } catch (Gap gap) {
                gaps.put(gap.getMessage(),gaps.optInt(gap.getMessage())+1);
            } catch (IOException | JSONException unavailable) {
                MonthlyLinkageDownload.checkActive();
                report.put("notice","日线下载未完成，已缓存成功批次，可继续核算。"); break;
            }
        }
        report.put("covered",covered).put("pending",rounds.size()-processed).put("gaps",gaps)
                .put("gross",money(gross/100.0)).put("revision",src.getString("revision")).put("membership",vintage);
        if (covered>0) for (int i=0;i<sums.length;i++) report.put(PARTS[i],money(sums[i]));
        MonthlyLinkageDownload.checkActive();
        if (!sync.sameAttributionSource(src)) return new JSONObject().put("state","inactive");
        JSONArray subtotal=new JSONArray();
        for (double v:sums) subtotal.put(v);
        report.put("savedAt",System.currentTimeMillis()).put("subtotal",subtotal);
        prefs.edit().putString(key,report.toString()).apply();
        report.remove("subtotal");
        return report;
    }
}
