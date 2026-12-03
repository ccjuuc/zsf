package cn.jiaoyijiancha.app;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Immutable report-time snapshots and separately saved public observations in the local journal. */
final class ScreenshotOutcomeStore {
    private static final String TABLE = "screenshot_outcomes";
    private static final String[] ARMS = {"original","alternative"};
    private static final int[] HORIZONS = {1,5};
    private static final long DAY = 86400000L;
    private ScreenshotOutcomeStore() {}

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE "+TABLE+" (id INTEGER PRIMARY KEY,day TEXT NOT NULL,snapshot TEXT NOT NULL,"
                +"observations TEXT NOT NULL DEFAULT '{}',nextAt INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX screenshot_due ON "+TABLE+" (nextAt)");
        db.execSQL("CREATE INDEX screenshot_day ON "+TABLE+" (day)");
    }

    static void add(SQLiteDatabase db,long id,JSONObject snapshot) throws JSONException {
        String day=snapshot.getString("day");
        ContentValues values=new ContentValues();
        values.put("id",id); values.put("day",day); values.put("snapshot",snapshot.toString());
        boolean needs=false;
        for (String arm : ARMS) needs |= "pending".equals(snapshot.getJSONObject(arm).optString("state"));
        values.put("nextAt",needs ? TradeTiming.timestamp(day+"T15:30:00+08:00") : Long.MAX_VALUE);
        db.insertOrThrow(TABLE,null,values);
    }

    private static final class Quotes {
        final long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(25);
        final Map<String,JSONObject> daily=new HashMap<>(), minutes=new HashMap<>();

        JSONObject daily(String code,String day,String end) throws Exception {
            String key=code+day+end;
            if (!daily.containsKey(key)) daily.put(key,new PickQuotes().bars(code,"",day,end,deadline));
            return daily.get(key);
        }

        PriorRally.Tape tape(String code,String day) throws Exception {
            if (!code.matches("(6[0-9]{5}|(?:00|30)[0-9]{4})")) return null;
            String symbol=PhoneMarket.symbol(code), id=(symbol.startsWith("sh")?"1.":"0.")+code;
            if (!minutes.containsKey(code)) minutes.put(code,TencentMinutes.fetch(symbol,id,deadline));
            return TencentMinutes.prior(minutes.get(code),symbol,id,day);
        }
    }

    static boolean due(DecisionJournal journal,long now) {
        try (Cursor c=journal.getReadableDatabase().rawQuery("SELECT 1 FROM "+TABLE+" WHERE nextAt<=? LIMIT 1",
                new String[]{Long.toString(now)})) { return c.moveToFirst(); }
    }

    static void retryMissing(DecisionJournal journal,String from,String to,long now) {
        String start=from!=null && from.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") ? from : "";
        String closed=PhoneMarket.lastCompletedDay(now-1800000L);
        String end=to!=null && to.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && to.compareTo(closed)<0 ? to : closed;
        ContentValues values=new ContentValues();
        values.put("nextAt",now);
        journal.getWritableDatabase().update(TABLE,values,"day>=? AND day<=? AND nextAt>? AND observations LIKE ?",
                new String[]{start,end,Long.toString(now),"%\"state\":\"missing\"%"});
    }

    static synchronized void refresh(DecisionJournal journal,long now) throws Exception {
        String through=PhoneMarket.lastCompletedDay(now-1800000L);
        SQLiteDatabase db=journal.getWritableDatabase();
        Quotes quotes=new Quotes();
        // Materialize this bounded batch before writing so cursors never retain a read transaction across network calls.
        JSONArray batch=new JSONArray();
        try (Cursor c=db.query(TABLE,new String[]{"id","snapshot","observations"},"nextAt<=? AND day<=?",
                new String[]{Long.toString(now),through},null,null,"nextAt,id","20")) {
            while (c.moveToNext()) batch.put(new JSONObject().put("id",c.getLong(0))
                    .put("s",new JSONObject(c.getString(1))).put("o",new JSONObject(c.getString(2))));
        }
        for (int i=0;i<batch.length() && System.nanoTime()<quotes.deadline && !Thread.currentThread().isInterrupted();i++) {
            JSONObject row=batch.getJSONObject(i), snap=row.getJSONObject("s"), obs=row.getJSONObject("o");
            String day=snap.getString("day");
            long close=TradeTiming.timestamp(day+"T15:30:00+08:00");
            String end=PhoneMarket.lastCompletedDay(Math.min(now-1800000L,close+21*DAY));
            boolean done=true;
            boolean missing=false;
            for (String key : ARMS) {
                JSONObject rule=snap.getJSONObject(key);
                if (!"pending".equals(rule.optString("state"))) continue;
                JSONObject value=obs.optJSONObject(key);
                if (value==null || "missing".equals(value.optString("state"))) {
                    try { value=ScreenshotOutcomes.sample(rule,snap.getLong("sampleMs"),quotes.tape(rule.getString("code"),day)); }
                    catch (Exception unavailable) { value=status("missing","未取得当日完整分时"); }
                    obs.put(key,value);
                }
                if ("missing".equals(value.optString("state"))) {
                    done &= now>close+30*DAY;
                    missing=true;
                    continue;
                }
                if (!"priced".equals(value.optString("state"))) continue;
                for (int h : HORIZONS) {
                    String field="h"+h;
                    JSONObject mark=value.optJSONObject(field);
                    if (mark!=null && ("ok".equals(mark.optString("state")) || "unverified".equals(mark.optString("state")))) continue;
                    if (end.equals(day)) mark=status("pending","持有期未到");
                    else {
                        try {
                            JSONObject index=quotes.daily("INDEX",day,end);
                            JSONObject stock=quotes.daily(rule.getString("code"),day,end);
                            mark=ScreenshotOutcomes.mark(value,stock,index,day,end,h);
                        } catch (Exception unavailable) { mark=status("missing","行情请求未完成"); }
                    }
                    value.put(field,mark);
                    String state=mark.optString("state");
                    if ("pending".equals(state) || "missing".equals(state)) done=false;
                    missing |= "missing".equals(state);
                }
            }
            ContentValues values=new ContentValues();
            values.put("observations",obs.toString());
            // Rotate temporarily unavailable rows behind the rest of the batch; subsequent jobs can retry.
            long retry=missing ? now+(now>close+30*DAY ? 7*DAY : 30*60000L)
                    : TradeTiming.timestamp(PhoneMarket.iso(now+DAY).substring(0,10)+"T15:30:00+08:00");
            values.put("nextAt",done ? Long.MAX_VALUE : retry);
            db.update(TABLE,values,"id=?",new String[]{Long.toString(row.getLong("id"))});
        }
    }

    private static JSONObject status(String state,String reason) throws JSONException {
        return new JSONObject().put("state",state).put("reason",reason);
    }

    static JSONObject page(DecisionJournal journal,String from,String to) throws JSONException {
        if (from==null || !from.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) from="";
        if (to==null || !to.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) to="9999-12-31";
        JSONObject summary=new JSONObject(), counts=new JSONObject(), execution=new JSONObject(); JSONArray items=new JSONArray();
        int total=0;
        try (Cursor c=journal.getReadableDatabase().rawQuery("SELECT s.snapshot,s.observations,d.execution FROM "+TABLE
                +" s JOIN decisions d ON s.id=d.id WHERE s.day>=? AND s.day<=? ORDER BY s.id DESC",new String[]{from,to})) {
            while (c.moveToNext()) {
                JSONObject snap=new JSONObject(c.getString(0)), obs=new JSONObject(c.getString(1));
                JSONObject item=new JSONObject().put("at",snap.optString("frozenAt")).put("sampleAt",PhoneMarket.iso(snap.getLong("sampleMs")))
                        .put("advisedSkip",snap.optBoolean("advisedSkip")).put("execution",c.getString(2)).put("version",snap.getInt("v"));
                String fill=c.getString(2);
                execution.put(fill,execution.optInt(fill)+1);
                for (String key : ARMS) {
                    JSONObject rule=snap.getJSONObject(key), result=obs.optJSONObject(key);
                    JSONObject arm=result==null ? new JSONObject(rule.toString()) : new JSONObject(result.toString());
                    arm.put("code",rule.opt("code")).put("name",rule.opt("name")).put("min",rule.opt("min")).put("max",rule.opt("max"));
                    arm.put("orderPrice",rule.opt("orderPrice")).put("quotePrice",rule.opt("quotePrice")).put("volumeRatio",rule.opt("volumeRatio"));
                    if (rule.optLong("until")>0 && rule.has("max")) arm.put("untilClock",PhoneMarket.iso(rule.getLong("until")).substring(11,19));
                    item.put(key,arm);
                    JSONObject armCounts=counts.optJSONObject(key);
                    if (armCounts==null) { armCounts=new JSONObject(); counts.put(key,armCounts); }
                    String state=arm.getString("state");
                    armCounts.put(state,armCounts.optInt(state)+1);
                }
                for (int h : HORIZONS) collect(summary,item,h);
                if (items.length()<20) items.put(item);
                total++;
            }
        }
        return new JSONObject().put("total",total).put("items",items).put("summary",summary).put("counts",counts).put("execution",execution);
    }

    static void collect(JSONObject summary, JSONObject item,int horizon) throws JSONException {
        String field="h"+horizon;
        JSONObject a=item.getJSONObject("original").optJSONObject(field), b=item.getJSONObject("alternative").optJSONObject(field);
        JSONObject s=summary.optJSONObject(field);
        if (s==null) { s=new JSONObject(); summary.put(field,s); }
        boolean original=a!=null && "ok".equals(a.optString("state")), alternative=b!=null && "ok".equals(b.optString("state"));
        for (JSONObject check : new JSONObject[]{a,b}) {
            if (check==null) continue;
            String state=check.optString("state");
            if (!"ok".equals(state)) s.put(state,s.optInt(state)+1);
        }
        if (original && item.optBoolean("advisedSkip")) {
            String metric=a.getDouble("pct")<-.000001?"avoided":a.getDouble("pct")>.000001?"missed":"flat";
            s.put(metric,s.optInt(metric)+1);
        }
        if (original && alternative) {
            s.put("paired",s.optInt("paired")+1).put("originalSum",s.optDouble("originalSum",0)+a.getDouble("pct"))
                    .put("alternativeSum",s.optDouble("alternativeSum",0)+b.getDouble("pct"));
            if (b.getDouble("pct")-a.getDouble("pct")>.000001) s.put("improved",s.optInt("improved")+1);
        }
    }
}
