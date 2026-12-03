package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

final class CloseScreenChecks {
    private static void require(boolean condition,String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static long at(String time) { return TradeTiming.timestamp(time + "+08:00"); }

    private static JSONObject stock(String code,String name,double day,double five) throws Exception {
        return new JSONObject().put("code",code).put("name",name).put("day",day).put("five",five)
                .put("close",100+day).put("previousClose",100).put("turnover",2).put("amount",1e8);
    }

    private static void dates() throws Exception {
        require("2026-11-27".equals(CloseScreen.screenDate(at("2026-11-29T18:00:00"))),"Sunday uses Friday's close");
        require("2026-11-27".equals(CloseScreen.screenDate(at("2026-11-30T09:14:59"))),"premarket uses latest close");
        boolean blocked = false;
        try { CloseScreen.screenDate(at("2026-11-30T09:15:00")); } catch (IOException e) { blocked=true; }
        require(blocked,"cannot backfill a prior close after the next session begins");
        JSONObject future = new JSONObject().put("membershipDate","2026-12-01").put("month","2026-12")
                .put("stocks",new JSONObject()).put("sectors",new JSONObject());
        blocked = false;
        try { CloseScreen.scan(future,at("2026-11-30T18:00:00")); } catch (IOException e) { blocked=e.getMessage().contains("名册"); }
        require(blocked,"as-of industry membership cannot be borrowed from the future");
        for (String stamp : Arrays.asList("20261130145959","20261127160000","20261130160100","20261130156001")) {
            require(CloseScreen.quote("sh603122","合富中国",stamp,"20261130","20261130160000",9.92,9.82,1.02,9.01,1e8,9.93)==null,
                    "ineligible close "+stamp);
        }
        require(CloseScreen.quote("sh603122","合富中国","20261130160000","20261130","20261130160000",
                9.92,9.82,1.02,9.01,1e8,9.93)!=null,"verified date and close");
        require(CloseScreen.quote("sh603122","合富中国","20261130160000","20261130","20261130160000",
                9.92,9.82,7,9.01,1e8,9.93)==null,"reported change must agree with previous close");
        require(!CloseScreen.dailyActivity(stock("000001","A",5,0)) && CloseScreen.dailyActivity(stock("000001","A",5.01,0)),
                "strict activity boundary for the most recent session");
    }

    private static CloseScreen.Group group(String code,double firstFive,double otherFive) throws Exception {
        CloseScreen.Group g = new CloseScreen.Group(code,code);
        g.size=3;
        g.quotes.add(stock("000001","股票一",5,firstFive));
        g.quotes.add(stock("000002","股票二",2,otherFive));
        g.quotes.add(stock("000003","股票三",2,otherFive));
        return g;
    }

    private static void rank() throws Exception {
        CloseScreen.Group repair=group("BK3111",1,-2), strong=group("BK3222",14,8);
        CloseScreen.Group partial=group("BK3333",22,11);
        partial.size=5;
        CloseScreen.Group weak=group("BK3444",4,0);
        weak.quotes.get(0).put("day",-3);
        weak.quotes.get(1).put("day",-2);
        Map<String,CloseScreen.Group> groups=new LinkedHashMap<>();
        for (CloseScreen.Group g : Arrays.asList(weak,partial,strong,repair)) groups.put(g.code,g);
        List<CloseScreen.Group> picked=CloseScreen.selectGroups(groups,new JSONObject().put("day",1).put("five",3));
        require(picked.size()==2 && picked.get(0)==repair && picked.get(1)==strong,"two distinct strong/broad tracks");
        require(repair.repair && !strong.repair && repair.breadth==100,"only the drawdown track lagged before today");
        List<JSONObject> shortlist=CloseScreen.shortlist(picked);
        require(shortlist.size()==2 && "BK3111".equals(shortlist.get(0).getString("sectorCode")),
                "leaders beat their own sector over both horizons");

        strong.quotes.get(0).put("name","*ST案例");
        require(CloseScreen.shortlist(Arrays.asList(strong)).isEmpty(),"risk warning stocks excluded");
        strong.quotes.get(0).put("name","股票").put("day",9.5);
        require(CloseScreen.shortlist(Arrays.asList(strong)).isEmpty(),"large one-day move cap");
        strong.quotes.get(0).put("day",5).put("turnover",0.1);
        require(CloseScreen.shortlist(Arrays.asList(strong)).isEmpty(),"thin participation excluded");
        strong.quotes.get(0).put("turnover",2).put("five",3);
        require(CloseScreen.shortlist(Arrays.asList(strong)).isEmpty(),"strong day alone is insufficient");
        CloseScreen.Group surging = new CloseScreen.Group("BK3555","强势板块");
        surging.size = 3; surging.day = 9.8; surging.five = 12; surging.breadth = 100;
        surging.quotes.add(stock("688012","龙头一",6.5,15));
        surging.quotes.add(stock("688013","涨停一",20.0,30));
        surging.quotes.add(stock("688014","涨停二",10.0,18));
        require(CloseScreen.shortlist(Arrays.asList(surging)).size() == 1
                && "688012".equals(CloseScreen.shortlist(Arrays.asList(surging)).get(0).getString("code")),
                "surging sector >=9.2% still admits steady non-chasing member");
    }

    private static void scope() throws Exception {
        List<JSONObject> rows=new ArrayList<>();
        Set<String> active=new HashSet<>();
        for (int i=0;i<12;i++) {
            String code=String.valueOf(600100+i);
            rows.add(new JSONObject().put("code",code).put("sectorCode","BK"+(1000+i/3)));
            if (i!=0) active.add(code);
        }
        JSONArray kept=CloseScreen.finish(rows,active);
        require(kept.length()==6 && kept.getJSONObject(0).getString("code").equals("600101"),"unverified hard gate and global limit");
        require(kept.getJSONObject(4).getString("sectorCode").equals("BK1002"),"maximum two per industry");
        for (int i=0;i<kept.length();i++) require(kept.getJSONObject(i).getInt("rank")==i+1,"contiguous rank");
    }

    private static final String CLOSE_DATE = "2026-11-30";
    private static final long CLOSE_AT = at(CLOSE_DATE+"T15:00:00");

    private static JSONArray dailyBar(String date,int change) {
        return new JSONArray(Arrays.asList(date,"100",String.valueOf(100+change),String.valueOf(change),
                change+".00%","99",String.valueOf(101+change),"5000"));
    }

    private static JSONObject measured(String code,JSONArray rows) throws Exception {
        JSONObject raw = new JSONObject().put("status",0).put("code","cn_"+code).put("hq",rows);
        return ActivityScreen.measure(raw,code,CLOSE_AT);
    }

    private static JSONObject poolScan(List<JSONObject> rows,JSONObject... checks) throws Exception {
        Set<String> passed = new HashSet<>();
        JSONObject coverage = CloseScreen.activityCoverage(rows,checks,passed);
        boolean pending = coverage.getInt("partial") + coverage.getInt("missing") > 0;
        return new JSONObject().put("date",CLOSE_DATE).put("asOf",CLOSE_DATE+"T15:00:00+08:00")
                .put("candidates",CloseScreen.finish(rows,passed)).put("activityCoverage",coverage)
                .put("complete",!pending).put("poolPending",pending);
    }

    private static PickLedger memoryLedger() {
        return new PickLedger(new PickLedger.Store() {
            private String saved = "[]";
            public String read() { return saved; }
            public void save(String value) { saved = value; }
        }, (code,name,from,to,deadline) -> { throw new AssertionError("unexpected price lookup"); });
    }

    private static void activityFreeze() throws Exception {
        String code = "600011";
        JSONObject candidate = stock(code,"合成甲",2,3).put("sectorCode","BK1001").put("sectorName","合成行业");
        List<JSONObject> one = Arrays.asList(candidate);
        JSONArray lastOnly = new JSONArray().put(dailyBar(CLOSE_DATE,2));
        JSONObject shortHistory = measured(code,lastOnly);
        require(shortHistory.getInt("sessions6")==1 && "unknown".equals(shortHistory.getString("state")),
                "one +2% day cannot establish a six-month exclusion");

        JSONArray longHistory = new JSONArray();
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        c.setTimeInMillis(at("2026-05-29T12:00:00"));
        for (; c.getTimeInMillis() <= CLOSE_AT; c.add(Calendar.DATE,1)) {
            if (!PhoneMarket.session(c)) continue;
            String d = PhoneMarket.iso(c.getTimeInMillis()).substring(0,10);
            longHistory.put(dailyBar(d,CLOSE_DATE.equals(d) ? 2 : 0));
        }
        JSONObject quiet = measured(code,longHistory);
        JSONObject missing = measured(code,new JSONArray());
        JSONArray supplemented = new JSONArray(lastOnly.toString()).put(dailyBar("2026-11-27",6));
        JSONObject active = measured(code,supplemented);
        require("block".equals(quiet.getString("state")) && quiet.getInt("sessions6")==quiet.getInt("expected6")
                && "pass".equals(active.getString("state")), "full quiet history blocks and adding a verified >5% session passes");
        JSONObject partialPool = poolScan(one,shortHistory), passedPool = poolScan(one,active), emptyPool = poolScan(one,quiet);
        require(partialPool.getJSONObject("activityCoverage").getInt("partial")==1 && partialPool.getBoolean("poolPending")
                && poolScan(one,missing).getJSONObject("activityCoverage").getInt("missing")==1
                && emptyPool.getJSONObject("activityCoverage").getInt("blocked")==1
                && passedPool.getJSONObject("activityCoverage").getInt("passed")==1,"four activity coverage outcomes");
        require(passedPool.getJSONArray("candidates").getJSONObject(0).getString("code").equals(code)
                && emptyPool.getJSONArray("candidates").length()==0,"only actual passes make the frozen shortlist");

        long first = at("2026-11-30T16:00:00"), cutoff = at("2026-12-01T09:15:00");
        PickLedger fresh = memoryLedger();
        require(!fresh.record(partialPool,first).has("frozenAtMs") && fresh.current().length()==0,"partial empty does not freeze");
        JSONObject genuineEmpty = fresh.record(emptyPool,first+1);
        require(!PickLedger.legacyEmpty(genuineEmpty) && fresh.record(passedPool,cutoff-1).getJSONArray("candidates").length()==0
                && fresh.current().getLong("frozenAtMs")==first+1,"new verified empty result stays frozen");

        JSONObject oldEmpty = new JSONObject(emptyPool.toString());
        oldEmpty.remove("activityCoverage");
        PickLedger upgrade = memoryLedger();
        require(PickLedger.legacyEmpty(upgrade.record(oldEmpty,first)),"recognize old ambiguous empty record");
        upgrade.record(partialPool,first+1);
        require(PickLedger.legacyEmpty(upgrade.current()) && upgrade.current().getLong("frozenAtMs")==first,
                "incomplete recheck preserves original durable row");
        JSONObject repaired = upgrade.record(passedPool,cutoff-1);
        require(!PickLedger.legacyEmpty(repaired) && repaired.getLong("frozenAtMs")==cutoff-1
                && upgrade.current().getJSONArray("candidates").getJSONObject(0).getString("code").equals(code),
                "new complete same-date scan repairs legacy empty before next auction");
        PickLedger late = memoryLedger();
        String original = late.record(oldEmpty,first).toString();
        late.record(passedPool,cutoff);
        require(original.equals(late.current().toString()),"opening auction freezes legacy history against hindsight");
        JSONObject oldFilled = new JSONObject(passedPool.toString());
        oldFilled.remove("activityCoverage");
        PickLedger preserved = memoryLedger();
        String originalFilled = preserved.record(oldFilled,first).toString();
        preserved.record(emptyPool,cutoff-1);
        require(originalFilled.equals(preserved.current().toString()),"previous nonempty day remains immutable");
    }

    public static void main(String[] args) throws Exception {
        dates(); rank(); scope(); activityFreeze();
        System.out.println("CloseScreenChecks passed");
    }
}
