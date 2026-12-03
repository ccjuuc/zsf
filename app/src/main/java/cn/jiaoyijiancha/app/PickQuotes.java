package cn.jiaoyijiancha.app;

import java.io.InterruptedIOException;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Exact-window daily evidence. An industry open must come from its own index. */
final class PickQuotes implements PickLedger.Prices {
    private static final String EM = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=";
    private static final String FIELDS = "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56&fqt=0";

    @Override public JSONObject bars(String instrument, String name, String from, String through, long deadline)
            throws JSONException, InterruptedIOException {
        if (instrument.matches("(6[0-9]{5}|(?:00|30)[0-9]{4})")) {
            long end = TrendContext.parse(through + " 16:00", "yyyy-MM-dd HH:mm");
            JSONObject bars = ActivityScreen.evaluationBars(ActivityScreen.history(instrument, end, deadline), instrument, from, through);
            long now = System.currentTimeMillis();
            String settled = PhoneMarket.lastCompletedDay(now-1_800_000L);
            JSONArray bar = bars.optJSONArray(settled);
            if (bar != null && settled.compareTo(from)>0 && PickLedger.possibleLimit(instrument,settled,bar)
                    && System.nanoTime()<deadline) {
                String id=(instrument.startsWith("6") ? "1." : "0.")+instrument;
                String url="https://push2.eastmoney.com/api/qt/stock/get?secid="+id+"&fields=f43,f44,f45,f46,f51,f52,f57,f60,f86,f107&fltt=2";
                addStockLimits(bar,SectorMembers.read(url,deadline),instrument,settled,now);
            }
            return bars;
        }
        boolean index = instrument.equals("INDEX");
        if (!index && !instrument.matches("BK[0-9]{4,6}")) return new JSONObject();
        String id = index ? "1.000001" : "90." + instrument;
        String last = through.replace("-", "");
        // During ordinary daily use this matches the existing 25-session cache exactly.
        String cached = EM + id + "&klt=101&end=20500101&lmt=25" + FIELDS;
        JSONObject result = indexBars(SectorMembers.read(cached, deadline), id, name, from, through);
        if (result.has(from) && result.has(through)) return result;
        if (index) {
            String tx = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=sh000001,day," + from + "," + through + ",50,qfq";
            JSONObject response = SectorMembers.read(tx, deadline);
            JSONObject data = response.optJSONObject("data");
            JSONObject sh = data == null ? null : data.optJSONObject("sh000001");
            JSONObject series = response.optInt("code", -1) == 0 && sh != null
                    ? indexRows(sh.optJSONArray("day"), false, from, through) : new JSONObject();
            if (series.has(from) && series.length() >= result.length()) return series;
        }
        String dated = EM + id + "&klt=101&beg=" + from.replace("-", "") + "&end=" + last + FIELDS;
        JSONObject byDate = indexBars(SectorMembers.read(dated, deadline), id, name, from, through);
        if (byDate.has(from) && byDate.length() >= result.length()) result = byDate;
        if (!index && !(result.has(from) && result.has(through))) {
            // A dated industry quote exposes the official open even when the K-line service is unavailable.
            long now = System.currentTimeMillis();
            String url = "https://push2.eastmoney.com/api/qt/stock/get?secid=" + id
                    + "&fields=f43,f44,f45,f46,f57,f58,f86,f60&fltt=2";
            addSnapshot(result,SectorMembers.read(url,deadline),instrument,name,from,through,now);
            JSONObject closes = SectorOrderFlow.radarCloses(instrument,name,now,deadline);
            if (closes != null) {
                for (Iterator<String> it = closes.keys(); it.hasNext();) {
                    String day = it.next();
                    if (!result.has(day) && day.compareTo(from) >= 0 && day.compareTo(through) <= 0)
                        result.put(day,new JSONArray().put(JSONObject.NULL).put(closes.getDouble(day)));
                }
            }
        }
        return result;
    }

    static boolean sameStockBar(JSONArray first,JSONArray second) {
        if (first==null || second==null) return false;
        for (int i=0;i<5;i++)
            if (!(first.optDouble(i)>0 && Math.abs(first.optDouble(i)-second.optDouble(i))<0.00001)) return false;
        return true;
    }

    // Eastmoney's snapshot fields f51 and f52 refer ONLY to the timestamped session, never earlier history.
    static void addStockLimits(JSONArray bar,JSONObject response,String code,String date,long now) throws JSONException {
        JSONObject data=response.optJSONObject("data");
        if (response.optInt("rc",-1)!=0 || data==null || !code.equals(data.optString("f57"))
                || data.optInt("f107",-1)!=(code.startsWith("6")?1:0)) return;
        long seconds=data.optLong("f86");
        if (seconds<=0 || seconds>now/1000 || !date.equals(PhoneMarket.lastCompletedDay(now-1_800_000L))) return;
        String stamp=PhoneMarket.iso(seconds*1000);
        if (!stamp.startsWith(date+"T") || stamp.substring(11,16).compareTo("15:00")<0) return;
        JSONArray snapshot=new JSONArray();
        for (String field:new String[]{"f46","f43","f44","f45","f60"}) {
            if (!(data.optDouble(field)>0)) return;
            snapshot.put(data.getDouble(field));
        }
        if (!sameStockBar(bar,snapshot)) return;
        double upper=data.optDouble("f51"),lower=data.optDouble("f52"),reference=bar.getDouble(4);
        if (upper>reference && lower>0 && lower<reference && bar.getDouble(2)<=upper && bar.getDouble(3)>=lower)
            bar.put(5,upper).put(6,lower);
    }

    static void addSnapshot(JSONObject result, JSONObject response, String code, String name, String from,
                            String through, long now) throws JSONException {
        JSONObject d = response.optJSONObject("data");
        if (response.optInt("rc",-1) != 0 || d == null || !code.equals(d.optString("f57")) || !name.equals(d.optString("f58"))) return;
        long seconds = d.optLong("f86");
        if (seconds <= 0 || seconds > now / 1000) return;
        String stamp = PhoneMarket.iso(seconds*1000), day = stamp.substring(0,10);
        if (day.compareTo(from)<0 || day.compareTo(through)>0 || stamp.substring(11,16).compareTo("15:00") < 0
                || day.compareTo(PhoneMarket.lastCompletedDay(now - 1_800_000L)) > 0) return;
        double open=d.optDouble("f46"), close=d.optDouble("f43"), high=d.optDouble("f44"), low=d.optDouble("f45");
        if (low > 0 && low <= Math.min(open,close) && high >= Math.max(open,close) && high < 1e8)
            result.put(day,new JSONArray().put(open).put(close).put(high).put(low));
    }

    static JSONObject indexBars(JSONObject response, String id, String name, String from, String through) throws JSONException {
        JSONObject d = response.optJSONObject("data");
        if (response.optInt("rc", -1) != 0 || d == null || !id.equals(d.optString("market") + "." + d.optString("code"))
                || (!name.isEmpty() && !name.equals(d.optString("name")))) return new JSONObject();
        return indexRows(d.optJSONArray("klines"), true, from, through);
    }

    private static JSONObject indexRows(JSONArray rows, boolean csv, String from, String through) throws JSONException {
        JSONObject result = new JSONObject();
        if (rows == null || rows.length() > 100) return result;
        String previous = "";
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = csv ? new JSONArray(java.util.Arrays.asList(rows.optString(i).split(",", -1))) : rows.optJSONArray(i);
            if (row == null || row.length() < 6) return new JSONObject();
            String date = row.optString(0);
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || date.compareTo(previous) <= 0) return new JSONObject();
            previous = date;
            if (date.compareTo(from) < 0 || date.compareTo(through) > 0) continue;
            double open = row.optDouble(1), close = row.optDouble(2), high = row.optDouble(3), low = row.optDouble(4);
            if (!(low > 0 && low <= Math.min(open,close) && high >= Math.max(open,close) && high < 1e8
                    && row.optDouble(5) > 0)) continue;
            result.put(date, new JSONArray().put(open).put(close).put(high).put(low));
        }
        return result;
    }
}
