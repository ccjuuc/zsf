package cn.jiaoyijiancha.app;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Ex-ante lists and a matched-date, sector-relative paper evaluation. All prices are read off the UI thread. */
final class PickLedger {
    interface Store { String read(); void save(String value); }
    interface Prices {
        JSONObject bars(String code, String name, String from, String through, long deadline) throws JSONException, InterruptedIOException;
    }
    private static final Object LOCK = new Object();
    private static final int KEEP = 150;
    private static final int[] HORIZONS = {1,5};
    private static final long MINUTE = 60_000L;
    private static final String DATE = "[0-9]{4}-[0-9]{2}-[0-9]{2}";
    private final Store storage;
    private final Prices prices;

    PickLedger(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("paper_picks_v1", Context.MODE_PRIVATE);
        storage = new Store() {
            public String read() { return prefs.getString("book", "[]"); }
            public void save(String text) {
                if (!prefs.edit().putString("book", text).commit()) throw new IllegalStateException("候选池记录保存失败，请重试。");
            }
        };
        prices = new PickQuotes();
    }
    PickLedger(Store storage, Prices prices) { this.storage = storage; this.prices = prices; }

    private static Calendar calendar(long now) {
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(now);
        return day;
    }
    static boolean canRecord(String date, long now) {
        if (date == null || !date.matches(DATE)) return false;
        long midnight = TrendContext.parse(date, "yyyy-MM-dd");
        Calendar next = calendar(midnight);
        if (midnight < 0 || !PhoneMarket.session(next) || now < midnight + 900 * MINUTE) return false;
        do { next.add(Calendar.DATE, 1); } while (!PhoneMarket.session(next));
        return now < next.getTimeInMillis() + 555 * MINUTE;
    }
    static boolean reviewable(JSONObject screen, long now) {
        if (screen == null || screen.has("aiPick") || screen.optJSONArray("candidates") == null
                || screen.optJSONArray("candidates").length() == 0) return false;
        String date = screen.optString("date");
        long frozen = screen.optLong("frozenAtMs", -1);
        return now >= frozen && canRecord(date, frozen) && canRecord(date, now);
    }
    private JSONArray book() throws JSONException { return new JSONArray(storage.read()); }
    private static JSONObject row(JSONArray book, String date) throws JSONException {
        for (int i = book.length() - 1; i >= 0; i--) {
            JSONObject entry = book.getJSONObject(i);
            if (date.equals(entry.getJSONObject("screen").optString("date"))) return entry;
        }
        return null;
    }
    JSONObject current() throws JSONException {
        synchronized (LOCK) {
            JSONArray book = book();
            return book.length() == 0 ? new JSONObject() : book.getJSONObject(book.length()-1).getJSONObject("screen");
        }
    }
    static boolean legacyEmpty(JSONObject screen) {
        JSONArray candidates = screen == null ? null : screen.optJSONArray("candidates");
        return candidates != null && candidates.length() == 0 && screen.optLong("frozenAtMs") > 0
                && !screen.has("activityCoverage") && !screen.has("aiPick");
    }
    JSONObject record(JSONObject scan, long now) throws JSONException {
        String date = scan.optString("date");
        synchronized (LOCK) {
            JSONArray book = book();
            JSONObject existing = row(book, date);
            if (existing != null && !(legacyEmpty(existing.getJSONObject("screen")) && scan.has("activityCoverage")
                    && canRecord(date, now))) return existing.getJSONObject("screen");
            JSONArray candidates = scan.optJSONArray("candidates");
            long asOf = TradeTiming.timestamp(scan.optString("asOf"));
            if (!canRecord(date, now) || !scan.optBoolean("complete") || scan.optBoolean("poolPending")
                    || asOf <= 0 || asOf > now || !PhoneMarket.iso(asOf).startsWith(date)
                    || PhoneMarket.minutes(calendar(asOf)) < 900 || candidates == null || candidates.length() > 6
                    || scan.toString().length() > 65536) return scan;
            if (book.length() > 0 && date.compareTo(book.getJSONObject(book.length()-1).getJSONObject("screen").getString("date")) < 0)
                return scan;
            Set<String> codes = new HashSet<>();
            for (int i = 0; i < candidates.length(); i++) {
                JSONObject c = candidates.optJSONObject(i);
                if (c == null || !c.optString("code").matches("(6[0-9]{5}|(?:00|30)[0-9]{4})")
                        || !c.optString("sectorCode").matches("BK[0-9]{4,6}") || c.optString("sectorName").isEmpty()
                        || c.optString("name").isEmpty() || !codes.add(c.optString("code"))) return scan;
            }
            JSONObject frozen = new JSONObject(scan.toString());
            frozen.remove("aiPick");
            frozen.put("frozenAtMs", now);
            Object verified = frozen.remove("ageVerifiedCodes");
            JSONObject previous = row(book,PickSignalStudy.previousSession(date));
            PickSignalStudy.annotate(frozen,previous);
            // Only the immediately preceding scan needs its per-stock observation proof for a future first signal.
            if (book.length()>0) book.getJSONObject(book.length()-1).remove("ageVerifiedCodes");
            JSONObject entry = new JSONObject().put("screen",frozen);
            if (verified instanceof String) entry.put("ageVerifiedCodes",verified);
            if (existing == null) book.put(entry);
            else book.put(book.length()-1,entry);
            if (book.length() > KEEP) book.remove(0);
            storage.save(book.toString());
            return frozen;
        }
    }
    JSONObject select(String date, String code, String reason, long now) throws JSONException {
        synchronized (LOCK) {
            JSONArray book = book();
            JSONObject entry = row(book, date);
            if (entry == null) throw new IllegalArgumentException("这天没有冻结的候选池。");
            JSONObject screen = entry.getJSONObject("screen");
            if (screen.has("aiPick")) return screen;
            if (!reviewable(screen, now)) throw new IllegalArgumentException("已超过本期评选时间。");
            JSONObject picked = null;
            if ("WAIT".equals(code)) picked = new JSONObject().put("code","WAIT").put("name","观望");
            else {
                JSONArray list = screen.getJSONArray("candidates");
                for (int i = 0; i < list.length(); i++) {
                    JSONObject c = list.getJSONObject(i);
                    if (c.getString("code").equals(code)) picked = brief(c);
                }
            }
            if (picked == null) throw new IllegalArgumentException("GPT 返回的股票不在当日冻结名单内。");
            String text = reason == null ? "" : reason.trim();
            if (text.isEmpty()) throw new IllegalArgumentException("GPT 尚未返回选择依据。");
            picked.put("atMs", now).put("reason", text.substring(0,Math.min(220,text.length())));
            screen.put("aiPick", picked);
            storage.save(book.toString());
            return screen;
        }
    }
    private static JSONObject brief(JSONObject c) throws JSONException {
        JSONObject out = new JSONObject();
        for (String key : new String[]{"code","name","sectorCode","sectorName","rank","track"})
            if (c.has(key)) out.put(key,c.get(key));
        return out;
    }
    private static JSONObject rulePick(JSONObject screen) {
        JSONArray list = screen.optJSONArray("candidates");
        return list == null ? null : list.optJSONObject(0);
    }
    private static JSONObject state(String code, String label) throws JSONException {
        return new JSONObject().put("state",code).put("label",label);
    }
    private static JSONObject group(JSONObject entry, int h) throws JSONException {
        JSONObject saved = entry.optJSONObject("h"+h);
        JSONObject screen = entry.getJSONObject("screen");
        JSONObject out = saved == null ? new JSONObject() : new JSONObject(saved.toString());
        if (!out.has("rule")) out.put("rule",rulePick(screen) == null ? state("unselected","本日无候选") : state("pending","待收盘估值"));
        if (!out.has("ai")) out.put("ai",screen.has("aiPick") ? state("pending","待收盘估值") : state("unselected","未评选"));
        // Older builds made a permanent exclusion from +5% or a flat rising candle alone.
        for (String side : new String[]{"rule","ai"}) {
            JSONObject prior = out.getJSONObject(side);
            if ("excluded".equals(prior.optString("state")) && "涨停价开盘或一字上涨，无法验证买入".equals(prior.optString("label")))
                out.put(side,state("missing","旧开盘限价判定待重新核实").put("from",prior.opt("from")));
        }
        return out;
    }
    static boolean finalState(JSONObject result) {
        String s = result.optString("state");
        return s.equals("ok") || s.equals("excluded") || s.equals("unselected");
    }
    private static boolean done(JSONObject entry) throws JSONException {
        if (rulePick(entry.getJSONObject("screen")) == null) return true;
        for (int h : HORIZONS) {
            JSONObject g = group(entry,h);
            if (!finalState(g.getJSONObject("rule")) || !finalState(g.getJSONObject("ai"))) return false;
        }
        for (int h : PickSignalStudy.HORIZONS) if (!PickSignalStudy.settled(entry,h)) return false;
        return true;
    }
    /** Call on a background executor. Each refresh budgets time across at most three unfinished dates. */
    void settle(long now) throws JSONException, InterruptedIOException {
        String completed = PhoneMarket.lastCompletedDay(now - 30 * MINUTE);
        ArrayList<JSONObject> pending = new ArrayList<>();
        synchronized (LOCK) {
            JSONArray snapshot = book();
            for (int i = snapshot.length()-1; i >= 0; i--) {
                JSONObject entry = snapshot.getJSONObject(i);
                String date = entry.getJSONObject("screen").getString("date");
                if (date.compareTo(completed) < 0 && entry.optLong("retryAtMs") <= now && !done(entry)) pending.add(entry);
            }
        }
        Collections.sort(pending, (a,b) -> Long.compare(a.optLong("retryAtMs"), b.optLong("retryAtMs")));
        long deadline = System.nanoTime() + 12_000_000_000L;
        for (int i = 0; i < Math.min(3,pending.size()); i++) {
            if (System.nanoTime() + 100_000_000L >= deadline) break;
            JSONObject entry = pending.get(i), screen = entry.getJSONObject("screen");
            String date = screen.getString("date");
            Calendar cap = calendar(TrendContext.parse(date,"yyyy-MM-dd"));
            cap.add(Calendar.DATE, 22);
            String end = PhoneMarket.iso(cap.getTimeInMillis()).substring(0,10);
            if (end.compareTo(completed) > 0) end = completed;
            settleDay(entry, date, end, deadline);
            synchronized (LOCK) {
                JSONArray latest = book();
                JSONObject target = row(latest,date);
                if (target == null) continue;
                for (String key : new String[]{"sectorStarts","stockLimitBars"}) {
                    JSONObject captured = entry.optJSONObject(key);
                    if (captured == null || captured.length()==0) continue;
                    JSONObject saved = target.optJSONObject(key);
                    if (saved == null) saved = new JSONObject();
                    for (Iterator<String> it = captured.keys(); it.hasNext();) {
                        String id = it.next();
                        if (!saved.has(id)) saved.put(id,captured.get(id));
                    }
                    target.put(key,saved);
                }
                for (int h : HORIZONS) {
                    JSONObject calculated = entry.getJSONObject("h"+h), merged = group(target,h);
                    for (String side : new String[]{"rule","ai"})
                        if (!finalState(merged.getJSONObject(side))) merged.put(side,calculated.getJSONObject(side));
                    target.put("h"+h, merged);
                }
                for (int h : PickSignalStudy.HORIZONS) {
                    JSONObject fresh = entry.optJSONObject("cohort"+h);
                    if (fresh == null) continue;
                    JSONObject saved = target.optJSONObject("cohort"+h);
                    if (saved == null) saved = new JSONObject();
                    for (Iterator<String> it = fresh.keys(); it.hasNext();) {
                        String code = it.next();
                        if (!saved.has(code) || !finalState(saved.getJSONObject(code))) saved.put(code,fresh.get(code));
                    }
                    target.put("cohort"+h,saved);
                }
                long retry = now + 30*MINUTE;
                for (int h : PickSignalStudy.HORIZONS) {
                    boolean complete = PickSignalStudy.settled(target,h);
                    if (h != 3) {
                        JSONObject g = group(target,h);
                        complete &= finalState(g.getJSONObject("rule")) && finalState(g.getJSONObject("ai"));
                    }
                    if (complete) continue;
                    Calendar next = calendar(TrendContext.parse(date,"yyyy-MM-dd"));
                    for (int j = 0; j < h; j++) do { next.add(Calendar.DATE,1); } while (!PhoneMarket.session(next));
                    retry = Math.max(retry,next.getTimeInMillis()+930*MINUTE);
                    break;
                }
                target.put("retryAtMs",retry);
                storage.save(latest.toString());
            }
        }
    }
    private void settleDay(JSONObject entry, String date, String end, long deadline) throws JSONException, InterruptedIOException {
        JSONObject screen = entry.getJSONObject("screen"), rule = rulePick(screen), ai = screen.optJSONObject("aiPick");
        JSONObject index = prices.bars("INDEX","",date,end,deadline);
        ArrayList<String> sessions = new ArrayList<>();
        Iterator<String> dates = index.keys();
        if (index.has(date)) while (dates.hasNext()) {
            String day = dates.next();
            if (day.compareTo(date) > 0 && day.compareTo(end) <= 0) sessions.add(day);
        }
        Collections.sort(sessions);
        // The published 2026 calendar lets us detect a missing index candle even in the middle.
        Calendar check = calendar(TrendContext.parse(date, "yyyy-MM-dd"));
        boolean indexGap = false;
        for (int i = 0; i < sessions.size(); i++) {
            do { check.add(Calendar.DATE,1); } while (!PhoneMarket.session(check));
            if (check.get(Calendar.YEAR) != 2026) break;
            if (!PhoneMarket.iso(check.getTimeInMillis()).substring(0,10).equals(sessions.get(i))) {
                sessions.subList(i,sessions.size()).clear();
                indexGap = true;
                break;
            }
        }
        Map<String,JSONObject> cache = new HashMap<>();
        Map<String,String> instruments = new LinkedHashMap<>();
        for (JSONObject pick : new JSONObject[]{rule,ai}) {
            if (pick == null || "WAIT".equals(pick.optString("code"))) continue;
            instruments.put(pick.getString("sectorCode"),pick.getString("sectorName"));
            instruments.put(pick.getString("code"),"");
        }
        boolean due = false;
        JSONArray studied = PickSignalStudy.picks(entry);
        for (int h : PickSignalStudy.HORIZONS) {
            if (sessions.size() < h || PickSignalStudy.settled(entry,h)) continue;
            due = true;
            JSONObject results = entry.optJSONObject("cohort"+h);
            for (int i = 0; i < studied.length(); i++) {
                JSONObject pick = studied.getJSONObject(i);
                String code = pick.getString("code");
                if (results != null && results.has(code) && finalState(results.getJSONObject(code))) continue;
                instruments.put(pick.getString("sectorCode"),pick.getString("sectorName"));
                instruments.put(code,"");
            }
        }
        for (int h : HORIZONS) {
            JSONObject g = group(entry,h);
            if (sessions.size() >= h && (!finalState(g.getJSONObject("rule")) || !finalState(g.getJSONObject("ai")))) due = true;
        }
        if (due) {
            List<Callable<JSONObject>> tasks = new ArrayList<>();
            for (Map.Entry<String,String> request : instruments.entrySet())
                tasks.add(() -> prices.bars(request.getKey(),request.getValue(),date,end,deadline));
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(6,tasks.size()));
            try {
                JSONObject[] result = MarketRadar.fetchTasks(pool,deadline,tasks);
                int i = 0;
                for (String id : instruments.keySet()) cache.put(id,result[i++]);
            } finally { pool.shutdownNow(); }
            JSONObject starts = entry.optJSONObject("sectorStarts");
            if (starts == null) starts = new JSONObject();
            JSONObject limits = entry.optJSONObject("stockLimitBars");
            if (limits == null) limits = new JSONObject();
            String firstDay = sessions.get(0);
            for (String id : instruments.keySet()) {
                JSONObject series = cache.get(id);
                if (!id.startsWith("BK")) {
                    JSONArray day = series.optJSONArray(firstDay);
                    JSONObject proof = limits.optJSONObject(id);
                    if (day!=null && day.length()>=7) limits.put(id,new JSONObject().put("date",firstDay).put("bar",day));
                    else if (proof!=null && firstDay.equals(proof.optString("date")) && PickQuotes.sameStockBar(day,proof.optJSONArray("bar")))
                        series.put(firstDay,proof.getJSONArray("bar"));
                    continue;
                }
                JSONArray prior = starts.optJSONArray(id), fresh = series.optJSONArray(firstDay);
                if (fresh != null && fresh.optDouble(0) > 0) starts.put(id,fresh);
                else if (prior != null && (fresh == null || Math.abs(prior.optDouble(1)-fresh.optDouble(1)) <= .00001))
                    series.put(firstDay,prior);
            }
            entry.put("sectorStarts",starts);
            entry.put("stockLimitBars",limits);
        }
        for (int h : HORIZONS) {
            JSONObject g = group(entry,h);
            for (String side : new String[]{"rule","ai"}) {
                JSONObject pick = "rule".equals(side) ? rule : ai;
                if (pick == null || finalState(g.getJSONObject(side))) continue;
                if (sessions.size() < h) {
                    boolean missing = indexGap || !index.has(date) || !index.has(end);
                    g.put(side,missing ? state("missing","交易日日线待核实") : state("pending","待第"+h+"个交易日收盘"));
                    continue;
                }
                boolean cash = "WAIT".equals(pick.optString("code"));
                JSONObject industry = cash ? rule : pick;
                String sector = industry.getString("sectorCode");
                String code = pick.getString("code");
                g.put(side,mark(cash ? null : cache.get(code),cache.get(sector),code,sessions.subList(0,h)));
            }
            entry.put("h"+h,g);
        }
        if (studied != null) for (int h : PickSignalStudy.HORIZONS) {
            JSONObject outcomes = entry.optJSONObject("cohort"+h);
            if (outcomes == null) outcomes = new JSONObject();
            for (int i=0;i<studied.length();i++) {
                JSONObject pick = studied.getJSONObject(i);
                String code = pick.getString("code");
                if (outcomes.has(code) && finalState(outcomes.getJSONObject(code))) continue;
                JSONObject value;
                if (sessions.size() >= h)
                    value = mark(cache.get(code),cache.get(pick.getString("sectorCode")),code,sessions.subList(0,h));
                else if (indexGap || !index.has(date) || !index.has(end))
                    value = state("missing","交易日日线待核实");
                else value = state("pending","待第"+h+"个交易日收盘");
                outcomes.put(code,value);
            }
            entry.put("cohort"+h,outcomes);
        }
    }
    static JSONObject mark(JSONObject prices, JSONObject board, String code, List<String> dates) throws JSONException {
        String start = dates.get(0), end = dates.get(dates.size()-1);
        boolean cash = "WAIT".equals(code);
        JSONArray first = cash || prices == null ? null : prices.optJSONArray(start);
        if (!cash) {
            if (first == null) return state("missing","入场日日K缺失或停牌，无法确认成交");
            double open=first.optDouble(0), close=first.optDouble(1), high=first.optDouble(2), low=first.optDouble(3), ref=first.optDouble(4);
            if (!(ref>0 && low>0 && low<=Math.min(open,close) && high>=Math.max(open,close)))
                return state("missing","入场日开高低收或参考昨收待核实");
            double upper=first.optDouble(5), lower=first.optDouble(6);
            if (upper>ref && lower>0 && lower<ref && high<=upper && low>=lower) {
                if (Math.abs(open-upper)<0.00001) return state("excluded","入场日实际涨停价开盘，成交排队未核实").put("from",start);
            } else if (possibleLimit(code,start,first)) return state("missing","入场日实际涨停价待核实").put("from",start);
        }
        double prev = Double.NaN;
        double minLow = cash ? 0 : first.getDouble(0);
        for (String date : dates) {
            if (board == null || board.optJSONArray(date) == null || !(board.getJSONArray(date).optDouble(1)>0)) return state("missing","同期行业日K待核实");
            if (!cash) {
                JSONArray d = prices.optJSONArray(date);
                if (d == null) return state("missing","期间日K缺失或停牌，待核实");
                double open=d.optDouble(0), close=d.optDouble(1), high=d.optDouble(2), low=d.optDouble(3);
                if (!(low>0 && low<=Math.min(open,close) && high>=Math.max(open,close) && d.optDouble(4)>0))
                    return state("missing","期间开高低收或参考昨收待核实");
                minLow = Math.min(minLow, low);
                if (!Double.isNaN(prev) && Math.abs(prev - d.optDouble(4)) > 0.00001)
                    return state("excluded","除权或参考昨收变更，复权口径未核实");
                prev = d.getDouble(1);
            }
        }
        if (!(board.getJSONArray(start).optDouble(0) > 0))
            return state("missing","入场日行业开盘待核实");
        double sector = (board.getJSONArray(end).getDouble(1) / board.getJSONArray(start).getDouble(0) - 1) * 100;
        double pct = cash ? 0 : (prev / first.getDouble(0) - 1) * 100;
        return state("ok",cash ? "现金观望" : "收盘估值").put("from",start).put("through",end)
                .put("pct",pct).put("industryPct",sector).put("excessPct",pct-sector)
                .put("adversePct",cash ? 0 : (minLow/first.getDouble(0)-1)*100);
    }

    // Numeric limits identify ambiguous candles only. A positive exclusion needs the dated, published limit.
    static boolean possibleLimit(String code,String date,JSONArray bar) {
        double open=bar.optDouble(0), high=bar.optDouble(2), low=bar.optDouble(3), ref=bar.optDouble(4);
        if (open < high || open <= ref) return false;
        if (open == low || date.compareTo("2023-04-10")<0) return true;
        boolean growth=code.startsWith("30") || code.startsWith("68");
        double limit=Math.round(ref*(growth ? 120 : 110)+1e-8)/100.0;
        if (open>=limit-0.00001) return true;
        // Before 2026-07-06 a main-board risk warning could carry a symmetric 5% limit.
        double oldHigh=Math.round(ref*105+1e-8)/100.0, oldLow=Math.round(ref*95+1e-8)/100.0;
        return !growth && date.compareTo("2026-07-06")<0 && Math.abs(open-oldHigh)<0.00001 && low>=oldLow;
    }
    private static final class Stats {
        int n, observed, beats, losses, missing, excluded;
        double total, excess, loss;
        void add(JSONObject value, boolean paired) throws JSONException {
            if ("missing".equals(value.optString("state"))) missing++;
            if ("excluded".equals(value.optString("state"))) excluded++;
            if (!"ok".equals(value.optString("state"))) return;
            observed++;
            if (!paired) return;
            n++;
            double r = value.getDouble("pct"), e = value.getDouble("excessPct");
            total += r; excess += e;
            if (e > 1e-9) beats++;
            if (r < 0) { losses++; loss += r; }
        }
        JSONObject json() throws JSONException {
            JSONObject s = new JSONObject().put("n",n).put("observedN",observed).put("lossN",losses)
                    .put("missingN",missing).put("excludedN",excluded);
            if (n > 0) s.put("meanPct",total/n).put("meanExcessPct",excess/n).put("beatPct",100.0*beats/n);
            if (losses > 0) s.put("lossMeanPct",loss/losses);
            return s;
        }
    }
    JSONObject history() throws JSONException {
        JSONArray book;
        synchronized (LOCK) { book = book(); }
        JSONArray rows = new JSONArray();
        Stats[][] stats = {{new Stats(), new Stats()},{new Stats(), new Stats()}};
        for (int i = book.length()-1; i >= 0; i--) {
            JSONObject entry = book.getJSONObject(i), screen = entry.getJSONObject("screen");
            JSONObject r = new JSONObject().put("date",screen.getString("date"));
            if (rulePick(screen) != null) r.put("rulePick",brief(rulePick(screen)));
            if (screen.has("aiPick")) r.put("aiPick",screen.get("aiPick"));
            for (int j = 0; j < HORIZONS.length; j++) {
                int h = HORIZONS[j];
                JSONObject g = group(entry,h), a = g.getJSONObject("rule"), b = g.getJSONObject("ai");
                boolean paired = "ok".equals(a.optString("state")) && "ok".equals(b.optString("state"));
                stats[j][0].add(a,paired); stats[j][1].add(b,paired);
                r.put("h"+h,g);
            }
            rows.put(r);
        }
        JSONObject out = new JSONObject();
        for (int j = 0; j < HORIZONS.length; j++) out.put(String.valueOf(HORIZONS[j]),new JSONObject()
                .put("pairedN",stats[j][0].n).put("rule",stats[j][0].json()).put("ai",stats[j][1].json()));
        return new JSONObject().put("days",rows.length()).put("rows",rows).put("stats",out)
                .put("signalStudy",PickSignalStudy.stats(book));
    }
}
