package cn.jiaoyijiancha.app;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CancellationException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Independent Shanghai/Shenzhen intraday scan. All timestamps originate in the quote feeds. */
final class MarketRadar {
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static final String MINUTES = "https://web.ifzq.gtimg.cn/appstock/app/minute/query?code=";
    private static final String LIST = "https://push2.eastmoney.com/api/qt/clist/get?pn=1&po=1&np=1&fltt=2&fid=f6";
    private static final String FIELDS = "&fields=f2,f3,f6,f12,f13,f14,f104,f105,f106,f109,f124";
    private static final String BROAD = LIST + "&pz=1&fs=i:0.399317" + FIELDS;
    private static final String BOARD_QUOTES = "https://push2.eastmoney.com/api/qt/ulist.np/get?fltt=2&invt=2&secids=";
    private static final long FRESH_MS = 180_000;
    private static final int MEMBERS_PER_SECTOR = 20;
    private static String cached = "", cachePhase = "";
    private static long cacheAt;

    private MarketRadar() {}

    // One bounded fetch shared by the order review, manual scan and scheduled job in this process.
    static synchronized JSONObject load(JSONObject monthlySnapshot) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("扫描已取消。");
        long now = System.currentTimeMillis();
        String phase = phaseKey(now);
        if (!cached.isEmpty() && phase.equals(cachePhase) && now >= cacheAt && now - cacheAt < 60_000) {
            JSONObject copy = new JSONObject(cached);
            if (!copy.optBoolean("live") || now < copy.optLong("validUntilMs")) return copy;
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(22);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            JSONObject[] core = fetch(pool, deadline, MINUTES + "sh000001", MINUTES + "sz399001", BROAD);
            JSONObject result = classify(core, System.currentTimeMillis());
            if ("rebound".equals(result.optString("state"))) {
                JSONObject roster = monthlySnapshot == null ? null : monthlySnapshot.optJSONObject("sectors");
                JSONArray boards = boardQuotes(roster, pool, deadline);
                List<JSONObject> shortlistBoards = sectors(boards, roster, first(core[2]), System.currentTimeMillis());
                long marketTime = TradeTiming.timestamp(result.getString("asOf"));
                List<JSONObject> selected = ReboundBoards.select(shortlistBoards, first(core[2]), result.getLong("marketConfirmedAtMs"),
                        marketTime, System.currentTimeMillis(), deadline, pool);
                Collections.sort(selected, (a,b) -> ReboundRecovery.compare(a.optJSONObject("recovery"),b.optJSONObject("recovery")));
                // Check a bounded number of industries across their membership before ranking individual leaders.
                selected = BoardParticipation.select(selected.subList(0, Math.min(3, selected.size())), monthlySnapshot,
                        marketTime, System.currentTimeMillis(), deadline - TimeUnit.SECONDS.toNanos(4), pool);
                selected = new ArrayList<>(selected);
                Collections.sort(selected, (a,b) -> {
                    int repair = ReboundRecovery.compare(a.optJSONObject("recovery"),b.optJSONObject("recovery"));
                    if (repair != 0) return repair;
                    int support = Double.compare(stableFraction(b), stableFraction(a));
                    return support != 0 ? support : compareStrength(a,b);
                });
                selected = selected.subList(0, Math.min(2, selected.size()));
                String[] urls = new String[selected.size()];
                for (int i = 0; i < urls.length; i++)
                    urls[i] = LIST + "&pz=" + MEMBERS_PER_SECTOR + "&fs=b%3A" + selected.get(i).getString("code") + FIELDS + ",f8,f15,f16,f17,f18";
                JSONObject[] replies = fetch(pool, deadline, urls);
                Map<String, JSONObject> members = new HashMap<>();
                for (int i = 0; i < urls.length; i++) members.put(selected.get(i).getString("code"), replies[i]);
                List<IndustrySample> shortlist = sampleIndustries(selected, members, result, System.currentTimeMillis());
                // Alternate industries so one large industry cannot use the entire shared time budget.
                Map<String,JSONObject> orders = new LinkedHashMap<>();
                for (int i = 0; i < MEMBERS_PER_SECTOR; i++) {
                    for (IndustrySample sample : shortlist) {
                        if (i >= sample.shortlist.size()) continue;
                        JSONObject stock = sample.shortlist.get(i);
                        String code = stock.getString("code");
                        HistoricalQuoteCache.observe(PhoneMarket.symbol(code), stock.getDouble("entryPrice"),
                                stock.getDouble("previousClose"), TradeTiming.timestamp(stock.getString("asOf")), System.currentTimeMillis());
                        orders.put(code, stock);
                    }
                }
                List<Callable<JSONObject>> dailyTasks = new ArrayList<>();
                for (Map.Entry<String,JSONObject> entry : orders.entrySet()) {
                    String code = entry.getKey();
                    String symbol = PhoneMarket.symbol(code);
                    JSONObject stock = entry.getValue();
                    dailyTasks.add(() -> {
                        long at = System.currentTimeMillis();
                        JSONObject raw = ActivityScreen.history(code, at, deadline);
                        JSONObject activity = ActivityScreen.measure(raw, code, at);
                        JSONObject proof = new JSONObject().put("activity", activity).put("history", raw);
                        if ("pass".equals(activity.optString("state"))) {
                            JSONObject payoff = ActivityScreen.payoff(raw, symbol, stock.getDouble("entryPrice"), stock.getDouble("previousClose"),
                                    TradeTiming.timestamp(stock.getString("asOf")), System.currentTimeMillis());
                            if (payoff != null) proof.put("payoff", payoff);
                        }
                        return proof;
                    });
                }
                JSONObject[] daily = fetchTasks(pool, deadline, dailyTasks);
                Map<String, JSONObject> minutes = new HashMap<>(), histories = new HashMap<>();
                int pos = 0;
                List<String> active = new ArrayList<>(), evidenceUrls = new ArrayList<>();
                for (String code : orders.keySet()) {
                    JSONObject proof = daily[pos++];
                    histories.put(code, proof);
                    JSONObject activity = proof.optJSONObject("activity");
                    if (activity == null || !"pass".equals(activity.optString("state"))) continue;
                    active.add(code);
                    String symbol = PhoneMarket.symbol(code);
                    evidenceUrls.add(ScreenerVolume.url(symbol));
                    if (!proof.has("payoff")) evidenceUrls.add(ScreenerPayoff.url(symbol));
                }
                JSONObject[] data = fetch(pool, deadline, evidenceUrls.toArray(new String[0]));
                pos = 0;
                for (String code : active) {
                    minutes.put(code, data[pos++]);
                    JSONObject proof = histories.get(code);
                    if (!proof.has("payoff")) proof.put("daily", data[pos++]);
                }
                now = System.currentTimeMillis();
                result = classify(core, now);
                if ("rebound".equals(result.optString("state"))) addCandidates(result, selected, members, minutes, histories,
                        boards.length(), shortlistBoards.size(), now, deadline);
            }
            cacheAt = System.currentTimeMillis();
            cachePhase = phase; // A request straddling a session boundary cannot seed the next phase's cache.
            cached = result.toString();
            return result;
        } finally { pool.shutdownNow(); }
    }

    private static JSONObject[] fetch(ExecutorService pool, long deadline, String... urls) throws InterruptedIOException {
        List<Callable<JSONObject>> calls = new ArrayList<>();
        for (String url : urls) calls.add(() -> SectorMembers.read(url, deadline));
        return fetchTasks(pool, deadline, calls);
    }

    static JSONObject[] fetchTasks(ExecutorService pool, long deadline, List<Callable<JSONObject>> calls) throws InterruptedIOException {
        JSONObject[] result = new JSONObject[calls.size()];
        try {
            List<Future<JSONObject>> futures = pool.invokeAll(calls, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            for (int i = 0; i < result.length; i++) {
                try { result[i] = futures.get(i).get(); }
                catch (CancellationException | ExecutionException failed) { result[i] = new JSONObject(); }
            }
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("扫描已取消。");
        }
        return result;
    }

    private static Calendar cn(long time) {
        Calendar c = Calendar.getInstance(SHANGHAI);
        c.setTimeInMillis(time);
        return c;
    }

    private static String phaseKey(long time) {
        Calendar c = cn(time);
        return PhoneMarket.iso(time).substring(0, 10) + "/" + PhoneMarket.phase(PhoneMarket.minutes(c));
    }

    private static boolean continuous(long now) {
        Calendar c = cn(now);
        PhoneMarket.Phase phase = PhoneMarket.phase(PhoneMarket.minutes(c));
        return PhoneMarket.session(c) && (phase == PhoneMarket.Phase.MORNING || phase == PhoneMarket.Phase.AFTERNOON);
    }

    private static String phaseName(long now) {
        Calendar c = cn(now);
        if (!PhoneMarket.session(c)) return "休市日";
        switch (PhoneMarket.phase(PhoneMarket.minutes(c))) {
            case LUNCH: return "午间休市";
            case CLOSED: return "收盘后";
            case CLOSE_AUCTION: return "收盘集合竞价";
            case MORNING: case AFTERNOON: return "连续竞价";
            default: return "开盘前";
        }
    }

    private static double pct(double price, double base) { return (price / base - 1) * 100; }
    private static String signed(double value) { return String.format(Locale.ROOT, "%+.2f", value); }
    private static boolean positive(double price) { return price > 0 && price < 1_000_000; }
    private static boolean percent(double n) { return n >= -100 && n <= 999; }

    private static final class Trace {
        long stamp;
        int start, last, trough;
        double[] prices;
        double previous;
        double day, ten = Double.NaN, recovery;
        boolean weakening;
        boolean fastFall, rebound;
    }

    private static Trace trace(JSONObject reply, String symbol, long now) {
        JSONObject data = reply.optJSONObject("data");
        JSONObject series = data == null ? null : data.optJSONObject(symbol);
        JSONObject ticks = series == null ? null : series.optJSONObject("data");
        JSONObject quotes = series == null ? null : series.optJSONObject("qt");
        JSONArray quote = quotes == null ? null : quotes.optJSONArray(symbol);
        JSONArray rows = ticks == null ? null : ticks.optJSONArray("data");
        if (reply.optInt("code", -1) != 0 || rows == null || rows.length() == 0 || rows.length() > 250
                || quote == null || !symbol.substring(2).equals(quote.optString(2))) return null;
        String day = ticks.optString("date"), quoteTime = quote.optString(30);
        double previous = quote.optDouble(4);
        if (!day.matches("[0-9]{8}") || !quoteTime.matches("[0-9]{14}") || !quoteTime.startsWith(day) || !positive(previous)) return null;
        Calendar stamp = cn(now);
        stamp.clear();
        stamp.setLenient(false);
        int hour = Integer.parseInt(quoteTime.substring(8, 10)), minuteOfHour = Integer.parseInt(quoteTime.substring(10, 12));
        stamp.set(Integer.parseInt(day.substring(0, 4)), Integer.parseInt(day.substring(4, 6)) - 1,
                Integer.parseInt(day.substring(6)), hour, minuteOfHour, Integer.parseInt(quoteTime.substring(12)));
        try { if (stamp.getTimeInMillis() > now) return null; } catch (IllegalArgumentException badDate) { return null; }
        int quoteMinute = hour * 60 + minuteOfHour;
        double[] prices = new double[901];
        int last = -1, start = -1;
        for (int i = 0; i < rows.length(); i++) {
            String[] item = rows.optString(i).split(" ", 3);
            if (item.length < 2 || !item[0].matches("([01][0-9]|2[0-3])[0-5][0-9]")) return null;
            int hhmm = Integer.parseInt(item[0]), minute = hhmm / 100 * 60 + hhmm % 100;
            if (minute < 570 || minute > 900 || (minute > 690 && minute < 780) || minute <= last) return null;
            // Tencent labels the unfinished bar by its closing minute. Use the final completed row.
            if (minute > quoteMinute) {
                if (i == rows.length() - 1 && minute == quoteMinute + 1 && last == quoteMinute) break;
                return null;
            }
            double p;
            try { p = Double.parseDouble(item[1]); } catch (NumberFormatException invalid) { return null; }
            if (!positive(p)) return null;
            if (minute != last + 1) start = minute;
            prices[minute] = p;
            last = minute;
        }
        if (last < 0) return null;
        stamp.set(Calendar.HOUR_OF_DAY, last / 60);
        stamp.set(Calendar.MINUTE, last % 60);
        stamp.set(Calendar.SECOND, 0);
        Trace t = new Trace();
        try { t.stamp = stamp.getTimeInMillis(); } catch (IllegalArgumentException badDate) { return null; }
        if (!PhoneMarket.session(stamp) || t.stamp > now) return null;
        if (!PhoneMarket.comparableSnapshot(t.stamp, now, FRESH_MS)) {
            Calendar current = cn(now);
            int clockMinute = PhoneMarket.minutes(current);
            boolean priorClose = !PhoneMarket.session(current) || clockMinute < 570;
            if (!priorClose || last != 900 || !PhoneMarket.iso(t.stamp).startsWith(PhoneMarket.lastCompletedDay(now))) return null;
        }
        t.day = pct(prices[last], previous);
        t.prices = prices;
        t.start = start;
        t.last = last;
        t.previous = previous;
        if (!percent(t.day)) return null;
        if (last - start < 10) return t;
        t.ten = pct(prices[last], prices[last - 10]);
        double high = prices[last - 10];
        for (int m = last - 9; m <= last; m++) high = Math.max(high, prices[m]);
        double recentFive = pct(prices[last], prices[last - 5]);
        double priorFive = pct(prices[last - 5], prices[last - 10]);
        t.fastFall = pct(prices[last], high) <= -0.8 && recentFive <= -0.18;
        t.weakening = t.day <= -0.6 && t.ten <= -0.25 && priorFive <= -0.08 && recentFive <= -0.08;

        // A low must follow a drawdown, then survive two rising five-minute legs in this continuous session.
        t.trough = troughAt(t, last);
        t.recovery = pct(prices[last], prices[t.trough]);
        t.rebound = rebounded(t, last, t.trough);
        return t;
    }

    private static int troughAt(Trace t, int end) {
        int window = Math.max(t.start, end - 60), low = window;
        for (int m = window + 1; m <= end; m++) if (t.prices[m] <= t.prices[low]) low = m;
        return low;
    }

    private static boolean rebounded(Trace t, int end, int low) {
        if (low > end - 10) return false;
        double[] p = t.prices;
        int window = Math.max(t.start, end - 60);
        double peak = window == 570 ? t.previous : p[window], recentHigh = p[end - 10];
        for (int m = window; m <= low; m++) peak = Math.max(peak, p[m]);
        for (int m = end - 9; m <= end; m++) recentHigh = Math.max(recentHigh, p[m]);
        return pct(p[low], peak) <= -0.8 && pct(p[end], p[low]) >= 0.55
                && pct(p[end - 5], p[end - 10]) >= 0.12 && pct(p[end], p[end - 5]) >= 0.12
                && pct(p[end], recentHigh) >= -0.18;
    }

    // Replay both completed series minute by minute. An older low cannot confirm the present episode.
    private static long jointConfirmation(Trace sh, Trace sz) {
        if (!sh.rebound || !sz.rebound) return 0;
        for (int m = Math.max(sh.trough, sz.trough) + 10; m <= Math.min(sh.last, sz.last); m++) {
            if (troughAt(sh,m) == sh.trough && troughAt(sz,m) == sz.trough
                    && rebounded(sh,m,sh.trough) && rebounded(sz,m,sz.trough)) return sh.stamp - (sh.last - m) * 60_000L;
        }
        return 0;
    }

    private static JSONArray rows(JSONObject reply) {
        JSONObject data = reply == null ? null : reply.optJSONObject("data");
        return data != null && reply.optInt("rc", -1) == 0 ? data.optJSONArray("diff") : null;
    }

    private static JSONObject first(JSONObject reply) {
        JSONArray values = rows(reply);
        return values == null || values.length() != 1 ? null : values.optJSONObject(0);
    }

    private static int total(JSONObject row) {
        int up = row.optInt("f104", -1), down = row.optInt("f105", -1), flat = row.optInt("f106", -1);
        if (up < 0 || down < 0 || flat < 0 || Math.max(up, Math.max(down, flat)) >= 10000) return 0;
        return up + down + flat;
    }

    private static long time(JSONObject row) { return row.optLong("f124", 0) * 1000L; }

    private static boolean snapshotMatches(JSONObject row, long marketTime, long now) {
        if (row == null) return false;
        long stamp = time(row);
        if (continuous(now)) return PhoneMarket.comparableSnapshot(stamp, now, FRESH_MS)
                && Math.abs(stamp - marketTime) < FRESH_MS;
        // Index publishers may refresh an unchanged morning/closing quote during the break.
        if (stamp < marketTime - 60_000 || stamp > now || !PhoneMarket.iso(stamp).substring(0, 10)
                .equals(PhoneMarket.iso(marketTime).substring(0, 10))) return false;
        return PhoneMarket.minutes(cn(marketTime)) == 900 || PhoneMarket.minutes(cn(stamp)) < 780;
    }

    static JSONObject classify(JSONObject[] feeds, long now) throws JSONException {
        String phase = phaseName(now);
        JSONObject out = new JSONObject().put("reboundRuleVersion", 4).put("state", "unavailable").put("asOf", "").put("live", false)
                .put("alertable", false).put("sectors", new JSONArray()).put("stocks", new JSONArray())
                .put("market", phase + "。沪深指数同期分时不足，暂无法判定。")
                .put("coverage", "腾讯财经上证指数、深证成指逐分钟行情；东方财富国证A指成分涨跌家数。");
        Trace sh = trace(feeds[0], "sh000001", now), sz = trace(feeds[1], "sz399001", now);
        if (sh == null || sz == null || Math.abs(sh.stamp - sz.stamp) >= FRESH_MS) return out;
        long oldest = Math.min(sh.stamp, sz.stamp);
        JSONObject broad = first(feeds[2]);
        boolean breadth = broad != null && "399317".equals(broad.optString("f12")) && broad.optInt("f13", -1) == 0
                && total(broad) >= 1000 && total(broad) < 10000 && snapshotMatches(broad, oldest, now);
        String summary = phase + "。上证 " + signed(sh.day) + "%，深成 " + signed(sz.day) + "%。";
        if (!Double.isNaN(sh.ten) && !Double.isNaN(sz.ten))
            summary += "近10分钟分别 " + signed(sh.ten) + "%、" + signed(sz.ten) + "%。";
        summary += breadth ? "国证A指样本上涨 " + broad.optInt("f104") + " 家、下跌 " + broad.optInt("f105")
                + " 家、平盘 " + broad.optInt("f106") + " 家。" : "国证A指广度暂缺。";
        out.put("asOf", PhoneMarket.iso(oldest));
        boolean live = continuous(now);
        long joint = live ? jointConfirmation(sh, sz) : 0;
        String state = "watch", verdict;
        if (!live) verdict = "仅供回看，连续竞价时再确认。";
        else if (sh.fastFall && sz.fastFall) {
            state = "risk"; verdict = "沪深同步急跌，近10分钟内从高点回落至少0.8%，近5分钟仍下行。";
        } else if (joint > 0 && breadth && broad.optInt("f104") >= 0.35 * total(broad)) {
            out.put("marketConfirmedAtMs", joint);
            state = "rebound"; verdict = "沪深均先回落至少0.8%，低点后连续两个5分钟区间走高，距低点分别回升 "
                    + signed(sh.recovery) + "%、" + signed(sz.recovery) + "%。沪深分时首次共同确认于 "
                    + PhoneMarket.iso(joint).substring(11,16) + "，上涨家数按当前快照复核。";
        } else if (sh.day <= -2 && sz.day <= -2) {
            state = "risk"; verdict = "沪深较昨收均跌逾或达到2%，持续回升尚待确认。";
        } else if (sh.weakening && sz.weakening && breadth && broad.optInt("f105") >= 0.65 * total(broad)) {
            state = "risk"; verdict = "沪深较昨收均跌至少0.6%，连续两个5分钟区间走弱，国证A指至少65%成分下跌。";
        } else if (!breadth) {
            state = "unavailable"; verdict = "市场广度未核实，本轮观察条件不足。";
        } else verdict = "沪深尚未共同满足急跌或企稳后持续反弹条件。";
        return out.put("state", state).put("live", live && !"unavailable".equals(state))
                .put("validUntilMs", (breadth ? Math.min(oldest, time(broad)) : oldest) + FRESH_MS)
                .put("market", summary + verdict).put("alertable", live && ("rebound".equals(state) || "risk".equals(state)));
    }

    private static boolean validName(String name) {
        return !name.isEmpty() && !name.equals("-") && !name.equals("null") && name.length() <= 32
                && !name.matches(".*\\p{Cntrl}.*");
    }

    static double leaderDayCap(String code) {
        return code.startsWith("30") || code.startsWith("68") ? 7.0 : 5.5;
    }

    static double leaderFiveDayCap(String code) {
        return code.startsWith("30") || code.startsWith("68") ? 22.0 : 18.0;
    }

    private static JSONArray boardQuotes(JSONObject roster, ExecutorService pool, long deadline) throws InterruptedIOException {
        JSONArray quotes = new JSONArray();
        if (roster == null) return quotes;
        List<String> urls = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (java.util.Iterator<String> it = roster.keys(); it.hasNext();) {
            String code = it.next();
            if (!code.matches("BK[0-9]{4,6}")) continue;
            ids.add("90." + code);
            if (ids.size() == 50) {
                urls.add(BOARD_QUOTES + android.text.TextUtils.join(",", ids) + FIELDS);
                ids.clear();
            }
        }
        if (!ids.isEmpty()) urls.add(BOARD_QUOTES + android.text.TextUtils.join(",", ids) + FIELDS);
        for (JSONObject answer : fetch(pool, deadline, urls.toArray(new String[0]))) {
            JSONArray batch = rows(answer);
            for (int i = 0; batch != null && i < batch.length(); i++) {
                JSONObject row = batch.optJSONObject(i);
                if (row != null && roster.has(row.optString("f12"))) quotes.put(row);
            }
        }
        return quotes;
    }

    static List<JSONObject> sectors(JSONArray list, JSONObject roster, JSONObject broad, long now) throws JSONException {
        List<JSONObject> result = new ArrayList<>();
        if (!continuous(now) || roster == null || list == null || broad == null || !percent(broad.optDouble("f3"))
                || !percent(broad.optDouble("f109"))) return result;
        Set<String> seen = new HashSet<>();
        Map<String, Double> amounts = new HashMap<>();
        Set<String> conflictingAmounts = new HashSet<>();
        long broadAt = time(broad), minute = broadAt / 60_000;
        boolean currentIndex = "399317".equals(broad.optString("f12")) && broad.optInt("f13", -1) == 0
                && PhoneMarket.comparableSnapshot(broadAt, now, FRESH_MS);
        for (int i = 0; i < list.length(); i++) {
            JSONObject row = list.optJSONObject(i);
            if (row == null) continue;
            String code = row.optString("f12"), name = row.optString("f14").trim();
            JSONObject industry = roster.optJSONObject(code);
            if (industry == null || !name.equals(industry.optString("name")) || row.optInt("f13", -1) != 90
                    || !code.matches("BK[0-9]{4,6}") || !validName(name)
                    || !snapshotMatches(row, broadAt, now)) continue;
            // The denominator includes all identified industries, also those too small or weak for selection.
            double amount = row.optDouble("f6");
            if (currentIndex && time(row) / 60_000 == minute && amount >= 0 && amount < 1e14) {
                Double prior = amounts.put(code, amount);
                if (prior != null && prior.doubleValue() != amount) conflictingAmounts.add(code);
            }
            if (total(row) < 10 || !seen.add(code)) continue;
            double day = row.optDouble("f3"), five = row.optDouble("f109");
            double rsDay = ScreenerStrength.relativeChange(day, broad.optDouble("f3"));
            double rsFive = ScreenerStrength.relativeChange(five, broad.optDouble("f109"));
            double breadth = 100.0 * row.optInt("f104") / total(row);
            if (!percent(day) || !percent(five) || !(rsDay >= 0.3
                    && row.optDouble("f6") >= 100_000_000)) continue;
            String why = String.format(Locale.ROOT, "相对国证A指的比价当日 %+.2f%%、近5日 %+.2f%%，%d/%d 只上涨。",
                    rsDay, rsFive, row.optInt("f104"), total(row));
            result.add(new JSONObject().put("code", code).put("name", name).put("reason", why).put("changePct", day)
                    .put("fiveDayPct", five).put("relativeDayPct", rsDay).put("relativeFiveDayPct", rsFive)
                    .put("benchmarkName", "国证A指").put("breadthPct", breadth)
                    .put("asOf", PhoneMarket.iso(time(row))).put("timeMs", time(row))
                    .put("sourceUrl", "https://quote.eastmoney.com/bk/90." + code + ".html"));
        }
        Collections.sort(result, MarketRadar::compareStrength);
        List<JSONObject> shortlisted = result.subList(0, Math.min(8, result.size()));
        for (String code : conflictingAmounts) amounts.remove(code);
        if (amounts.size() >= 10 && amounts.size() * 10 >= roster.length() * 9) {
            double totalAmount = 0;
            for (double amount : amounts.values()) totalAmount += amount;
            for (JSONObject sector : shortlisted) {
                Double amount = amounts.get(sector.getString("code"));
                if (amount == null || totalAmount <= 0 || sector.getLong("timeMs") / 60_000 != minute) continue;
                int rank = 1;
                for (double other : amounts.values()) if (other > amount) rank++;
                double share = 100 * amount / totalAmount;
                sector.put("observedAmountShare", new JSONObject().put("amountYuan", amount).put("totalAmountYuan", totalAmount)
                        .put("sharePct", share).put("rank", rank).put("verifiedIndustries", amounts.size())
                        .put("rosterIndustries", roster.length()).put("asOfMinuteMs", minute * 60_000));
                String detail = String.format(Locale.ROOT, "截至%s，当日累计成交额在已核验三级行业成交额中的占比为%.2f%%，"
                                + "成交额排名第%d/%d（名册%d个行业）。", PhoneMarket.iso(broadAt).substring(11,16),
                        share, rank, amounts.size(), roster.length());
                sector.put("reason", sector.getString("reason") + detail);
            }
        }
        return shortlisted;
    }

    private static int compareStrength(JSONObject a, JSONObject b) {
        int strength = Double.compare(b.optDouble("relativeDayPct"), a.optDouble("relativeDayPct"));
        if (strength != 0) return strength;
        int breadth = Double.compare(b.optDouble("breadthPct"), a.optDouble("breadthPct"));
        return breadth != 0 ? breadth : a.optString("code").compareTo(b.optString("code"));
    }

    private static double stableFraction(JSONObject sector) {
        JSONObject proof = sector.optJSONObject("participation");
        return proof == null ? 0 : Math.min(proof.optInt("stable"), proof.optInt("earlyStable")) / proof.optDouble("target");
    }

    private static final class IndustrySample {
        final JSONObject sector;
        final List<JSONObject> shortlist = new ArrayList<>();
        int covered;
        IndustrySample(JSONObject sector) { this.sector = sector; }
    }

    private static JSONObject eligibleMember(JSONObject row, JSONObject group) throws JSONException {
        String code = row.optString("f12"), name = row.optString("f14").trim();
        if (!validName(name) || name.toUpperCase(Locale.ROOT).matches("^(S?\\*?ST|N|C|退市).*") || name.endsWith("退")) return null;
        String symbol;
        try { symbol = PhoneMarket.symbol(code); } catch (java.io.IOException invalid) { return null; }
        if (row.optInt("f13", -1) != (symbol.startsWith("sh") ? 1 : 0)) return null;
        double last = row.optDouble("f2"), high = row.optDouble("f15"), low = row.optDouble("f16"),
                open = row.optDouble("f17"), previous = row.optDouble("f18"), amount = row.optDouble("f6");
        double day = row.optDouble("f3"), five = row.optDouble("f109");
        double rsDay = ScreenerStrength.relativeChange(day, group.getDouble("changePct"));
        double rsFive = ScreenerStrength.relativeChange(five, group.getDouble("fiveDayPct"));
        double maxDay = leaderDayCap(code);
        double maxFive = leaderFiveDayCap(code);
        if (!(positive(previous) && positive(low) && positive(high) && high > low && open >= low && last >= open
                && last <= high && day > 0 && day <= maxDay && five <= maxFive && amount >= 50_000_000 && amount < Double.MAX_VALUE
                && Math.abs(pct(last, previous) - day) <= 0.08 && rsDay > 0 && rsFive > 0)) return null;
        String sector = group.getString("name");
        return new JSONObject().put("code", code).put("name", name).put("sector", sector).put("sectorCode", group.getString("code")).put("benchmarkName", sector)
                .put("entryPrice", last).put("previousClose", previous)
                .put("relativeDayPct", rsDay).put("relativeFiveDayPct", rsFive).put("changePct", day).put("fiveDayPct", five)
                .put("amplitudePct", (high - low) / previous * 100).put("amountYuan", amount)
                .put("asOf", PhoneMarket.iso(time(row))).put("sourceUrl", "https://quote.eastmoney.com/" + symbol + ".html");
    }

    private static List<IndustrySample> sampleIndustries(List<JSONObject> confirmed, Map<String, JSONObject> members,
                                                         JSONObject market, long now) throws JSONException {
        List<IndustrySample> samples = new ArrayList<>();
        for (JSONObject group : confirmed) {
            if (!ReboundCandidates.sector(market, group) || now >= group.optLong("validUntilMs")
                    || !PhoneMarket.comparableSnapshot(group.optLong("timeMs"), now, FRESH_MS)) continue;
            IndustrySample sample = new IndustrySample(group);
            samples.add(sample);
            JSONArray list = rows(members.get(group.getString("code")));
            ReboundLeaders.Ranking ranking = ReboundLeaders.rank(list, group, now);
            sample.covered = ranking.count;
            for (int i = 0; list != null && i < Math.min(MEMBERS_PER_SECTOR, list.length()); i++) {
                JSONObject row = list.optJSONObject(i);
                if (!snapshotMatches(row, group.getLong("timeMs"), now)) continue;
                JSONObject evidence = ranking.forCode(row.optString("f12"));
                if (evidence == null) continue;
                JSONObject stock = eligibleMember(row, group);
                if (stock != null) sample.shortlist.add(stock.put("leaderEvidence", evidence));
            }
            Collections.sort(sample.shortlist, ReboundLeaders::compare);
        }
        return samples;
    }

    static void addCandidates(JSONObject out, List<JSONObject> confirmed, Map<String, JSONObject> members,
                              Map<String, JSONObject> minutes, Map<String, JSONObject> histories,
                              int scanned, int shortlisted, long now, long deadline) throws JSONException {
        if (out.optInt("reboundRuleVersion") != 4 || !"rebound".equals(out.optString("state")) || !out.optBoolean("live")
                || !out.optBoolean("alertable") || now >= out.optLong("validUntilMs")) return;
        JSONArray stocks = out.getJSONArray("stocks"), groups = out.getJSONArray("sectors");
        Set<String> seen = new HashSet<>();
        Set<String> passed = new HashSet<>();
        int covered = 0, checked = 0, measured = 0, payoffMeasured = 0, activityPass = 0, activityBlock = 0;
        long expires = out.getLong("validUntilMs");
        for (IndustrySample sample : sampleIndustries(confirmed, members, out, now)) {
            groups.put(sample.sector);
            covered += sample.covered;
            checked += sample.shortlist.size();
            expires = Math.min(expires, Math.min(sample.sector.getLong("timeMs") + FRESH_MS, sample.sector.getLong("validUntilMs")));
            List<JSONObject> qualified = new ArrayList<>();
            for (JSONObject stock : sample.shortlist) {
                if (System.nanoTime() >= deadline) break;
                String code = stock.getString("code");
                String symbol;
                try { symbol = PhoneMarket.symbol(code); } catch (java.io.IOException invalid) { continue; }
                long quoteMs = TradeTiming.timestamp(stock.getString("asOf"));
                JSONObject proof = histories.get(code), activity = proof == null ? null : proof.optJSONObject("activity");
                if (activity == null || !code.equals(activity.optString("code"))
                        || !PhoneMarket.lastCompletedDay(now).equals(activity.optString("asOf"))) continue;
                if ("block".equals(activity.optString("state"))) activityBlock++;
                if (!"pass".equals(activity.optString("state"))) continue;
                activityPass++;
                JSONObject volume = ScreenerVolume.measure(minutes.get(code), symbol, quoteMs, now);
                JSONObject payoff = proof.optJSONObject("payoff");
                if (payoff == null) payoff = ScreenerPayoff.measure(proof.optJSONObject("daily"), symbol,
                        stock.getDouble("entryPrice"), stock.getDouble("previousClose"), quoteMs, now);
                if (payoff.optBoolean("available")) payoffMeasured++;
                if (volume == null || now >= volume.optLong("validUntilMs")) continue;
                measured++;
                double ratio = volume.getDouble("ratio");
                if (ratio < 1 || !payoff.optBoolean("qualified")) continue;
                int days = volume.getInt("days");
                JSONObject leadership = stock.getJSONObject("leaderEvidence");
                JSONObject repair = ReboundRecovery.stock(sample.sector, stock, proof.optJSONObject("history"), proof.optJSONObject("daily"), now);
                String reason = ReboundLeaders.describe(leadership) + String.format(Locale.ROOT, "相对行业当日 %+.2f%%、近5日 %+.2f%%。",
                        stock.getDouble("relativeDayPct"), stock.getDouble("relativeFiveDayPct"));
                reason += ActivityScreen.priorAmountSummary(activity);
                long stockExpiry = Math.min(leadership.getLong("validUntilMs"), Math.min(sample.sector.getLong("validUntilMs"),
                        Math.min(quoteMs + FRESH_MS, volume.getLong("validUntilMs"))));
                if (repair.optBoolean("available")) stockExpiry = Math.min(stockExpiry,
                        Math.min(repair.getLong("asOfMs"),repair.getLong("referenceAsOfMs")) + FRESH_MS);
                if (now >= stockExpiry) continue;
                passed.add(code);
                stock.put("leaderQualified", true).put("reason", reason).put("recovery",repair).put("payoff", payoff)
                        .put("activityScreen", activity).put("volumeRatio", ratio).put("volumeReferenceDays", days)
                        .put("volumeBarEnd", volume.getString("barEnd")).put("volumeSource", volume.getString("source"))
                        .put("validUntilMs", stockExpiry);
                qualified.add(stock.put("liquiditySummary",ReboundLeaders.describeParticipation(stock)));
            }
            Collections.sort(qualified, (a,b) -> {
                int repair = ReboundRecovery.compare(a.optJSONObject("recovery"),b.optJSONObject("recovery"));
                return repair != 0 ? repair : ReboundLeaders.compare(a,b);
            });
            int chosen = 0;
            for (JSONObject stock : qualified) {
                if (!seen.add(stock.getString("code"))) continue;
                stocks.put(stock);
                expires = Math.min(expires, stock.getLong("validUntilMs"));
                if (++chosen == 2) break;
            }
        }
        String coverage = "本轮收到 " + scanned + " 个三级行业报价，对其中 " + shortlisted + " 个较强行业核验回撤和企稳先后。再从中取最多3个复核成分股普遍企稳和成交分布。"
                + "有 " + groups.length() + " 个进入本轮名单（最多2个）。各行业看成交额前20只，"
                + "本次有 " + covered + " 笔有效报价。个股当日和近5日均须跑赢行业，两个涨幅和成交额都在样本前三分之一。"
                + "当日涨幅上限主板5.5%/双创7.0%、5日涨幅上限主板18%/双创22%、成交额至少5000万元。"
                + "对全部 " + checked + " 只预筛股票核对已收盘的单日涨幅，近6个月超过8%或近2个月超过5%即达标。"
                + activityPass + " 只达标、" + activityBlock + " 只排除、" + (checked - activityPass - activityBlock) + " 只待核实。"
                + "达标样本中 " + measured + " 只取得有效量比，" + payoffMeasured + " 只可估算情景盈亏比。"
                + "最近完整5分钟量至少为此前3至4个交易日同刻均量的1倍，上行空间至少为下行空间的2倍，按现价测算并忽略交易费用。"
                + "共 " + passed.size() + " 只同时满足条件。行业和个股均先看同一轮回撤后的修复，再结合领涨名次、换手与量能选出每行业前2只。";
        out.put("validUntilMs", expires).put("coverage", out.getString("coverage") + coverage);
        if (scanned == 0) out.put("candidateStatus", "本轮未取得行业报价，无法核实哪个板块率先企稳。");
        else if (shortlisted == 0) out.put("candidateStatus", "本轮已有报价的行业中，没有满足相对强度和成交额初筛条件的板块。");
        else if (groups.length() == 0) out.put("candidateStatus", "本轮尚未同时核实板块的前期回落、领先企稳和多数成分股的成交支持。");
    }
}
