package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Same constituents and two independent ten-minute windows, before joint index confirmation and now. */
final class BoardParticipation {
    private static final int LIMIT = 24;
    private static final long MINUTE = 60_000L;
    private static final Pattern HHMM = Pattern.compile("(?:[01][0-9]|2[0-3])[0-5][0-9]");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final String F10 =
            "https://datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_F10_CORETHEME_BOARDTYPE"
            + "&columns=SECUCODE,SECURITY_CODE,SECURITY_NAME_ABBR,NEW_BOARD_CODE,BOARD_NAME,BOARD_TYPE,BOARD_LEVEL"
            + "&sortColumns=SECURITY_CODE&sortTypes=1&pageSize=300&pageNumber=1&filter=";
    private static final Map<String, List<String>> rosters = new LinkedHashMap<String, List<String>>(48, .75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<String>> e) {
            return size() > 48;
        }
    };
    private BoardParticipation() {}

    static List<JSONObject> select(List<JSONObject> boards, JSONObject monthly, long marketAsOfMs, long now, long deadline,
            ExecutorService pool) throws JSONException, InterruptedIOException {
        List<JSONObject> result = new ArrayList<>();
        JSONObject stocks = monthly == null ? null : monthly.optJSONObject("stocks");
        if (boards.isEmpty() || stocks == null || !PhoneMarket.comparableSnapshot(marketAsOfMs, now, 3 * MINUTE))
            return result;
        String day = PhoneMarket.iso(marketAsOfMs).substring(0, 10);
        List<Callable<JSONObject>> lookups = new ArrayList<>();
        for (JSONObject board : boards)
            lookups.add(() -> {
                String code = board.getString("code"), name = board.getString("name"), key = day + "/" + code + "/" + name;
                List<String> members;
                synchronized (rosters) {
                    members = rosters.get(key);
                }
                if (members == null && code.matches("BK[0-9]{4,6}")) {
                    String filter = "(NEW_BOARD_CODE=\"" + code + "\")(BOARD_TYPE=\"行业\")(BOARD_LEVEL=\"3\")";
                    members = currentMembers(
                            SectorMembers.read(F10 + URLEncoder.encode(filter, "UTF-8"), deadline), code, name);
                    if (!members.isEmpty()) synchronized (rosters) {
                            rosters.put(key, members);
                        }
                }
                return new JSONObject().put("members", new JSONArray(members == null ? Collections.emptyList() : members));
            });
        JSONObject[] replies = MarketRadar.fetchTasks(pool, deadline, lookups);
        List<Sample> samples = new ArrayList<>();
        for (int i = 0; i < boards.size(); i++) {
            JSONArray members = replies[i].optJSONArray("members");
            long early = boards.get(i).optLong("marketConfirmedAtMs") - MINUTE;
            if (members == null || members.length() < 10 || !aligned(early, marketAsOfMs)) continue;
            samples.add(new Sample(boards.get(i), members, stocks));
        }
        List<Callable<JSONObject>> tasks = new ArrayList<>();
        List<String> requested = new ArrayList<>();
        // Interleave industries so slow responses for one industry do not consume every worker.
        for (int i = 0; i < LIMIT; i++)
            for (Sample sample : samples) {
                if (i >= sample.chosen.size()) continue;
                String code = sample.chosen.get(i);
                if (code.isEmpty()) continue;
                requested.add(code);
                tasks.add(() -> SectorMembers.read(minuteUrl(code), deadline));
            }
        JSONObject[] minutes = MarketRadar.fetchTasks(pool, deadline, tasks);
        Map<String, JSONObject> byCode = new HashMap<>();
        for (int i = 0; i < minutes.length; i++)
            byCode.put(requested.get(i), minutes[i]);
        for (Sample sample : samples) {
            long evaluated = System.currentTimeMillis();
            if (!PhoneMarket.comparableSnapshot(marketAsOfMs, evaluated, 3 * MINUTE)) break;
            JSONObject proof = measure(sample, byCode, marketAsOfMs, evaluated);
            if (!qualified(proof)) continue;
            JSONObject sector = new JSONObject(sample.board.toString());
            sector.put("participation", proof)
                    .put("validUntilMs", Math.min(sector.getLong("validUntilMs"), proof.getLong("validUntilMs")))
                    .put("reason", sector.optString("reason") + proof.getString("summary"));
            result.add(sector);
        }
        return result;
    }

    static String minuteUrl(String code) throws IOException {
        String symbol = PhoneMarket.symbol(code);
        if (symbol.startsWith("bj"))
            return "https://push2his.eastmoney.com/api/qt/stock/trends2/get?secid=0." + code
                    + "&ndays=1&fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13&fields2=f51,f52,f53,f54,f55,f56,f57,f58";
        return "https://web.ifzq.gtimg.cn/appstock/app/minute/query?code=" + symbol;
    }

    static List<String> currentMembers(JSONObject reply, String code, String name) throws JSONException {
        JSONObject r = reply == null ? null : reply.optJSONObject("result");
        JSONArray rows = r == null ? null : r.optJSONArray("data");
        if (rows == null || !reply.optBoolean("success") || r.optInt("pages") != 1 || rows.length() != r.optInt("count")
                || rows.length() > 300)
            return Collections.emptyList();
        TreeSet<String> result = new TreeSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !code.equals(row.optString("NEW_BOARD_CODE")) || !name.equals(row.optString("BOARD_NAME"))
                    || !"行业".equals(row.optString("BOARD_TYPE")) || row.optInt("BOARD_LEVEL") != 3)
                return Collections.emptyList();
            String id = row.optString("SECUCODE");
            // F10 also lists B shares inside some A-share industries. They do not belong in the A-share denominator.
            if (id.matches("(20[0-9]{4}\\.SZ|900[0-9]{3}\\.SH)") && id.startsWith(row.optString("SECURITY_CODE") + "."))
                continue;
            JSONObject member = MonthlyLinkageDownload.validMember(row);
            if (member == null || !code.equals(member.optString("sector")) || !name.equals(member.optString("sectorName"))
                    || !result.add(member.getString("code")))
                return Collections.emptyList();
        }
        return new ArrayList<>(result);
    }

    static final class Sample {
        final JSONObject board;
        final int total;
        final List<String> chosen = new ArrayList<>();
        Sample(JSONObject board, JSONArray sorted, JSONObject monthlyStocks) {
            this.board = board;
            total = sorted.length();
            int n = Math.min(LIMIT, total);
            for (int i = 0; i < n; i++) {
                int index = (2 * i + 1) * total / (2 * n);
                String code = sorted.optString(index);
                JSONObject old = monthlyStocks.optJSONObject(code);
                chosen.add(old != null && board.optString("code").equals(old.optString("sector")) ? code : "");
            }
        }
    }

    private static boolean aligned(long early, long end) {
        if (early <= 0 || end <= early || early % MINUTE != 0 || end % MINUTE != 0
                || !PhoneMarket.comparableSnapshot(end, end, MINUTE))
            return false;
        String earlyDay = PhoneMarket.iso(early).substring(0, 10);
        if (!PhoneMarket.iso(end).startsWith(earlyDay)) return false;
        long midnight = TrendContext.parse(earlyDay, "yyyy-MM-dd");
        int a = (int) ((early - midnight) / MINUTE), b = (int) ((end - midnight) / MINUTE);
        return a >= 580 && b < 690 || a >= 790 && b < 897;
    }

    static JSONObject measure(Sample sample, Map<String, JSONObject> replies, long end, long now) throws JSONException {
        long early = sample.board.optLong("marketConfirmedAtMs") - MINUTE;
        if (sample.total < 10 || !aligned(early, end) || now < end) return null;
        String day = PhoneMarket.iso(end).substring(0, 10);
        long midnight = TrendContext.parse(day, "yyyy-MM-dd");
        int a = (int) ((early - midnight) / MINUTE), b = (int) ((end - midnight) / MINUTE);
        int verified = 0;
        int[] quartiles = new int[4];
        Stats then = new Stats(), current = new Stats();
        for (int i = 0; i < sample.chosen.size(); i++) {
            String code = sample.chosen.get(i);
            JSONObject reply = replies.get(code);
            if (reply == null) continue;
            Tape tape;
            try {
                tape = readTape(reply, PhoneMarket.symbol(code), day, a, b, end, now);
            } catch (IOException invalid) {
                continue;
            }
            if (tape == null) continue;
            Leg first = tape.leg(a), last = tape.leg(b);
            if (first == null || last == null) continue;
            verified++;
            quartiles[4 * i / sample.chosen.size()]++;
            then.add(first);
            current.add(last);
        }
        JSONArray coverage = new JSONArray();
        for (int count : quartiles)
            coverage.put(count);
        JSONObject evidence = new JSONObject()
                                      .put("sectorCode", sample.board.getString("code"))
                                      .put("universe", sample.total)
                                      .put("target", sample.chosen.size())
                                      .put("sampled", sample.total > LIMIT)
                                      .put("verified", verified)
                                      .put("verifiedQuartiles", coverage)
                                      .put("confirmationAsOfMs", early)
                                      .put("asOfMs", end)
                                      .put("validUntilMs", end + 3 * MINUTE);
        then.put(evidence, "early");
        current.put(evidence, "");
        if (qualified(evidence))
            evidence.put("summary",
                    String.format(Locale.ROOT,
                            "%s%d/%d只双窗有成交，沪深确认前、当前分别%d/%d只和%d/"
                            + "%d只守稳，稳定股占各窗成交额%.1f%%、%.1f%%。",
                            sample.total > LIMIT ? "代码分层抽样（行业" + sample.total + "只），" : "全行业核对，", verified,
                            sample.chosen.size(), then.stable, sample.chosen.size(), current.stable, sample.chosen.size(),
                            then.share(), current.share()));
        return evidence;
    }

    private static final class Leg {
        final double amount;
        final boolean stable;
        Leg(double amount, boolean stable) {
            this.amount = amount;
            this.stable = stable;
        }
    }

    private static final class Tape {
        final double[] price = new double[901], amount = new double[901];
        final boolean cumulative;
        Tape(boolean cumulative) {
            this.cumulative = cumulative;
        }
        Leg leg(int end) {
            int base = end - 10, mid = end - 5;
            double total = 0, lastCash = 0, low1 = Double.POSITIVE_INFINITY, low2 = Double.POSITIVE_INFINITY;
            int trades1 = 0, trades2 = 0;
            for (int m = base; m <= end; m++) {
                if (!(price[m] > 0)) return null;
                if (m == base) continue;
                double cash = cumulative ? amount[m] - amount[m - 1] : amount[m];
                if (!(cash >= 0 && cash < 1e12)) return null;
                total += cash;
                if (m == end) lastCash = cash;
                if (m <= mid) {
                    if (cash > 0) trades1++;
                    low1 = Math.min(low1, price[m]);
                } else {
                    if (cash > 0) trades2++;
                    low2 = Math.min(low2, price[m]);
                }
            }
            if (trades1 < 2 || trades2 < 2) return null;
            // Relative to its own first five minutes; a last-minute spike alone cannot undo a weakening second leg.
            boolean stable = price[mid] >= price[base] * .999 && price[end] >= price[mid] && price[end] >= price[base]
                    && low2 >= low1 && price[end - 1] >= price[mid] && price[end - 1] >= price[base] * .999
                    && lastCash <= .5 * total;
            return new Leg(total, stable);
        }
    }

    private static Tape readTape(JSONObject reply, String symbol, String date, int a, int b, long asOf, long now) {
        boolean tencent = !symbol.startsWith("bj");
        JSONObject data = reply.optJSONObject("data");
        JSONArray rows;
        if (data == null) return null;
        if (tencent) {
            JSONObject series = data.optJSONObject(symbol), qt = series == null ? null : series.optJSONObject("qt");
            JSONObject ticks = series == null ? null : series.optJSONObject("data");
            JSONArray quote = qt == null ? null : qt.optJSONArray(symbol);
            if (reply.optInt("code", -1) != 0 || quote == null || !symbol.substring(2).equals(quote.optString(2))
                    || ticks == null || !date.replace("-", "").equals(ticks.optString("date")))
                return null;
            long quoteAt = TrendContext.parse(quote.optString(30), "yyyyMMddHHmmss");
            if (quoteAt < asOf || quoteAt > now || !PhoneMarket.iso(quoteAt).startsWith(date)) return null;
            rows = ticks.optJSONArray("data");
        } else {
            if (reply.optInt("rc", -1) != 0 || data.optInt("market", -1) != 0
                    || !symbol.substring(2).equals(data.optString("code")))
                return null;
            rows = data.optJSONArray("trends");
        }
        if (rows == null || rows.length() > 320) return null;
        Tape tape = new Tape(tencent);
        int previous = -1;
        for (int i = 0; i < rows.length(); i++) {
            String[] f = tencent ? SPACE.split(rows.optString(i).trim()) : rows.optString(i).split(",", -1);
            if (f.length < (tencent ? 3 : 8)) return null;
            if (!tencent && (f[0].length() != 16 || !f[0].startsWith(date + " ") || f[0].charAt(13) != ':')) return null;
            String clock = tencent ? f[0] : f[0].substring(11, 13) + f[0].substring(14);
            if (!HHMM.matcher(clock).matches()) return null;
            int slot = Integer.parseInt(clock.substring(0, 2)) * 60 + Integer.parseInt(clock.substring(2));
            if (slot <= previous) return null;
            previous = slot;
            // Treat Eastmoney bars as published one minute after the label; use conservative actual availability.
            int m = tencent ? slot : slot + 1;
            if (!(m >= a - 10 && m <= a || m >= b - 10 && m <= b)) continue;
            if (tencent && f.length < 4) return null; // Tencent Beijing's three-field series lacks yuan turnover.
            double price = HistoryLedger.number(f[tencent ? 1 : 2]), cash = HistoryLedger.number(f[tencent ? 3 : 6]);
            if (!(price > 0 && price < 1e7 && cash >= 0 && cash < 1e14)) return null;
            tape.price[m] = price;
            tape.amount[m] = cash;
        }
        return tape;
    }

    private static final class Stats {
        int stable;
        double total, cash, largest;
        boolean largestStable;
        void add(Leg leg) {
            total += leg.amount;
            if (leg.stable) {
                stable++;
                cash += leg.amount;
            }
            if (leg.amount > largest || leg.amount == largest && leg.stable) {
                largest = leg.amount;
                largestStable = leg.stable;
            }
        }
        double share() {
            return total > 0 ? 100 * cash / total : 0;
        }
        void put(JSONObject out, String phase) throws JSONException {
            double exCash = cash - (largestStable ? largest : 0), remaining = total - largest;
            out.put(key(phase, "stable"), stable)
                    .put(key(phase, "stableAmountYuan"), cash)
                    .put(key(phase, "totalAmountYuan"), total)
                    .put(key(phase, "largestAmountYuan"), largest)
                    .put(key(phase, "largestStable"), largestStable)
                    .put(key(phase, "exLargestStable"), stable - (largestStable ? 1 : 0))
                    .put(key(phase, "supportAmountPct"), share())
                    .put(key(phase, "exLargestAmountPct"), remaining > 0 ? 100 * exCash / remaining : 0);
        }
    }

    private static String key(String p, String name) {
        return p.isEmpty() ? name : p + Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    static boolean qualified(JSONObject e) {
        if (e == null || !e.optString("sectorCode").matches("BK[0-9]{4,6}")) return false;
        int total = e.optInt("universe"), target = e.optInt("target"), verified = e.optInt("verified");
        boolean sampled = total > LIMIT;
        if (total < 10 || total > 300 || target != Math.min(total, LIMIT) || verified > target
                || !(e.opt("sampled") instanceof Boolean) || e.optBoolean("sampled") != sampled
                || (sampled ? verified < 20 : 3 * verified < 2 * target)
                || !aligned(e.optLong("confirmationAsOfMs"), e.optLong("asOfMs"))
                || e.optLong("validUntilMs") != e.optLong("asOfMs") + 3 * MINUTE)
            return false;
        JSONArray q = e.optJSONArray("verifiedQuartiles");
        if (q == null || q.length() != 4) return false;
        int sum = 0;
        for (int i = 0; i < 4; i++) {
            int n = q.optInt(i, -1);
            if (n < 0 || n > (target + 3) / 4 || sampled && n == 0) return false;
            sum += n;
        }
        return sum == verified && supported(e, "early", target, verified) && supported(e, "", target, verified);
    }

    private static boolean supported(JSONObject e, String phase, int target, int verified) {
        int stable = e.optInt(key(phase, "stable"), -1);
        if (!(e.opt(key(phase, "largestStable")) instanceof Boolean)) return false;
        boolean biggest = e.optBoolean(key(phase, "largestStable"));
        double total = e.optDouble(key(phase, "totalAmountYuan")), cash = e.optDouble(key(phase, "stableAmountYuan"));
        double largest = e.optDouble(key(phase, "largestAmountYuan")), ex = cash - (biggest ? largest : 0);
        int count = stable - (biggest ? 1 : 0);
        double share = e.optDouble(key(phase, "supportAmountPct")), exShare = e.optDouble(key(phase, "exLargestAmountPct"));
        return stable <= verified && stable * 5 >= target * 3 && count * 2 > verified - 1
                && count == e.optInt(key(phase, "exLargestStable"), -1) && total > 0 && total < 1e15 && largest > 0
                && largest < total && cash <= total && cash * 2 > total && ex * 2 > total - largest
                && ex <= total - largest + .01 && share > 50 && exShare > 50 && Math.abs(share - 100 * cash / total) < 1e-7
                && Math.abs(exShare - 100 * ex / (total - largest)) < 1e-7;
    }
}
