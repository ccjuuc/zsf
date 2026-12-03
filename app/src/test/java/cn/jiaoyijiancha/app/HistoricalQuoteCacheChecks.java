package cn.jiaoyijiancha.app;

import java.io.File;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Calendar;
import java.util.TimeZone;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

final class HistoricalQuoteCacheChecks {
    private static final String SYMBOL = "sh600036", URL = ScreenerPayoff.url(SYMBOL);
    private static final long NOW = Instant.parse("2026-11-30T02:20:00Z").toEpochMilli();
    private static long deadline() { return System.nanoTime() + TimeUnit.SECONDS.toNanos(5); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private static JSONObject data(long clock, double price) throws Exception {
        String last = PhoneMarket.lastCompletedDay(clock), today = PhoneMarket.iso(clock).substring(0,10);
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(TradeTiming.timestamp(last + "T10:00:00+08:00"));
        JSONArray rows = new JSONArray();
        for (int i = 24; i >= 0; i--) {
            rows.put(i, new JSONArray().put(PhoneMarket.iso(day.getTimeInMillis()).substring(0,10)).put(price)
                    .put(price).put(price + .3).put(price - .5).put(100));
            do { day.add(Calendar.DATE, -1); } while (!PhoneMarket.session(day));
        }
        if (!last.equals(today)) rows.put(new JSONArray().put(today).put(price+5).put(price+6).put(99).put(0.1).put(351));
        String dateTime = PhoneMarket.iso(clock).substring(0,19).replace("-","").replace(":","").replace("T","");
        JSONArray quote = new JSONArray().put(2,SYMBOL.substring(2)).put(3, last.equals(today) ? price : price+6)
                .put(4,price).put(30,dateTime);
        return new JSONObject().put("code",0).put("data",new JSONObject().put(SYMBOL,
                new JSONObject().put("qfqday",rows).put("qt",new JSONObject().put(SYMBOL,quote))));
    }

    private static JSONObject hist(JSONObject body) throws Exception { return body.getJSONObject("data").getJSONObject(SYMBOL); }
    private static JSONObject read(HistoricalQuoteCache cache, JSONObject data, AtomicInteger trips, long at) throws Exception {
        return cache.read(URL, deadline(), at, (url,budget) -> { trips.incrementAndGet(); return data; });
    }

    private static void checks(File dir) throws Exception {
        HistoricalQuoteCache cache = new HistoricalQuoteCache();
        cache.storage(dir);
        AtomicInteger trips = new AtomicInteger();
        JSONObject feed = data(NOW, 10), first = hist(read(cache, feed, trips, NOW));
        check(first.getJSONArray("qfqday").length()==25 && !first.has("qt"),"remove incomplete bar and live quotes");
        first.getJSONArray("qfqday").remove(0);
        check(hist(read(cache, feed, trips, NOW+2000)).getJSONArray("qfqday").length()==25 && trips.get()==1,"independent memory hit");
        HistoricalQuoteCache restart = new HistoricalQuoteCache();
        restart.storage(dir);
        read(restart,feed,trips,NOW+5000);
        check(trips.get()==1,"disk hit after restart");
        read(restart,feed,trips,NOW+1_810_000);
        check(trips.get()==2,"daily correction TTL");
        long lunch = Instant.parse("2026-11-30T03:31:00Z").toEpochMilli();
        long before = lunch-120000;
        restart = new HistoricalQuoteCache();
        AtomicInteger phases = new AtomicInteger();
        read(restart,data(before,10),phases,before);
        read(restart,data(lunch,10),phases,lunch);
        check(phases.get()==2,"phase invalidation at lunch within TTL");
        long next = NOW + 86400000;
        read(restart,data(next,10),phases,next);
        check(phases.get()==3,"new session invalidates prior close");
        cache.rememberAnchor(SYMBOL,9.6,9.5,NOW+4000,NOW+4000);
        check(read(cache,feed,trips,NOW+4000).length()==0,"corporate action anchor mismatch clears reused history");
        int n=trips.get();
        read(cache,data(NOW+5000,9.5),trips,NOW+5000);
        read(cache,data(NOW+5000,9.5),trips,NOW+8000);
        check(trips.get()==n+1,"new adjusted history supersedes old anchor");
        n=trips.get();
        String minute = ScreenerVolume.url(SYMBOL);
        for(int i=0;i<2;i++) cache.read(minute,deadline(),NOW,(url,d)->{trips.incrementAndGet();return feed;});
        check(trips.get()==n+2,"minute quotes bypass cache");
        HistoricalQuoteCache broken=new HistoricalQuoteCache();
        JSONObject bad=data(NOW,10);
        hist(bad).getJSONArray("qfqday").getJSONArray(10).put(5,0);
        n=trips.get();
        read(broken,bad,trips,NOW); read(broken,bad,trips,NOW+100);
        read(broken,new JSONObject(),trips,NOW+200); read(broken,new JSONObject(),trips,NOW+300);
        check(trips.get()==n+4,"empty and gapped evidence not cached");
        long close = Instant.parse("2026-11-30T07:10:00Z").toEpochMilli();
        JSONObject closed=hist(read(broken,data(close,10),trips,close));
        check(closed.getJSONObject("qt").getJSONArray(SYMBOL).getDouble(3)==10,"closing proof for peer-history validation");
        n=trips.get(); read(broken,data(close,10),trips,close+125000);
        check(trips.get()==n+1,"correction TTL immediately after close");
        File[] files = new File(dir,"public-daily-bars-v1").listFiles();
        for (File f:files) if (f.getName().endsWith(".json")) Files.write(f.toPath(), "bad".getBytes(StandardCharsets.UTF_8));
        restart=new HistoricalQuoteCache(); restart.storage(dir);
        n=trips.get(); read(restart,feed,trips,NOW); check(trips.get()==n+1,"corrupt disk file fetched again");
    }

    private static void singleFlight() throws Exception {
        HistoricalQuoteCache cache=new HistoricalQuoteCache();
        AtomicInteger trips = new AtomicInteger();
        JSONObject source=data(NOW,10);
        CountDownLatch started=new CountDownLatch(1), finish=new CountDownLatch(1), follower=new CountDownLatch(1);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            HistoricalQuoteCache.Fetch fetch=(u,d)->{
                trips.incrementAndGet(); started.countDown();
                try { finish.await(2,TimeUnit.SECONDS); } catch (InterruptedException e) {throw new InterruptedIOException();}
                return source;
            };
            Future<JSONObject> one=pool.submit(()->cache.read(URL,deadline(),NOW,fetch));
            started.await();
            Future<JSONObject> two=pool.submit(()->{follower.countDown(); return cache.read(URL,deadline(),NOW+500,fetch);});
            follower.await();
            finish.countDown();
            check(one.get().length()>0 && two.get().length()>0 && trips.get()==1, "single shared public fetch");
        } finally { pool.shutdownNow(); }
    }

    private static void windowsAndSources() throws Exception {
        HistoricalQuoteCache cache = new HistoricalQuoteCache();
        String longer = URL.replace(",25,qfq", ",90,qfq");
        JSONArray series = new JSONArray(), chinaRows = new JSONArray();
        Calendar date = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        date.setTimeInMillis(TradeTiming.timestamp("2026-11-27T10:00:00+08:00"));
        for (int i=79;i>=0;i--) {
            String day = PhoneMarket.iso(date.getTimeInMillis()).substring(0,10);
            series.put(i,new JSONArray().put(day).put(10).put(10).put(11).put(9).put(1000));
            chinaRows.put(i, day+",10,10,11,9,1000,0,0");
            do {date.add(Calendar.DAY_OF_MONTH,-1);} while(!PhoneMarket.session(date));
        }
        JSONObject tencent = data(NOW,10); hist(tencent).put("qfqday",series);
        AtomicInteger trips=new AtomicInteger();
        HistoricalQuoteCache.Fetch tx=(u,d)->{trips.incrementAndGet();return tencent;};
        cache.read(longer,deadline(),NOW,tx);
        JSONArray clipped=hist(cache.read(URL,deadline(),NOW+2000,tx)).getJSONArray("qfqday");
        check(trips.get()==1 && clipped.length()==25 && clipped.getJSONArray(0).getString(0).equals(series.getJSONArray(55).getString(0)),
                "shorter forward-adjusted history reuses full completed window");
        String rawUrl="https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=1.600036&klt=101&end=20261127&lmt=185"
                +"&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f59,f60&fqt=0";
        JSONObject east=new JSONObject().put("rc",0).put("data",new JSONObject().put("code","600036").put("market",1).put("name","样本").put("klines",chinaRows));
        JSONArray nativeAmount=new JSONArray();
        for(int i=0;i<chinaRows.length();i++) nativeAmount.put(chinaRows.getString(i).replace(",1000,0,0",",1000,1234567,0,0"));
        JSONObject modern=new JSONObject(east.toString());
        modern.getJSONObject("data").put("klines",nativeAmount);
        AtomicInteger modernTrips=new AtomicInteger();
        HistoricalQuoteCache.Fetch modernFetch=(url,d)->{modernTrips.incrementAndGet();return modern;};
        String amountUrl=rawUrl.replace("f59,f60&","f59,f60,f57&");
        JSONObject firstAmount=cache.read(amountUrl,deadline(),NOW,modernFetch);
        JSONObject secondAmount=cache.read(amountUrl,deadline(),NOW+1000,modernFetch);
        check(modernTrips.get()==1 && firstAmount.getJSONObject("data").getJSONArray("klines").getString(75).endsWith(",1000,0,0,1234567")
                && ActivityScreen.measure(secondAmount,"600036",NOW).getJSONObject("priorAmount").getDouble("recentMeanYuan")==1234567,
                "canonical Eastmoney f57 is moved behind the original eight fields, stays in yuan, and survives cache reuse");
        HistoricalQuoteCache.Fetch em=(u,d)->{trips.incrementAndGet();return east;};
        cache.read(rawUrl,deadline(),NOW,em);
        JSONObject actual=cache.read(rawUrl,deadline(),NOW+2000,em);
        check(trips.get()==2 && actual.getJSONObject("data").getJSONArray("klines").getString(75).endsWith(",0,0"),"raw change fields isolated from adjusted short window");
        HistoricalQuoteCache bad=new HistoricalQuoteCache();
        chinaRows.put(75,chinaRows.getString(75).replace(",1000,0,0",",1000,8,0"));
        bad.read(rawUrl,deadline(),NOW,em); bad.read(rawUrl,deadline(),NOW+1000,em);
        check(trips.get()==4,"raw percentage and reported absolute change must agree before caching");
    }

    private static void live() throws Exception {
        HistoricalQuoteCache cache = new HistoricalQuoteCache();
        AtomicInteger trips = new AtomicInteger();
        HistoricalQuoteCache.Fetch fetch=(u,d)->{trips.incrementAndGet();return SectorMembers.fetchPublic(u,d);};
        long start=System.currentTimeMillis();
        JSONObject one=cache.read(URL,deadline(),start,fetch);
        JSONObject two=cache.read(URL,deadline(),System.currentTimeMillis(),fetch);
        check(trips.get()==1 && hist(one).getJSONArray("qfqday").toString().equals(hist(two).getJSONArray("qfqday").toString()), "live cache hit");
        JSONArray bars=hist(two).getJSONArray("qfqday");
        System.out.println("Public history two reads, HTTP calls "+trips.get()+", completed through "+bars.getJSONArray(bars.length()-1).getString(0));
        Calendar startDay=Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        startDay.setTimeInMillis(System.currentTimeMillis()); startDay.add(Calendar.MONTH,-6); startDay.add(Calendar.DATE,-7);
        String startDate=PhoneMarket.iso(startDay.getTimeInMillis()).substring(0,10).replace("-","");
        String end=PhoneMarket.lastCompletedDay(System.currentTimeMillis()).replace("-","");
        String sohu="https://q.stock.sohu.com/hisHq?code=cn_600036&start="+startDate+"&end="+end+"&stat=0&order=A&rt=json";
        int n=trips.get();
        JSONObject raw=cache.read(sohu,deadline(),System.currentTimeMillis(),fetch);
        JSONObject reused=cache.read(sohu,deadline(),System.currentTimeMillis(),fetch);
        check(trips.get()==n+1 && raw.getJSONArray("hq").length()>=60
                && reused.getJSONArray("hq").length()==raw.getJSONArray("hq").length(),"six-month public raw change cache hit");
        System.out.println("Sohu long-window two reads, HTTP calls "+(trips.get()-n)+", completed rows "+raw.getJSONArray("hq").length());
    }

    private static void rawFallbackBeforeClose() throws Exception {
        long lunch = Instant.parse("2026-11-30T04:00:00Z").toEpochMilli();
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(TradeTiming.timestamp("2026-05-01T00:00:00+08:00"));
        JSONArray rows = new JSONArray();
        while (day.getTimeInMillis() <= lunch) {
            if (PhoneMarket.session(day)) {
                String date=PhoneMarket.iso(day.getTimeInMillis()).substring(0,10);
                boolean today=date.equals("2026-11-30");
                rows.put(new JSONArray().put(date).put(10).put(today ? 11 : 10).put(today ? 1 : 0)
                        .put(today ? "10.00%" : "0.00%").put(10).put(11).put(100));
            }
            day.add(Calendar.DATE,1);
        }
        String url = "https://q.stock.sohu.com/hisHq?code=cn_601880&start=20260501&end=20261130&stat=0&order=A&period=d&rt=json";
        JSONObject original = new JSONObject().put("status",0).put("code","cn_601880").put("hq",rows);
        HistoricalQuoteCache cache = new HistoricalQuoteCache();
        AtomicInteger count = new AtomicInteger();
        HistoricalQuoteCache.Fetch read = (u,d) -> {count.incrementAndGet(); return original;};
        JSONObject observed = cache.read(url,deadline(),lunch,read);
        JSONObject cached = cache.read(url,deadline(),lunch+1000,read);
        JSONArray end = cached.getJSONArray("hq");
        check(count.get()==1 && end.length()==rows.length()-1 && "cn_601880".equals(cached.getString("code"))
                && end.toString().equals(observed.getJSONArray("hq").toString())
                && end.getJSONArray(end.length()-1).getString(0).equals("2026-11-27"),"intraday fallback retains code and strips in-progress daily gain");
    }

    public static void main(String[] args) throws Exception {
        File temp=Files.createTempDirectory("public-bars-check-").toFile();
        try {
            checks(temp); singleFlight(); windowsAndSources(); rawFallbackBeforeClose();
            if (args.length>0 && "--live".equals(args[0])) live();
        } finally {
            File cache=new File(temp,"public-daily-bars-v1"); File[] files=cache.listFiles();
            if(files!=null) for(File file:files) Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(cache.toPath()); Files.deleteIfExists(temp.toPath());
        }
        System.out.println("Historical quote cache checks passed.");
    }
}
