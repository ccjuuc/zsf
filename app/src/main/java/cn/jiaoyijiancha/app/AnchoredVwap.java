package cn.jiaoyijiancha.app;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A sector event is observed locally. Only the selected stock's subsequent trades enter its VWAP. */
final class AnchoredVwap {
    static final class Feed { String symbol; volatile JSONObject raw, daily; }
    private AnchoredVwap() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("sector-event-vwap-v1", Context.MODE_PRIVATE);
    }

    static synchronized void observe(Context context, JSONObject radar, long now) {
        if (radar == null || !radar.optBoolean("alertable") || !radar.optBoolean("live")
                || radar.optBoolean("expired") || TradeTiming.expiredRadar(radar,now)) return;
        long stamp = TradeTiming.timestamp(radar.optString("asOf"));
        SharedPreferences store = prefs(context);
        if (stamp <= 0 || stamp > now || stamp < store.getLong("lastSnapshot",0)) return;
        SharedPreferences.Editor edit = store.edit().putLong("lastSnapshot",stamp);
        if ("risk".equals(radar.optString("state"))) {
            edit.putLong("lastRisk",now);
        } else {
            long risk = store.getLong("lastRisk",0);
            JSONArray groups = radar.optJSONArray("sectors");
            for (int i=0; groups!=null && i<groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                if (!ReboundCandidates.sector(radar,group) || radar.optLong("marketConfirmedAtMs") <= risk) continue;
                String board = group.optString("code");
                if (store.getLong("event."+board,0) <= risk) edit.putLong("event."+board,now);
            }
        }
        edit.apply();
    }

    private static JSONObject missing(JSONObject out,String reason) throws JSONException {
        return out.put("available",false).put("reason",reason);
    }

    static synchronized JSONObject read(Context context, String board, String code, JSONObject quote, Feed feed, long now) throws JSONException {
        SharedPreferences store = prefs(context);
        long anchor = store.getLong("event."+board,0);
        if (anchor <= store.getLong("lastRisk",0)) return missing(new JSONObject(),"尚无本机观察到的放量企稳锚点");
        String key = "closed."+code;
        JSONObject prefix = null;
        try { prefix = new JSONObject(store.getString(key,"")); } catch (JSONException ignored) {}
        if (prefix != null && (!board.equals(prefix.optString("board")) || anchor != prefix.optLong("anchor"))) prefix=null;
        JSONObject result = measure(code,quote,feed,anchor,now,prefix);
        JSONObject closed = (JSONObject)result.remove("save");
        if (closed != null && (prefix == null || closed.optString("through").compareTo(prefix.optString("through"))>0)) {
            store.edit().putString(key,closed.put("board",board).put("anchor",anchor).toString()).apply();
        }
        return result;
    }

    private static int minute(String hhmm) {
        return Integer.parseInt(hhmm.substring(0,2))*60 + Integer.parseInt(hhmm.substring(2,4));
    }

    private static String previous(String date) {
        return PhoneMarket.lastCompletedDay(TradeTiming.timestamp(date+"T09:00:00+08:00"));
    }

    private static final class Total {
        double amount, shares, close;
        int estimatedDays;
    }

    static JSONObject measure(String code, JSONObject quote, Feed feed, long anchor, long now, JSONObject prefix) throws JSONException {
        String anchorIso = PhoneMarket.iso(anchor), first = anchorIso.substring(0,10);
        JSONObject out = new JSONObject().put("anchorAt",anchorIso);
        String iso = quote.optString("asOf");
        long asOf = TradeTiming.timestamp(iso);
        if (asOf<=0 || asOf>now || !code.equals(quote.optString("code")) || !quote.optBoolean("usableForReview"))
            return missing(out,"标的或报价时间未核实");
        String day = iso.substring(0,10);
        if (anchor>asOf) return missing(out,"确认后尚无完整成交分钟");
        String effective = PhoneMarket.iso(((anchor+59999)/60000)*60000);
        out.put("from",effective);
        int base = minute(effective.substring(11,16).replace(":",""));
        int end = minute(iso.substring(11,16).replace(":",""));
        // Leave the still-changing minute out. At lunch and after close the last completed endpoint is known.
        end = end>900 || end==900 && now>=asOf+60000 ? 900 :
                end>690 && end<=780 ? 690 : end-1;
        if (end>690 && end<780) end=690;
        if (end<570 || day.equals(first) && end<=base) return missing(out,"确认后尚无完整成交分钟");
        JSONObject raw = feed==null ? null : feed.raw;
        String symbol = feed==null ? "" : feed.symbol;
        JSONObject daily=feed==null ? null : feed.daily;
        if (daily!=null && !code.equals(daily.optString("code"))) daily=null;
        JSONObject data=symbol!=null && symbol.matches("(sh|sz)"+code) && raw!=null && raw.optInt("code",-1)==0 ? raw.optJSONObject("data") : null;
        JSONObject series=data==null ? null : data.optJSONObject(symbol);
        JSONObject quotes=series==null ? null : series.optJSONObject("qt");
        JSONArray q=quotes==null ? null : quotes.optJSONArray(symbol), days=series==null ? null : series.optJSONArray("data");
        if (q==null || !code.equals(q.optString(2)) || days==null || days.length()>5) days=null;
        Map<String,JSONObject> indexed=new HashMap<>();
        for (int i=0;days!=null && i<days.length();i++) {
            JSONObject item=days.optJSONObject(i);
            if (item==null || indexed.put(item.optString("date"),item)!=null) return missing(out,"分时来源存在重复日期");
        }
        // Resume only at a verified previous close. Ignore future/overlapping cached observations.
        String through=prefix==null ? "" : prefix.optString("through");
        boolean resumed=through.compareTo(first)>=0 && (through.compareTo(day)<0 || through.equals(day) && end==900) && prefix.optDouble("shares")>=0
                && prefix.optDouble("amount")>=0 && prefix.optDouble("close")>0;
        String boundary=resumed ? through : previous(first);
        ArrayDeque<String> periods=new ArrayDeque<>();
        for (String d=day; d.compareTo(boundary)>0; d=previous(d)) {
            if (!indexed.containsKey(d.replace("-","")) && (daily==null || !daily.has(d) || d.equals(first) || d.equals(day) && end!=900))
                return missing(out,d+" 缺少成交记录，无法衔接原锚点");
            periods.addFirst(d);
        }
        Total total=new Total();
        if (resumed) {
            total.amount=prefix.optDouble("amount"); total.shares=prefix.optDouble("shares"); total.close=prefix.optDouble("close");
            total.estimatedDays=prefix.optInt("estimatedDays");
        }
        for (String date : periods) {
            JSONObject session=indexed.get(date.replace("-",""));
            JSONObject bar=daily==null ? null : daily.optJSONObject(date);
            double reference=session!=null ? session.optDouble("prec",0) : bar==null ? 0 : bar.optDouble("reference",0);
            if (total.close>0 && Math.abs(reference-total.close)>0.0051)
                return missing(out,date+" 的昨收与上日收盘不符，价格口径待核实");
            int stop=date.equals(day) ? end : 900;
            boolean added=session!=null && add(total,session.optJSONArray("data"),date.equals(first) ? base : -1,stop);
            if (!added && !date.equals(first) && stop==900 && bar!=null && (total.close==0 || Math.abs(total.close-bar.optDouble("reference",0))<=0.0051))
                added=addClosedDay(total,bar);
            if (!added)
                return missing(out,date+" 的分钟端点、成交额或成交股数待核实");
            if (stop==900) out.put("save",new JSONObject().put("through",date).put("shares",total.shares)
                    .put("amount",total.amount).put("close",total.close).put("estimatedDays",total.estimatedDays));
        }
        if (!(total.shares>0 && total.amount>0)) return missing(out,"锚点后尚无有效成交");
        double vwap=total.amount/total.shares;
        String until=String.format(java.util.Locale.ROOT,"%s %02d:%02d",day,end/60,end%60);
        return out.put("available",true).put("asOf",until).put("price",vwap).put("estimatedDays",total.estimatedDays)
                .put("deviationPct",100*(total.close/vwap-1)).put("last",total.close);
    }

    private static boolean addClosedDay(Total total, JSONObject bar) {
        double shares=bar.optDouble("lots")*100, low=bar.optDouble("low"), high=bar.optDouble("high"), close=bar.optDouble("close");
        if (!(shares>0 && low>0 && low<=close && close<=high)) return false;
        double amount=bar.optDouble("amount");
        if (!Double.isNaN(amount)) {
            // Published turnover can be rounded to 100 yuan.
            if (!(amount>0 && amount+50>=low*shares && amount-50<=high*shares)) return false;
        } else {
            amount=shares*(low+high+close)/3;
            total.estimatedDays++;
        }
        total.shares+=shares; total.amount+=amount; total.close=close;
        return true;
    }

    private static boolean add(Total total, JSONArray ticks, int base, int end) {
        if (ticks==null) return false;
        double startLots=0,startAmount=0,prevLots=0,prevAmount=0,last=0;
        int seen=-1;
        boolean found=base<0;
        for (int i=0;i<ticks.length();i++) {
            String[] fields=ticks.optString(i).trim().split("\\s+");
            if (fields.length<4 || !fields[0].matches("([01][0-9]|2[0-3])[0-5][0-9]")) return false;
            int t=minute(fields[0]);
            if (t>end) break;
            if (t<570 || t>690 && t<780) continue;
            if (t<=seen) return false;
            double price,lots,amount;
            try {
                price=Double.parseDouble(fields[1]); lots=Double.parseDouble(fields[2]); amount=Double.parseDouble(fields[3]);
            } catch (NumberFormatException e) {return false;}
            if (!(price>0 && lots>=prevLots && amount>=prevAmount) || Double.isInfinite(price) || Double.isInfinite(amount)
                    || Double.isInfinite(lots) || Math.rint(lots)!=lots || (lots==prevLots)!=(amount==prevAmount)) return false;
            if (lots>prevLots) {
                double paid=(amount-prevAmount)/((lots-prevLots)*100);
                if (paid<price*0.65 || paid>price*1.35) return false;
            }
            if (t==base) {found=true; startLots=lots; startAmount=amount;}
            prevLots=lots; prevAmount=amount; last=price; seen=t;
        }
        if (!found || seen!=end) return false;
        total.shares+=(prevLots-startLots)*100;
        total.amount+=prevAmount-startAmount; total.close=last;
        return true;
    }
}
