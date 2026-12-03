package cn.jiaoyijiancha.app;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Same estimator for bundled data and the monthly on-device refresh. Returns are in percent. */
final class MonthlyLinkageMath {
    static final int METRIC_VERSION = 3;
    static final int MIN_MARKET_DOWN = 12;
    private static final int WINDOW = 60, MIN_DAYS = 48, MIN_HALF = 22;
    private static final double STRONG = 0.45, HALF_STRONG = 0.20;
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern PERCENT = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?%");
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    private MonthlyLinkageMath() {}

    private static boolean finite(double x) { return !Double.isNaN(x) && !Double.isInfinite(x); }

    static JSONObject parseSohu(JSONArray response, String sourceCode, String cutoff) throws JSONException {
        JSONObject match = null;
        for (int i = 0; response != null && i < response.length(); i++) {
            JSONObject row = response.optJSONObject(i);
            if (row == null || !sourceCode.equals(row.optString("code"))) continue;
            if (match != null) return new JSONObject();
            match = row;
        }
        return parseSohuRow(match, sourceCode, cutoff);
    }

    static JSONObject parseSohuRow(JSONObject source, String sourceCode, String cutoff) throws JSONException {
        JSONObject out = new JSONObject();
        if (source == null || !sourceCode.equals(source.optString("code")) || source.optInt("status", -1) != 0) return out;
        JSONArray rows = source.optJSONArray("hq");
        if (rows == null || rows.length() > 220) return out;
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.optJSONArray(i);
            if (row == null || row.length() < 8) continue;
            String date = row.optString(0);
            if (!DATE.matcher(date).matches() || date.compareTo(cutoff) > 0) continue;
            if (!seen.add(date)) { out.remove(date); continue; }
            double open = row.optDouble(1), close = row.optDouble(2), change = row.optDouble(3);
            double low = row.optDouble(5), high = row.optDouble(6), volume = row.optDouble(7);
            String pct = row.optString(4);
            if (!(volume > 0 && finite(volume) && low > 0 && low <= Math.min(close, open)
                    && high >= Math.max(close, open) && finite(high) && close - change > 0)
                    || !PERCENT.matcher(pct).matches()) continue;
            double printed = Double.parseDouble(pct.substring(0, pct.length() - 1));
            if (Math.abs(change * 100 / (close - change) - printed) <= 0.0051 && finite(printed)) out.put(date, printed);
        }
        return out;
    }

    private static Calendar calendar(String date) throws JSONException {
        if (!DATE.matcher(date).matches()) throw new JSONException("行情日期格式错误");
        Calendar c = new GregorianCalendar(UTC);
        c.clear();
        c.setLenient(false);
        c.set(Integer.parseInt(date.substring(0, 4)), Integer.parseInt(date.substring(5, 7)) - 1,
                Integer.parseInt(date.substring(8, 10)));
        try { c.getTimeInMillis(); }
        catch (IllegalArgumentException invalid) { throw new JSONException("行情日期无效"); }
        return c;
    }

    private static boolean weekday(Calendar date) {
        int day = date.get(Calendar.DAY_OF_WEEK);
        return day != Calendar.SUNDAY && day != Calendar.SATURDAY;
    }

    static boolean publishedCalendarYear(String cutoff) {
        return cutoff.startsWith("2025-") || cutoff.startsWith("2026-");
    }

    private static String dayString(Calendar c) {
        return String.format(Locale.US, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    static boolean monthEndConfirmed(String cutoff, String observed, JSONObject exchangeDays) throws JSONException {
        Calendar day = calendar(cutoff);
        if (observed == null || !DATE.matcher(observed).matches() || !observed.substring(0, 7).equals(cutoff.substring(0, 7))
                || observed.compareTo(cutoff) > 0 || !weekday(calendar(observed))) return false;
        while (!weekday(day)) day.add(Calendar.DATE, -1);
        // Jan 2025 is the only month in the two published SSE schedules whose final weekday was closed.
        // https://www.sse.com.cn/disclosure/announcement/general/c/c_20241223_10767108.shtml
        // https://www.sse.com.cn/disclosure/announcement/general/c/c_20251222_10802507.shtml
        if (cutoff.startsWith("2025-01-")) return "2025-01-27".equals(observed);
        if (dayString(day).equals(observed)) return true;
        if (publishedCalendarYear(cutoff) || exchangeDays == null) return false;
        // On other years, verify the last observed day is open and every later weekday is explicitly closed.
        while (dayString(day).compareTo(observed) > 0) {
            if (weekday(day) && !"0".equals(exchangeDays.optString(dayString(day)))) return false;
            day.add(Calendar.DATE, -1);
        }
        return "1".equals(exchangeDays.optString(observed));
    }

    private static List<String> dates(JSONObject market, String cutoff, String month, String membership) throws JSONException {
        Calendar end = calendar(cutoff), observed = calendar(membership), first = calendar(month + "-01");
        if (!membership.startsWith(month + "-") || observed.before(first)) throw new JSONException("名册日期与月份不一致");
        first.add(Calendar.DATE, -1);
        if (!first.equals(end)) throw new JSONException("月度行情截止日错误");
        List<String> dates = new ArrayList<>();
        Iterator<String> iterator = market.keys();
        while (iterator.hasNext()) {
            String day = iterator.next();
            if (day.compareTo(cutoff) <= 0 && weekday(calendar(day)) && finite(market.optDouble(day))) dates.add(day);
        }
        Collections.sort(dates);
        if (dates.size() < WINDOW) throw new JSONException("沪深300有效交易日不足");
        dates = dates.subList(dates.size() - WINDOW, dates.size());
        long endTime = end.getTimeInMillis(), latest = calendar(dates.get(WINDOW - 1)).getTimeInMillis();
        if (endTime - latest > 12L * 86400000 || endTime - calendar(dates.get(0)).getTimeInMillis() > 110L * 86400000)
            throw new JSONException("沪深300行情陈旧或缺失过多");
        return dates;
    }

    private static double[] series(JSONObject rows, List<String> dates) {
        double[] values = new double[WINDOW];
        for (int i = 0; i < WINDOW; i++) values[i] = rows == null ? Double.NaN : rows.optDouble(dates.get(i));
        return values;
    }

    private static int count(double[] values) {
        int valid = 0;
        for (double v : values) if (finite(v)) valid++;
        return valid;
    }

    private static final class Moments {
        int n;
        double x, y, m, xx, yy, mm, xy, xm, ym;
        void add(double a, double b, double market) {
            n++;
            x += a; y += b; m += market;
            xx += a * a; yy += b * b; mm += market * market;
            xy += a * b; xm += a * market; ym += b * market;
        }
        double correlation() {
            double marketVar = mm - m*m/n;
            if (!(marketVar > 1e-10)) return Double.NaN;
            double am = xm - x*m/n, bm = ym - y*m/n;
            double aVar = xx - x*x/n - am*am/marketVar;
            double bVar = yy - y*y/n - bm*bm/marketVar;
            if (!(aVar > 1e-10 && bVar > 1e-10)) return Double.NaN;
            return Math.max(-1, Math.min(1, (xy - x*y/n - am*bm/marketVar) / Math.sqrt(aVar*bVar)));
        }
    }

    private static final class Relation {
        final double r, early, late;
        final int n, marketDownN, bothDownN;
        Relation(double r, double early, double late, int n, int marketDownN, int bothDownN) {
            this.r = r; this.early = early; this.late = late; this.n = n;
            this.marketDownN = marketDownN; this.bothDownN = bothDownN;
        }
        boolean stable() {
            double sign = Math.signum(r);
            return Math.abs(r) >= STRONG && sign*early >= HALF_STRONG && sign*late >= HALF_STRONG;
        }
        JSONObject json() throws JSONException {
            JSONObject row = new JSONObject().put("r", rounded(r)).put("n", n).put("early", rounded(early))
                    .put("late", rounded(late)).put("stable", stable()).put("marketDownN", marketDownN);
            if (marketDownN >= MIN_MARKET_DOWN) row.put("bothDownN", bothDownN);
            return row;
        }
    }

    private static double rounded(double v) { return Math.round(v*10000)/10000.0; }

    /** Condition on the sign of the reference and compound the matched daily returns in each group. */
    static JSONObject capture(double[] asset, double[] reference) throws JSONException {
        int matched = 0;
        int[] n = new int[2];
        double[] a = new double[2], b = new double[2];
        for (int i = 0; i < asset.length; i++) {
            double x = asset[i], y = reference[i];
            if (!finite(x) || !finite(y) || x <= -100 || y <= -100) continue;
            matched++;
            if (Math.abs(y) < 1e-9) continue;
            int side = y > 0 ? 0 : 1;
            n[side]++;
            a[side] += Math.log1p(x / 100);
            b[side] += Math.log1p(y / 100);
        }
        JSONObject out = new JSONObject().put("matched",matched).put("upN",n[0]).put("downN",n[1]);
        for (int side=0; side<2; side++) {
            if (matched < MIN_DAYS || n[side] < 10) continue;
            double ref = Math.expm1(b[side] / n[side]);
            if (Math.abs(ref) >= 0.001)
                out.put(side == 0 ? "upPct" : "downPct",rounded(100 * Math.expm1(a[side] / n[side]) / ref));
        }
        return out;
    }

    private static Relation correlate(double[] a, double[] b, double[] market) {
        Moments full = new Moments(), first = new Moments(), last = new Moments();
        int marketDownN = 0, bothDownN = 0;
        for (int i = 0; i < WINDOW; i++) {
            if (!finite(a[i]) || !finite(b[i])) continue;
            full.add(a[i], b[i], market[i]);
            (i < WINDOW/2 ? first : last).add(a[i], b[i], market[i]);
            if (market[i] < 0) {
                marketDownN++;
                // Equal-weight averages of quoted hundredths can leave a tiny residual on an exactly flat day.
                if (a[i] < -1e-9 && b[i] < -1e-9) bothDownN++;
            }
        }
        if (full.n < MIN_DAYS || first.n < MIN_HALF || last.n < MIN_HALF) return null;
        double r = full.correlation(), early = first.correlation(), late = last.correlation();
        return finite(r) && finite(early) && finite(late) ? new Relation(r, early, late, full.n, marketDownN, bothDownN) : null;
    }

    private static final class Neighbor {
        final String id;
        final Relation rel;
        Neighbor(String id, Relation rel) { this.id = id; this.rel = rel; }
    }

    private static final class Node {
        final String id, name;
        final double[] values;
        final List<Neighbor> positive = new ArrayList<>(2), negative = new ArrayList<>(2);
        Relation own;
        Node(String id, String name, double[] values) {
            this.id = id; this.name = name; this.values = values;
        }
        void consider(String other, Relation rel) {
            List<Neighbor> list = rel.r > 0 ? positive : negative;
            int at = 0;
            while (at < list.size()) {
                Neighbor previous = list.get(at);
                int order = Double.compare(Math.abs(rel.r), Math.abs(previous.rel.r));
                if (order > 0 || (order == 0 && other.compareTo(previous.id) < 0)) break;
                at++;
            }
            if (at < 2) {
                list.add(at, new Neighbor(other, rel));
                if (list.size() > 2) list.remove(2);
            }
        }
        JSONArray neighbors(List<Neighbor> list) throws JSONException {
            JSONArray array = new JSONArray();
            for (Neighbor link : list) array.put(link.rel.json().put("id", link.id));
            return array;
        }
        JSONObject json() throws JSONException {
            return new JSONObject().put("name", name).put("positive", neighbors(positive)).put("negative", neighbors(negative));
        }
    }

    private static final class Industry {
        final String id, name;
        final List<Node> stocks = new ArrayList<>();
        final double[] sums = new double[WINDOW];
        final int[] counts = new int[WINDOW];
        final double[] captureSums = new double[WINDOW];
        final int[] captureCounts = new int[WINDOW];
        int members;
        Node node;
        Industry(String id, String name) { this.id = id; this.name = name; }
        void add(Node stock) {
            stocks.add(stock);
            for (int i = 0; i < WINDOW; i++) {
                double v = stock.values[i];
                if (finite(v)) { counts[i]++; sums[i] += v; }
            }
        }
        double[] basket(Node exclude) {
            int total = members - (exclude == null ? 0 : 1);
            double[] result = new double[WINDOW];
            for (int i = 0; i < WINDOW; i++) {
                double own = exclude == null ? Double.NaN : exclude.values[i];
                int n = counts[i] - (finite(own) ? 1 : 0);
                result[i] = n >= 3 && 5*n >= 3*total ? (sums[i] - (finite(own) ? own : 0)) / n : Double.NaN;
            }
            return result;
        }
        double[] captureBasket(Node exclude) {
            double[] values = new double[WINDOW];
            int size = members - (exclude == null ? 0 : 1);
            for (int i=0; i<WINDOW; i++) {
                double own = exclude == null ? Double.NaN : exclude.values[i];
                int n = captureCounts[i] - (finite(own) ? 1 : 0);
                values[i] = n >= 6 && n * 3 >= size * 2
                        ? (captureSums[i] - (finite(own) ? own : 0)) / n : Double.NaN;
            }
            return values;
        }
    }

    private static void rankPairs(List<Node> nodes, double[] market) {
        for (int i = 0; i < nodes.size(); i++) {
            Node a = nodes.get(i);
            for (int j = i+1; j < nodes.size(); j++) {
                Node b = nodes.get(j);
                Relation r = correlate(a.values, b.values, market);
                if (r != null && r.stable()) { a.consider(b.id, r); b.consider(a.id, r); }
            }
        }
    }

    static JSONObject compute(JSONObject input) throws JSONException {
        String month = input.getString("month"), cutoff = input.getString("cutoff"), membership = input.getString("membershipDate");
        JSONObject benchmark = input.getJSONObject("market");
        List<String> dates = dates(benchmark, cutoff, month, membership);
        JSONObject exchangeDays = input.optJSONObject("exchangeDays");
        if (!monthEndConfirmed(cutoff, dates.get(WINDOW - 1), exchangeDays)) throw new JSONException("沪深300最后一个交易日待核实");
        double[] market = series(benchmark, dates);
        JSONArray members = input.getJSONArray("members");
        Map<String, Industry> industries = new TreeMap<>();
        Set<String> seen = new HashSet<>();
        int lastDayStocks = 0;
        for (int i = 0; i < members.length(); i++) {
            JSONObject item = members.getJSONObject(i);
            String code = item.getString("code"), name = item.getString("name");
            String id = item.getString("sector"), sectorName = item.getString("sectorName");
            if (!code.matches("[0-9]{6}") || !id.matches("BK[0-9]{4,6}") || name.isEmpty() || sectorName.isEmpty() || !seen.add(code))
                throw new JSONException("行业名册字段错误或证券重复");
            Industry group = industries.get(id);
            if (group == null) { group = new Industry(id, sectorName); industries.put(id, group); }
            if (!group.name.equals(sectorName)) throw new JSONException("行业名称不一致");
            group.members++;
            double[] values = series(item.optJSONObject("returns"), dates);
            for (int j=0; j<values.length; j++) {
                if (finite(values[j])) { group.captureCounts[j]++; group.captureSums[j] += values[j]; }
            }
            if (finite(values[WINDOW - 1])) lastDayStocks++;
            if (count(values) >= MIN_DAYS) group.add(new Node(code, name, values));
        }
        List<Node> sectorNodes = new ArrayList<>();
        for (Industry group : industries.values()) {
            group.node = new Node(group.id, group.name, group.basket(null));
            if (count(group.node.values) >= MIN_DAYS) sectorNodes.add(group.node);
            rankPairs(group.stocks, market);
            for (Node stock : group.stocks) stock.own = correlate(stock.values, group.basket(stock), market);
        }
        rankPairs(sectorNodes, market);
        JSONObject stocks = new JSONObject(), sectors = new JSONObject();
        for (Industry group : industries.values()) {
            sectors.put(group.id, group.node.json().put("size", group.members).put("usable", group.stocks.size())
                    .put("capture",capture(group.captureBasket(null),market)));
            for (Node stock : group.stocks) {
                JSONObject out = stock.json().put("sector", group.id);
                out.put("capture",capture(stock.values,group.captureBasket(stock)));
                if (stock.own != null) out.put("own", stock.own.json());
                stocks.put(stock.id, out);
            }
        }
        JSONObject coverage = new JSONObject().put("universeStocks", members.length()).put("stocks", stocks.length()).put("lastDayStocks", lastDayStocks)
                .put("universeSectors", industries.size()).put("sectors", sectorNodes.size());
        return new JSONObject().put("schema", 1).put("metricVersion", METRIC_VERSION)
                .put("month", month).put("cutoff", cutoff).put("asOf", dates.get(WINDOW-1))
                .put("start", dates.get(0)).put("membershipDate", membership).put("market", "沪深300")
                .put("method", "东方财富三级行业现有成分等权，搜狐日涨跌幅。最近60个交易日计算控制沪深300的同期偏相关。个股与所属行业比较时剔除自身，个股配对限同业。沪深300收跌时的同跌次数按双方实际日收益计算，有效下跌日满12天时列出。")
                .put("coverage", coverage).put("sectors", sectors).put("stocks", stocks).put("exchangeDays", exchangeDays);
    }
}
