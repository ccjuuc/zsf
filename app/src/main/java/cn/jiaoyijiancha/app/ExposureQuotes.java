package cn.jiaoyijiancha.app;

import android.content.Context;
import android.util.AtomicFile;
import org.json.*;
import java.io.*;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Public monthly OHLC only. An account's order prices and quantities never enter a quote request. */
final class ExposureQuotes {
    static final String INDEX="zs_000300";
    private final File dir;
    final String cutoff;
    private final Map<String,TreeMap<String,double[]>> memory=
            new LinkedHashMap<String,TreeMap<String,double[]>>(128,.75f,true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String,TreeMap<String,double[]>> e) { return size()>512; }
            };
    ExposureQuotes(Context context) {
        dir=new File(context.getCacheDir(),"attribution-public-bars-v1");
        cutoff=PhoneMarket.lastCompletedDay(System.currentTimeMillis()-30*60000L);
    }
    private String end(String month) {
        Calendar cal=Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        cal.clear();
        cal.set(Integer.parseInt(month.substring(0,4)),Integer.parseInt(month.substring(5,7))-1,1);
        cal.set(Calendar.DAY_OF_MONTH,cal.getActualMaximum(Calendar.DAY_OF_MONTH));
        String last=MonthlyLinkageDownload.date(cal.getTimeInMillis());
        return last.compareTo(cutoff)>0?cutoff:last;
    }
    static String nextMonth(String month) {
        int year=Integer.parseInt(month.substring(0,4)), m=Integer.parseInt(month.substring(5,7));
        return String.format(Locale.US,"%04d-%02d",year+(m==12?1:0),m%12+1);
    }
    static TreeMap<String,double[]> parse(JSONArray rows,String first,String last) {
        TreeMap<String,double[]> bars=new TreeMap<>();
        Set<String> seen=new HashSet<>();
        for (int i=0;i<rows.length();i++) {
            JSONArray row=rows.optJSONArray(i);
            if (row==null) continue;
            String date=row.optString(0), pct=row.optString(4);
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || date.compareTo(first)<0 || date.compareTo(last)>0) continue;
            if (!seen.add(date)) { bars.remove(date); continue; }
            try {
                if (!pct.endsWith("%")) continue;
                double ret=Double.parseDouble(pct.substring(0,pct.length()-1)), open=row.getDouble(1),
                        close=row.getDouble(2), delta=row.getDouble(3), ref=close-delta,
                        low=row.getDouble(5), high=row.getDouble(6);
                if (ref>0 && low>0 && low<=Math.min(close,open) && high>=Math.max(close,open)
                        && row.getDouble(7)>0 && Math.abs(100*delta/ref-ret)<=.00511)
                    bars.put(date,new double[]{ret,close,low,high,ref});
            } catch (JSONException | NumberFormatException ignored) { }
        }
        return bars;
    }
    private File file(String symbol,String end) { return new File(dir,symbol+"-"+end+".json"); }
    private static String sohu(String symbols,String first,String end) {
        return "https://q.stock.sohu.com/hisHq?code="+symbols+"&start="+first.replace("-","")+"&end="+end.replace("-","");
    }
    private static String publicData(String url,int limit,long deadline) throws IOException {
        checkTime(deadline);
        int left=(int)Math.max(1,deadline-android.os.SystemClock.elapsedRealtime());
        HttpsURLConnection http=(HttpsURLConnection)new URL(url).openConnection();
        try {
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(Math.min(left,3500));
            http.setReadTimeout(Math.min(left,5000));
            http.setRequestProperty("User-Agent","Mozilla/5.0");
            if (http.getResponseCode()!=200) throw new IOException("历史日线暂缺");
            try (InputStream in=http.getInputStream()) { return MonthlyLinkageDownload.read(in,limit); }
        } finally { http.disconnect(); }
    }
    private static JSONArray single(String symbol,String first,String end,long deadline) throws IOException,JSONException {
        String code=symbol.substring(3);
        String id=(symbol.equals(INDEX) || code.startsWith("6")?"1.":"0.")+code;
        String url="https://push2his.eastmoney.com/api/qt/stock/kline/get?secid="+id+"&klt=101&beg="
                +first.replace("-","")+"&end="+end.replace("-","")
                +"&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61&fqt=0";
        try {
            JSONObject response=new JSONObject(publicData(url,65536,deadline));
            JSONObject data=response.getJSONObject("data");
            if (response.getInt("rc")!=0 || !code.equals(data.getString("code")) ||
                    data.getInt("market")!=Integer.parseInt(id.substring(0,1))) throw new IOException("历史日线代码不符");
            JSONArray rows=data.getJSONArray("klines"), hq=new JSONArray();
            for (int i=0;i<rows.length();i++) {
                String[] f=rows.getString(i).split(",",-1);
                if (f.length>=10) hq.put(new JSONArray().put(f[0]).put(f[1]).put(f[2]).put(f[9]).put(f[8]+"%")
                        .put(f[4]).put(f[3]).put(f[5]));
            }
            return hq;
        } catch (IOException | JSONException unavailable) { checkTime(deadline); }
        String base=sohu(symbol,first,end);
        for (String flags:new String[]{"&order=A&stat=0&rt=json","&stat=0&order=A&rt=json"}) {
            try {
                JSONArray rows=new JSONArray(publicData(base+flags,65536,deadline));
                if (rows.length()!=1) continue;
                JSONObject record=rows.getJSONObject(0);
                if (!symbol.equals(record.optString("code"))) continue;
                if (record.optInt("status")==0) return record.getJSONArray("hq");
                if (record.optInt("status")==1 || record.optInt("status")==2) return new JSONArray();
            } catch (IOException | JSONException failed) { checkTime(deadline); }
        }
        throw new IOException("该证券暂缺历史日线");
    }
    private static void checkTime(long deadline) throws IOException {
        MonthlyLinkageDownload.checkActive();
        if (android.os.SystemClock.elapsedRealtime()>deadline) throw new IOException("已到本次下载时限");
    }
    private void save(String symbol,String month,String end,JSONArray hq,Map<String,TreeMap<String,double[]>> result) throws JSONException {
        if (hq==null) hq=new JSONArray();
        TreeMap<String,double[]> data=parse(hq,month+"-01",end);
        result.put(symbol,data);
        memory.put(symbol+end,data);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) return;
        AtomicFile cache=new AtomicFile(file(symbol,end));
        FileOutputStream stream=null;
        try {
            stream=cache.startWrite();
            stream.write(new JSONObject().put("hq",hq).toString().getBytes(StandardCharsets.UTF_8));
            cache.finishWrite(stream);
        } catch (IOException failure) { if (stream!=null) cache.failWrite(stream); }
    }
    private TreeMap<String,double[]> read(String symbol,String month,String end) {
        String key=symbol+end;
        TreeMap<String,double[]> hit=memory.get(key);
        if (hit!=null) return hit;
        File path=file(symbol,end);
        if (!path.isFile()) return null;
        try (InputStream input=new AtomicFile(path).openRead()) {
            JSONObject saved=new JSONObject(MonthlyLinkageDownload.read(input,65536));
            TreeMap<String,double[]> data=parse(saved.getJSONArray("hq"),month+"-01",end);
            // Recheck incomplete provider histories, including temporarily empty responses.
            long age=System.currentTimeMillis()-path.lastModified();
            if (saved.optBoolean("unavailable") ? age>180000L : age>14L*86400000L) return null;
            memory.put(key,data);
            return data;
        } catch (IOException | JSONException unreadable) { return null; }
    }
    Map<String,TreeMap<String,double[]>> month(String month,Collection<String> symbols,long deadline) throws Exception {
        String end=end(month), first=month+"-01";
        Map<String,TreeMap<String,double[]>> result=new HashMap<>();
        List<String> missing=new ArrayList<>();
        for (String symbol:symbols) {
            if (!symbol.equals(INDEX) && !symbol.matches("cn_[0-9]{6}")) throw new IOException("行情代码无效");
            TreeMap<String,double[]> bars=read(symbol,month,end);
            if (bars!=null) result.put(symbol,bars); else missing.add(symbol);
        }
        for (int i=0;i<missing.size();i+=32) {
            checkTime(deadline);
            List<String> batch=missing.subList(i,Math.min(i+32,missing.size()));
            String codes=android.text.TextUtils.join(",",batch);
            String url=sohu(codes,first,end)+"&stat=0&order=A&rt=json";
            JSONArray body=new JSONArray();
            try { body=new JSONArray(publicData(url,2*1024*1024,deadline)); }
            catch (IOException | JSONException unavailable) { checkTime(deadline); }
            Set<String> expected=new HashSet<>(batch);
            for (int j=0;j<body.length();j++) {
                JSONObject row=body.getJSONObject(j);
                String symbol=row.getString("code");
                if (!expected.remove(symbol)) throw new IOException("日线批次无法核对");
                int status=row.optInt("status",-1);
                JSONArray hq=row.optJSONArray("hq");
                if (status==1 || status==2) hq=new JSONArray();
                else if (status!=0 || hq==null) throw new IOException("日线来源暂不可用");
                save(symbol,month,end,hq,result);
            }
            for (String symbol:batch) if (expected.contains(symbol)) {
                checkTime(deadline);
                try { save(symbol,month,end,single(symbol,first,end,deadline),result); }
                catch (IOException | JSONException unavailable) {
                    checkTime(deadline);
                    // Back off a failed symbol briefly so a slow provider cannot starve the rest of a large industry.
                    if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) continue;
                    AtomicFile retry=new AtomicFile(file(symbol,end));
                    FileOutputStream stream=null;
                    try {
                        stream=retry.startWrite();
                        stream.write("{\"hq\":[],\"unavailable\":true}".getBytes(StandardCharsets.UTF_8));
                        retry.finishWrite(stream);
                    } catch (IOException ignored) { if (stream!=null) retry.failWrite(stream); }
                }
            }
            if (result.isEmpty()) throw new IOException("两处日线来源暂不可用");
        }
        return result;
    }
}
