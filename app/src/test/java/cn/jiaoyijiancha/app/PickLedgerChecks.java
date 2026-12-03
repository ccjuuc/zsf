package cn.jiaoyijiancha.app;

import java.util.Arrays;
import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONObject;

public final class PickLedgerChecks {
    private static final String[] DAYS = {"2026-11-20","2026-11-23","2026-11-24","2026-11-25","2026-11-26","2026-11-27"};
    private static long time(String date, String clock) { return TrendContext.parse(date+" "+clock,"yyyy-MM-dd HH:mm"); }
    private static void check(boolean v, String reason) { if (!v) throw new AssertionError(reason); }
    private static void near(double a, double b) { check(Math.abs(a-b) < 1e-7,"unexpected "+a+" vs "+b); }
    private static class Memory implements PickLedger.Store {
        String state="[]";
        public String read() { return state; }
        public void save(String value) { state=value; }
    }
    private static JSONObject scan(String day) throws Exception {
        JSONArray candidates = new JSONArray();
        for (String[] c : new String[][]{{"600000","甲","BK1111","行业甲"},{"000001","乙","BK2222","行业乙"}})
            candidates.put(new JSONObject().put("code",c[0]).put("name",c[1]).put("sectorCode",c[2]).put("sectorName",c[3]));
        return new JSONObject().put("complete",true).put("date",day).put("asOf",day+"T15:00:00+08:00")
                .put("ageRoster","2026-10-30").put("ageVerifiedCodes","|600000|000001|").put("candidates",candidates);
    }
    private static class Data implements PickLedger.Prices {
        boolean missingSector,closeOnly;
        public JSONObject bars(String id,String name,String from,String through,long deadline) throws org.json.JSONException {
            JSONObject rows = new JSONObject();
            double close=100;
            for (int i=0; i<DAYS.length; i++) {
                String date = DAYS[i];
                if (date.compareTo(from)<0 || date.compareTo(through)>0) continue;
                if (id.startsWith("BK") && missingSector) continue;
                double prior = close, open=i==1 ? 105 : close;
                close = i==0 ? 100 : id.equals("600000") ? 100-i : id.equals("000001") ? 106+i : id.equals("BK2222") ? 105+2*i : 105+i;
                JSONArray d = new JSONArray().put(open).put(close).put(Math.max(open,close)+1).put(Math.min(open,close)-1).put(prior);
                if (id.startsWith("BK") && closeOnly && i==1) d.put(0,JSONObject.NULL);
                rows.put(date,d);
            }
            return rows;
        }
    }
    private static JSONObject stats(PickLedger book,int hold,String side) throws Exception {
        return book.history().getJSONObject("stats").getJSONObject(""+hold).getJSONObject(side);
    }
    public static void main(String[] args) throws Exception {
        String day=DAYS[0]; long friday=time(day,"16:00"), auction=time(DAYS[1],"09:15");
        check(!PickLedger.canRecord(day,time(day,"14:59")),"pre-close");
        check(PickLedger.canRecord(day,auction-1) && !PickLedger.canRecord(day,auction),"auction cut-off");
        check(PickLedger.canRecord("2026-09-30",time("2026-10-08","09:14")),"National Day holiday");
        check(!PickLedger.canRecord("2026-11-21",friday),"Saturday");
        Memory memory=new Memory(); Data data=new Data();
        PickLedger book=new PickLedger(memory,data);
        check(book.current().length()==0 && stats(book,1,"rule").getInt("n")==0 && !stats(book,1,"rule").has("beatPct"),"cold start");
        check(!book.record(scan(day).put("poolPending",true),friday).has("frozenAtMs"),"incomplete coverage");
        check(!book.record(scan(day).put("asOf",DAYS[1]+"T15:00:00+08:00"),friday).has("frozenAtMs"),"future asOf");
        JSONObject frozen=book.record(scan(day),friday);
        check("unknown".equals(frozen.getJSONArray("candidates").getJSONObject(0).getString("signalAge")),"cold start is not a first signal");
        PickLedger ages = new PickLedger(new Memory(),data);
        ages.record(scan(day).put("candidates",new JSONArray()),friday);
        for (int i=1;i<=3;i++) {
            JSONObject s = ages.record(scan(DAYS[i]),time(DAYS[i],"16:00"));
            check(new String[]{"","first","second","third"}[i].equals(s.getJSONArray("candidates").getJSONObject(0).getString("signalAge")),"confirmed streak "+i);
        }
        check("unknown".equals(ages.record(scan(DAYS[5]),time(DAYS[5],"16:00")).getJSONArray("candidates").getJSONObject(0)
                .getString("signalAge")),"unobserved market day breaks evidence of first/repeat");
        PickLedger partial = new PickLedger(new Memory(),data);
        partial.record(scan(day).put("ageVerifiedCodes","|000001|").put("candidates",new JSONArray()),friday);
        JSONObject next = partial.record(scan(DAYS[1]),time(DAYS[1],"16:00"));
        check("unknown".equals(next.getJSONArray("candidates").getJSONObject(0).getString("signalAge"))
                && "first".equals(next.getJSONArray("candidates").getJSONObject(1).getString("signalAge")),
                "a stock missing its own previous quote is not a proven first signal");
        JSONObject changed = partial.record(scan(DAYS[2]).put("ageRoster","2026-11-23"),time(DAYS[2],"16:00"));
        check("unknown".equals(changed.getJSONArray("candidates").getJSONObject(1).getString("signalAge")),"changed universe prevents a false repeat");
        check(PickLedger.reviewable(frozen,auction-1) && !PickLedger.reviewable(frozen,auction),"reviewable window");
        check(book.record(scan(day).put("candidates",new JSONArray()),auction).getJSONArray("candidates").length()==2,"immutable shortlist");
        boolean rejected=false;
        try { book.select(day,"600999","x",friday); } catch (IllegalArgumentException ex) { rejected=true; }
        check(rejected,"non-member");
        book.select(day,"WAIT","明确观望",auction-1);
        check(!PickLedger.reviewable(book.current(),auction-1),"GPT cannot reseat");
        check("WAIT".equals(book.select(day,"000001","late",auction).getJSONObject("aiPick").getString("code")),"immutable evaluation");
        book.settle(time(DAYS[1],"15:29"));
        check(stats(book,1,"rule").getInt("n")==0,"no unfinished close");
        data.missingSector=true;
        book.settle(time(DAYS[1],"15:30"));
        check(stats(book,1,"rule").getInt("n")==0,"missing sector not zero");
        data.missingSector=false;
        book.settle(time(DAYS[1],"16:01"));
        JSONObject r=stats(book,1,"rule"), ai=stats(book,1,"ai");
        check(r.getInt("n")==1 && r.getInt("observedN")==1 && r.getInt("lossN")==1 && ai.getInt("lossN")==0,"paired loss count");
        near(r.getDouble("meanPct"),(99.0/105-1)*100);
        near(r.getDouble("lossMeanPct"),r.getDouble("meanPct")); near(ai.getDouble("meanPct"),0);
        near(ai.getDouble("meanExcessPct"),-(106.0/105-1)*100);
        check(stats(book,5,"rule").getInt("n")==0,"unmatured horizon");
        data.closeOnly=true;
        new PickLedger(memory,data).settle(time(DAYS[5],"16:00"));
        near(stats(book,5,"rule").getDouble("meanPct"),(95.0/105-1)*100);
        JSONObject study = book.history().getJSONObject("signalStudy");
        for (int horizon : new int[]{1,3,5}) {
            JSONObject cohort = study.getJSONObject(String.valueOf(horizon)).getJSONObject("unknown/unknown");
            check(cohort.getInt("n")==2 && cohort.getInt("days")==1 && cohort.getDouble("adverse")<0,"all frozen candidates including rule runner-up at "+horizon);
        }
        near(study.getJSONObject("3").getJSONObject("unknown/unknown").getDouble("excess"),
                100.0*((97-108)+(109-111))/(2*105));
        near(study.getJSONObject("3").getJSONObject("unknown/unknown").getDouble("adverse"),
                100.0*((96-105)+(104-105))/(2*105));
        boolean[] suspended = {true};
        Data gaps = new Data() {
            public JSONObject bars(String id,String name,String from,String through,long deadline) throws org.json.JSONException {
                JSONObject values = super.bars(id,name,from,through,deadline);
                if (id.equals("600000") && values.has(DAYS[1]))
                    values.getJSONArray(DAYS[1]).put(0,110).put(2,110).put(5,110).put(6,90);
                if (id.equals("000001") && values.has(DAYS[2])) {
                    if (suspended[0]) values.remove(DAYS[2]);
                    else values.getJSONArray(DAYS[2]).put(4,91);
                }
                return values;
            }
        };
        PickLedger halted = new PickLedger(new Memory(),gaps);
        halted.record(scan(day),friday);
        halted.settle(time(DAYS[5],"16:00"));
        JSONObject unavailable = halted.history().getJSONObject("signalStudy").getJSONObject("3").getJSONObject("unknown/unknown");
        check(unavailable.getInt("excluded")==1 && unavailable.getInt("missing")==1 && !unavailable.has("excess"),
                "an entry limit and a suspended/missing bar cannot contribute simulated outcomes");
        suspended[0]=false;
        halted.settle(time(DAYS[5],"16:31"));
        JSONObject corporate = halted.history().getJSONObject("signalStudy").getJSONObject("3").getJSONObject("unknown/unknown");
        check(corporate.getInt("excluded")==2 && corporate.getInt("n")==0,"post-entry reference reset excludes the unadjusted return");
        int count=book.history().getInt("days"); book.settle(time(DAYS[5],"18:00"));
        check(book.history().getInt("days")==count && stats(book,5,"rule").getInt("n")==1,"repeated settlement");
        data.closeOnly=false;
        PickLedger noAi=new PickLedger(new Memory(),data); noAi.record(scan(day),friday); noAi.settle(time(DAYS[5],"16:00"));
        check(stats(noAi,1,"rule").getInt("observedN")==1 && stats(noAi,1,"rule").getInt("n")==0
                && stats(noAi,1,"ai").getInt("observedN")==0,"no model call is not cash");
        boolean tooLate=false;
        try { noAi.select(day,"WAIT","x",auction); } catch (IllegalArgumentException ex) { tooLate=true; }
        check(tooLate,"late review");
        PickLedger other=new PickLedger(new Memory(),data); other.record(scan(day),friday); other.select(day,"000001","行业乙",friday);
        other.settle(time(DAYS[5],"16:00"));
        JSONObject otherAi=stats(other,5,"ai"); near(otherAi.getDouble("meanExcessPct"),100.0*(111-115)/105);
        JSONObject stock=data.bars("600000","",day,DAYS[5],0), board=data.bars("BK1111","",day,DAYS[5],0);
        JSONArray first=stock.getJSONArray(DAYS[1]);
        first.put(0,110).put(2,110);
        check("missing".equals(PickLedger.mark(stock,board,"600000",Collections.singletonList(DAYS[1])).getString("state")),"nominal limit is inconclusive without published status");
        first.put(5,110).put(6,90);
        check("excluded".equals(PickLedger.mark(stock,board,"600000",Collections.singletonList(DAYS[1])).getString("state")),"verified entry day price limit");
        first.put(0,105); stock.getJSONArray(DAYS[2]).put(4,95);
        check("excluded".equals(PickLedger.mark(stock,board,"600000",Arrays.asList(DAYS[1],DAYS[2])).getString("state")),"corporate action");
        stock.remove(DAYS[1]);
        check("missing".equals(PickLedger.mark(stock,board,"600000",Collections.singletonList(DAYS[1])).getString("state")),"missing entry candle");
        PickLedger empty=new PickLedger(new Memory(),data);
        check(empty.record(scan(day).put("candidates",new JSONArray()),friday).has("frozenAtMs") && !PickLedger.reviewable(empty.current(),friday),"empty completed scan");
        empty.settle(time(DAYS[5],"16:00")); check(stats(empty,5,"rule").getInt("n")==0,"empty scan is not a pick");
        JSONObject quoted=new JSONObject().put("rc",0).put("data",new JSONObject().put("f57","BK1111").put("f58","行业")
                .put("f43",103).put("f44",104).put("f45",100).put("f46",101).put("f86",time(day,"15:02")/1000));
        JSONObject out=new JSONObject();
        PickQuotes.addSnapshot(out,quoted,"BK1111","行业",day,day,friday);
        near(out.getJSONArray(day).getDouble(0),101);
        quoted.getJSONObject("data").put("f86",time(day,"14:59")/1000);
        out=new JSONObject(); PickQuotes.addSnapshot(out,quoted,"BK1111","行业",day,day,friday);
        check(out.length()==0,"intraday snapshot cannot stand in for a close");
        openingLimits(board);
        legacyLimitScan(day,friday);
        retainedLimit(day,friday);
        System.out.println("PickLedgerChecks passed");
    }

    private static void openingLimits(JSONObject board) throws Exception {
        String entry=DAYS[1];
        JSONArray bar=new JSONArray(Arrays.asList(10.50,9.30,10.50,9.20,10.00));
        JSONObject prices=new JSONObject().put(entry,bar);
        JSONObject result=PickLedger.mark(prices,board,"600036",Collections.singletonList(entry));
        check("ok".equals(result.getString("state")), "5% open and day high is not a post-reform main board limit");
        near(result.getDouble("pct"),100*(9.30/10.50-1));
        String pre="2026-06-10";
        check(!PickLedger.possibleLimit("600036",pre,bar), "day low disproves historical +/-5% band");
        JSONArray five=new JSONArray(Arrays.asList(10.50,10.00,10.50,9.90,10.00));
        check(PickLedger.possibleLimit("600036",pre,five) && !PickLedger.possibleLimit("600036",entry,five),"risk-warning date boundary");
        JSONArray flat=new JSONArray(Arrays.asList(10.50,10.50,10.50,10.50,10.00));
        check(PickLedger.possibleLimit("600036",entry,flat),"single-print day needs an actual limit");
        long now=time(entry,"16:00");
        JSONObject feed=new JSONObject().put("rc",0).put("data", new JSONObject().put("f57","600036").put("f107",1)
                .put("f43",9.30).put("f44",10.5).put("f45",9.2).put("f46",10.5).put("f60",10)
                .put("f51",11).put("f52",9).put("f86",time(entry,"15:05")/1000));
        PickQuotes.addStockLimits(bar,feed,"600036",DAYS[0],now);
        PickQuotes.addStockLimits(bar,feed,"000001",entry,now);
        feed.getJSONObject("data").put("f43",9.33);
        PickQuotes.addStockLimits(bar,feed,"600036",entry,now);
        check(bar.length()==5,"reject wrong trade date, identity, or OHLC");
        feed.getJSONObject("data").put("f43",9.30);
        PickQuotes.addStockLimits(bar,feed,"600036",entry,now);
        near(bar.getDouble(5),11); near(bar.getDouble(6),9);
    }

    private static void legacyLimitScan(String day,long friday) throws Exception {
        Data data=new Data();
        Memory storage=new Memory();
        PickLedger ledger=new PickLedger(storage,data);
        ledger.record(scan(day),friday);
        ledger.select(day,"WAIT","观望",friday);
        ledger.settle(time(DAYS[5],"16:00"));
        JSONArray saved=new JSONArray(storage.state);
        JSONObject entry=saved.getJSONObject(0);
        for (String h:new String[]{"h1","h5"})
            entry.getJSONObject(h).put("rule",new JSONObject().put("state","excluded").put("label","涨停价开盘或一字上涨，无法验证买入").put("from",DAYS[1]));
        storage.save(saved.toString());
        check(stats(ledger,1,"rule").getInt("missingN")==1 && stats(ledger,1,"rule").getInt("excludedN")==0,"legacy exclusions show as pending verification");
        ledger.settle(time(DAYS[5],"18:00"));
        check(stats(ledger,1,"rule").getInt("n")==1 && stats(ledger,5,"rule").getInt("n")==1
                && stats(ledger,5,"rule").getInt("missingN")==0,"recompute both historical horizons without changing frozen picks");
    }

    private static void retainedLimit(String day,long friday) throws Exception {
        Memory storage=new Memory();
        Data data=new Data() {
            @Override public JSONObject bars(String id,String name,String from,String through,long deadline) throws org.json.JSONException {
                JSONObject rows=super.bars(id,name,from,through,deadline);
                if ("600000".equals(id) && rows.has(DAYS[1])) {
                    JSONArray entry=new JSONArray(Arrays.asList(105,105,105,105,100));
                    if (through.equals(DAYS[1])) entry.put(110).put(90);
                    rows.put(DAYS[1],entry);
                    if (rows.has(DAYS[2])) rows.getJSONArray(DAYS[2]).put(4,105);
                }
                return rows;
            }
        };
        PickLedger ledger=new PickLedger(storage,data);
        ledger.record(scan(day),friday); ledger.select(day,"WAIT","观望",friday);
        ledger.settle(time(DAYS[1],"16:00"));
        check(stats(ledger,1,"rule").getInt("observedN")==1,"published limit proves the flat opening was below the ceiling");
        new PickLedger(storage,data).settle(time(DAYS[5],"16:00"));
        check(stats(ledger,5,"rule").getInt("n")==1,"durable opening limit checked against OHLC and previous close");
    }
}
