package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

/** After-close cross-sectional observations. A separate, fresh intraday check is required for a trade. */
final class CloseScreen {
    private static final String INDEX = "sz399317";
    private static final int BATCH = 80, SECTORS_PER_TRACK = 3, STOCKS_PER_SECTOR = 4;
    private static final String EM = "https://push2.eastmoney.com/api/qt/ulist.np/get?fltt=2&invt=2&secids=";
    private static final Charset GB = Charset.forName("GB18030");

    private CloseScreen() {}

    static JSONObject scan(JSONObject monthly, long now) throws Exception {
        String date = screenDate(now);
        String membership = monthly == null ? "" : monthly.optString("membershipDate");
        JSONObject stocks = monthly == null ? null : monthly.optJSONObject("stocks");
        JSONObject industries = monthly == null ? null : monthly.optJSONObject("sectors");
        if (stocks == null || industries == null || !membership.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                || membership.compareTo(date) > 0 || !membership.startsWith(monthly.optString("month") + "-")
                || TradeTiming.timestamp(date + "T15:00:00+08:00") - TradeTiming.timestamp(membership + "T15:00:00+08:00") > 45L * 86400000)
            throw new IOException("交易日对应的行业名册未就绪，请更新月度数据。");

        Map<String,Group> groups = new LinkedHashMap<>();
        List<String> symbols = new ArrayList<>();
        for (Iterator<String> it = stocks.keys(); it.hasNext();) {
            String code = it.next();
            if (!code.matches("(6[0-9]|00|30)[0-9]{4}")) continue;
            JSONObject member = stocks.optJSONObject(code);
            String sector = member == null ? "" : member.optString("sector");
            JSONObject industry = industries.optJSONObject(sector);
            if (industry == null || !sector.matches("BK[0-9]{4,6}") || industry.optString("name").isEmpty()) continue;
            Group group = groups.get(sector);
            if (group == null) {
                group = new Group(sector, industry.getString("name"));
                groups.put(sector, group);
            }
            group.size++;
            symbols.add(PhoneMarket.symbol(code));
        }
        if (symbols.isEmpty()) throw new IOException("月度名册中缺少可核对的沪深行业成份。");
        Collections.sort(symbols);
        int expected = symbols.size();
        symbols.add(0, INDEX);
        String through = PhoneMarket.iso(now).replaceAll("[-:T]", "").substring(0,14);
        String day = date.replace("-", "");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(65);
        long quotesUntil = deadline - TimeUnit.SECONDS.toNanos(18);
        ExecutorService workers = Executors.newFixedThreadPool(6);
        try {
            List<Callable<JSONObject>> tasks = new ArrayList<>();
            for (int start = 0; start < symbols.size(); start += BATCH) {
                List<String> chunk = symbols.subList(start, Math.min(start + BATCH, symbols.size()));
                tasks.add(() -> batch(chunk, day, through, quotesUntil));
            }
            JSONObject index = null;
            int verified = 0;
            for (JSONObject part : MarketRadar.fetchTasks(workers, quotesUntil, tasks)) {
                for (Iterator<String> it = part.keys(); it.hasNext();) {
                    String id = it.next();
                    JSONObject row = part.getJSONObject(id);
                    if (INDEX.equals(id)) { index = row; continue; }
                    Group group = groups.get(stocks.getJSONObject(id.substring(2)).optString("sector"));
                    group.quotes.add(row);
                    verified++;
                }
            }
            if (index == null || verified * 4 < expected * 3)
                throw new IOException("收盘行情覆盖不足（" + verified + "/" + expected + " 只，国证A指"
                        + (index == null ? "缺失" : "已核实") + "），可稍后重试。");
            List<Group> selected = selectGroups(groups, index);
            List<JSONObject> shortlist = shortlist(selected);
            long signalAt = TradeTiming.timestamp(date + "T15:00:00+08:00");
            tasks.clear();
            for (JSONObject row : shortlist) {
                String code = row.getString("code");
                // Today's verified close can itself satisfy the strict two-month single-day threshold.
                tasks.add(() -> dailyActivity(row) ? new JSONObject().put("state","pass")
                        : ActivityScreen.measure(ActivityScreen.history(code, signalAt, deadline), code, signalAt));
            }
            JSONObject[] checks = MarketRadar.fetchTasks(workers, deadline, tasks);
            Set<String> active = new HashSet<>();
            JSONObject activity = activityCoverage(shortlist,checks,active);
            JSONArray candidates = finish(shortlist, active);
            Map<String,JSONObject> priceSample = new LinkedHashMap<>();
            JSONObject discovery = StockDiscovery.build(groups,index,date,priceSample);
            for (int i=0;i<candidates.length();i++) {
                JSONObject candidate = candidates.getJSONObject(i);
                String code = candidate.getString("code");
                if (!priceSample.containsKey(code)) priceSample.put(code,new JSONObject(candidate.toString()));
                priceSample.get(code).put("entryEligible",true);
            }
            StockDiscovery.checkEntries(discovery,priceSample,StockDiscovery.breakoutPanel(discovery,groups),active,workers,signalAt,
                    System.nanoTime()+TimeUnit.SECONDS.toNanos(25));
            enrichCandidates(candidates, discovery.optJSONObject("entryScreen"));
            boolean pending = activity.getInt("partial") + activity.getInt("missing") > 0;
            String coverage = "沪深收盘 " + verified + "/" + expected + " 只，按行业成份等权统计；入围行业 "
                    + selected.size() + " 个。历史活跃度通过 " + active.size() + " 只，未通过 " + activity.getInt("blocked")
                    + " 只，记录不全 " + activity.getInt("partial") + " 只，未取得记录 " + activity.getInt("missing")
                    + " 只。名册 " + membership + "。" + (pending ? "待补齐后再确定名单。" : "");
            StringBuilder observedCodes = new StringBuilder("|");
            for (Group group : groups.values()) {
                if (group.quotes.size()<3 || group.quotes.size()*4<group.size*3) continue;
                for (JSONObject quote : group.quotes) observedCodes.append(quote.getString("code")).append('|');
            }
            return new JSONObject().put("date",date).put("asOf",date + "T15:00:00+08:00").put("coverage",coverage)
                    .put("ageVerifiedCodes",observedCodes.toString()).put("ageRoster",membership)
                    .put("benchmark",new JSONObject().put("name","国证A指").put("dayPct",index.getDouble("day"))
                            .put("fiveDayPct",index.getDouble("five")))
                    .put("activityCoverage",activity).put("complete",!pending).put("poolPending",pending).put("candidates",candidates)
                    .put("discovery",discovery);
        } finally { workers.shutdownNow(); }
    }

    static JSONObject activityCoverage(List<JSONObject> shortlist, JSONObject[] checks, Set<String> passed) throws JSONException {
        int blocked = 0, partial = 0, missing = 0;
        for (int i = 0; i < shortlist.size(); i++) {
            JSONObject check = checks[i];
            String state = check.optString("state");
            if ("pass".equals(state)) passed.add(shortlist.get(i).getString("code"));
            else if ("block".equals(state)) blocked++;
            else if (check.optInt("sessions6") > 0) partial++;
            else missing++;
        }
        return new JSONObject().put("passed",passed.size()).put("blocked",blocked).put("partial",partial).put("missing",missing);
    }

    static String screenDate(long now) throws IOException {
        Calendar local = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        local.setTimeInMillis(now);
        int minute = PhoneMarket.minutes(local);
        if (PhoneMarket.session(local) && minute >= 555 && minute < 900)
            throw new IOException("交易时段请使用盘中核验，盘后名单在收盘后生成。");
        return PhoneMarket.lastCompletedDay(now);
    }

    private static JSONObject batch(List<String> ids, String day, String through, long deadline) throws Exception {
        StringBuilder path = new StringBuilder();
        for (String id : ids) {
            if (path.length() > 0) path.append(',');
            path.append(id);
        }
        JSONObject out = new JSONObject();
        try {
            String body = tencent(path.toString(), deadline);
            Set<String> wanted = new HashSet<>(ids);
            for (String line : body.split(";")) {
                String[] f = line.trim().split("~", -1);
                if (f.length <= 63 || !f[0].startsWith("v_") || f[0].length() < 12) continue;
                String id = f[0].substring(2,10);
                if (!f[0].startsWith("v_" + id + "=\"") || !wanted.contains(id) || !id.substring(2).equals(f[2])) continue;
                try {
                    JSONObject row = quote(id, f[1], f[30], day, through, Double.parseDouble(f[3]), Double.parseDouble(f[4]),
                            Double.parseDouble(f[32]), Double.parseDouble(f[63]), Double.parseDouble(f[37]) * 10000,
                            INDEX.equals(id) ? 0 : Double.parseDouble(f[38]));
                    if (row != null) {
                        valuation(row,"pe",f[39]);
                        valuation(row,"pb",f[46]);
                        out.put(id, row);
                    }
                } catch (NumberFormatException ignored) { }
            }
        } catch (IOException unavailable) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("扫描已取消。");
        }
        // Suspended/delisted securities often lack a usable close. Retry only incomplete batches or the benchmark.
        if (out.length() * 4 >= ids.size() * 3 && (!ids.contains(INDEX) || out.has(INDEX))) return out;
        StringBuilder missing = new StringBuilder();
        for (String id : ids) if (!out.has(id)) {
            if (missing.length() > 0) missing.append(',');
            missing.append(id.startsWith("sh") ? "1." : "0.").append(id.substring(2));
        }
        JSONObject reply = SectorMembers.read(EM + missing + "&fields=f2,f3,f6,f8,f12,f13,f14,f18,f23,f109,f124", deadline);
        JSONObject data = reply.optJSONObject("data");
        JSONArray rows = data == null || reply.optInt("rc",-1) != 0 ? null : data.optJSONArray("diff");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null || (r.optInt("f13",-1) != 1 && r.optInt("f13",-1) != 0)) continue;
            String id = (r.optInt("f13") == 1 ? "sh" : "sz") + r.optString("f12");
            if (!ids.contains(id) || out.has(id)) continue;
            long epoch = r.optLong("f124");
            if (epoch <= 0 || epoch >= 4102444800L) continue;
            String stamp = PhoneMarket.iso(epoch * 1000L).replaceAll("[-:T]", "").substring(0,14);
            JSONObject row = quote(id,r.optString("f14"),stamp,day,through,r.optDouble("f2"),r.optDouble("f18"),
                    r.optDouble("f3"),r.optDouble("f109"),r.optDouble("f6"),INDEX.equals(id) ? 0 : r.optDouble("f8"));
            if (row != null) {
                valuation(row,"pb",r.optString("f23"));
                out.put(id,row);
            }
        }
        return out;
    }

    private static void valuation(JSONObject row,String key,String value) throws JSONException {
        try {
            double ratio = Double.parseDouble(value);
            if (!Double.isNaN(ratio) && !Double.isInfinite(ratio) && ratio != 0) row.put(key,ratio);
        } catch (NumberFormatException ignored) { }
    }

    private static String tencent(String ids, long deadline) throws IOException {
        int remaining = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining < 100) throw new InterruptedIOException("收盘行情请求超时");
        HttpsURLConnection conn = (HttpsURLConnection) new URL("https://qt.gtimg.cn/q=" + ids).openConnection();
        try {
            conn.setConnectTimeout(Math.min(3500,remaining));
            conn.setReadTimeout(Math.min(4000,remaining));
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent","TradeCheck/Android");
            if (conn.getResponseCode() != 200) throw new IOException("收盘行情暂不可用");
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline || bytes.size() + n > 128 * 1024)
                        throw new InterruptedIOException("收盘行情请求未完成");
                    bytes.write(buffer,0,n);
                }
                return new String(bytes.toByteArray(),GB);
            }
        } finally { conn.disconnect(); }
    }

    static JSONObject quote(String id,String name,String stamp,String date,String through,double last,double prev,
                            double day,double five,double amount,double turnover) throws JSONException {
        if (!stamp.matches("[0-9]{14}") || !stamp.startsWith(date) || stamp.substring(8).compareTo("150000") < 0
                || stamp.substring(8,10).compareTo("23") > 0 || stamp.substring(10,12).compareTo("59") > 0
                || stamp.substring(12,14).compareTo("59") > 0 || stamp.compareTo(through) > 0
                || name.trim().isEmpty() || name.length() > 32 || !(last > 0 && prev > 0 && last < 1e6 && prev < 1e6)
                || !(day > -100 && day < 150 && five > -100 && five < 300 && amount > 0 && amount < 1e14)
                || !(turnover >= 0 && turnover <= 100) || Math.abs(100 * (last / prev - 1) - day) > 0.13) return null;
        return new JSONObject().put("code",id.substring(2)).put("name",name.trim()).put("close",last).put("day",day)
                .put("previousClose",prev).put("five",five).put("amount",amount).put("turnover",turnover);
    }

    static boolean dailyActivity(JSONObject row) throws JSONException {
        return BigDecimal.valueOf(row.getDouble("close")).compareTo(
                BigDecimal.valueOf(row.getDouble("previousClose")).multiply(BigDecimal.valueOf(1.05))) > 0;
    }

    static final class Group {
        final String code, name;
        final List<JSONObject> quotes = new ArrayList<>();
        int size;
        double day, five, breadth;
        boolean repair;
        Group(String code,String name) { this.code=code; this.name=name; }
    }

    static List<Group> selectGroups(Map<String,Group> groups, JSONObject index) throws JSONException {
        List<Group> repair = new ArrayList<>(), leaders = new ArrayList<>();
        double market = index.getDouble("day"), marketFive = index.getDouble("five");
        for (Group g : groups.values()) {
            int n = g.quotes.size();
            if (n < 3 || n * 4 < g.size * 3) continue;
            double day = 0, five = 0, prior = 0;
            int up = 0;
            for (JSONObject r : g.quotes) {
                double d = r.getDouble("day"), f = r.getDouble("five");
                day += d; five += f; prior += precedingFour(d,f);
                if (d > 0) up++;
            }
            g.day = day/n; g.five = five/n; g.breadth = 100.0*up/n;
            if (g.day <= Math.max(0, market) || g.breadth < 60) continue;
            double before = prior/n;
            g.repair = before < 0 && before < precedingFour(market,marketFive);
            if (g.repair) repair.add(g);
            else if (g.five > Math.max(0,marketFive)) leaders.add(g);
        }
        for (List<Group> track : java.util.Arrays.asList(repair,leaders)) Collections.sort(track,(a,b) -> {
            int day = Double.compare(b.day,a.day), breadth = Double.compare(b.breadth,a.breadth);
            return day != 0 ? day : breadth != 0 ? breadth : a.code.compareTo(b.code);
        });
        List<Group> selected = new ArrayList<>();
        for (int i = 0; i < SECTORS_PER_TRACK; i++) {
            if (repair.size() > i) selected.add(repair.get(i));
            if (leaders.size() > i) selected.add(leaders.get(i));
        }
        return selected;
    }

    private static double precedingFour(double day,double five) { return 100 * ((100+five)/(100+day)-1); }

    static boolean watchLiquidity(double day,double turnover,double amountYi) {
        return day < 9.5 && turnover >= 0.5 && turnover <= 25 && amountYi >= 0.5;
    }

    static List<JSONObject> shortlist(List<Group> groups) throws JSONException {
        List<List<JSONObject>> lists = new ArrayList<>();
        for (Group g : groups) {
            List<JSONObject> leaders = new ArrayList<>();
            for (JSONObject q : g.quotes) {
                String name = q.getString("name").toUpperCase(Locale.ROOT);
                double day = q.getDouble("day"), five = q.getDouble("five"), turnover = q.getDouble("turnover");
                if (name.matches("^(S?\\*?ST|N|C|退市).*") || name.endsWith("退") || day < Math.min(g.day + 0.3, 4.5)
                        || five <= g.five || !watchLiquidity(day,turnover,q.getDouble("amount")/1e8)) continue;
                leaders.add(q);
            }
            Collections.sort(leaders,(a,b) -> {
                int d = Double.compare(b.optDouble("day"),a.optDouble("day"));
                int f = Double.compare(b.optDouble("five"),a.optDouble("five"));
                int amount = Double.compare(b.optDouble("amount"),a.optDouble("amount"));
                return d != 0 ? d : f != 0 ? f : amount != 0 ? amount : a.optString("code").compareTo(b.optString("code"));
            });
            List<JSONObject> selected = new ArrayList<>();
            for (int i = 0; i < Math.min(STOCKS_PER_SECTOR,leaders.size()); i++) {
                JSONObject q = leaders.get(i);
                String reason = String.format(Locale.ROOT,"行业 %.0f%% 成份上涨，个股当日跑赢行业 %.2f 个百分点，成交 %.2f 亿、换手 %.2f%%。",
                        g.breadth,q.getDouble("day")-g.day,q.getDouble("amount")/1e8,q.getDouble("turnover"));
                selected.add(new JSONObject().put("code",q.getString("code")).put("name",q.getString("name"))
                        .put("sectorCode",g.code).put("sectorName",g.name).put("track",g.repair ? "前期回落后修复" : "持续领涨")
                        .put("reason",reason).put("close",q.getDouble("close")).put("previousClose",q.getDouble("previousClose"))
                        .put("dayPct",q.getDouble("day"))
                        .put("fiveDayPct",q.getDouble("five")).put("sectorDayPct",round(g.day)).put("sectorFiveDayPct",round(g.five))
                        .put("sectorBreadthPct",round(g.breadth)).put("turnoverPct",q.getDouble("turnover"))
                        .put("amountYi",round(q.getDouble("amount")/1e8)));
            }
            lists.add(selected);
        }
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < STOCKS_PER_SECTOR; i++) for (List<JSONObject> rows : lists)
            if (rows.size() > i) out.add(rows.get(i));
        return out;
    }

    private static double round(double value) { return Math.round(value*100)/100.0; }

    static JSONArray finish(List<JSONObject> shortlist, Set<String> active) throws JSONException {
        JSONArray result = new JSONArray();
        Map<String,Integer> counts = new HashMap<>();
        for (JSONObject row : shortlist) {
            if (!active.contains(row.getString("code"))) continue;
            String group = row.getString("sectorCode");
            int count = counts.containsKey(group) ? counts.get(group) : 0;
            if (count >= 2) continue;
            counts.put(group,count+1);
            result.put(row.put("rank",result.length()+1));
            if (result.length() == 6) break;
        }
        return result;
    }

    private static void enrichCandidates(JSONArray candidates, JSONObject entryScreen) throws JSONException {
        JSONObject byCode = entryScreen == null ? null : entryScreen.optJSONObject("byCode");
        if (byCode == null || candidates.length() == 0) return;
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject c = candidates.getJSONObject(i);
            JSONObject v = byCode.optJSONObject(c.optString("code"));
            if (v != null) {
                if (v.has("aiScore")) c.put("aiScore", v.getInt("aiScore"));
                if (v.has("pattern")) c.put("pattern", v.getString("pattern"));
                if (v.has("quantSummary")) c.put("quantSummary", v.getString("quantSummary"));
                if (v.has("bias5Pct")) c.put("bias5Pct", round(v.getDouble("bias5Pct")));
                if (v.has("bias20Pct")) c.put("bias20Pct", v.getDouble("bias20Pct"));
                if (v.has("riskPct")) c.put("riskPct", round(v.getDouble("riskPct")));
                if (v.has("ratio")) c.put("payoffRatio", round(v.getDouble("ratio")));
                if (v.has("state")) c.put("entryState", v.getString("state"));
            }
            rows.add(c);
        }
        Collections.sort(rows, (a, b) -> {
            int pass = Boolean.compare("pass".equals(b.optString("entryState")), "pass".equals(a.optString("entryState")));
            if (pass != 0) return pass;
            int score = Integer.compare(b.optInt("aiScore", 0), a.optInt("aiScore", 0));
            return score != 0 ? score : Integer.compare(a.optInt("rank", 99), b.optInt("rank", 99));
        });
        while (candidates.length() > 0) candidates.remove(0);
        for (int i = 0; i < rows.size(); i++) candidates.put(rows.get(i).put("rank", i + 1));
    }
}
