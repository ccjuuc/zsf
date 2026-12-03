package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;

/** Read-only statistics from the account's own NAV and per-security clearing summaries. */
final class TzzbPerformance {
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private TzzbPerformance() { }

    static JSONObject summarize(JSONObject pnl, JSONObject cleared, String start, String end) throws JSONException {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        fmt.setLenient(false);
        String from = day(start, fmt), to = day(end, fmt);
        if (from.compareTo(to) > 0) throw new JSONException("盈亏分析起止日期有误。");
        JSONObject view = new JSONObject().put("from", iso(from)).put("to", iso(to));
        put(view, "profit", number(pnl, "totalProfitLoss"));
        put(view, "returnPct", percent(number(pnl, "totalReturnRate")));
        trend(view, pnl == null ? null : pnl.optJSONArray("netValueTrend"), from, to, fmt);
        if (cleared != null && cleared.optJSONArray("list") != null)
            view.put("closed", closed(cleared.getJSONArray("list")));
        return view;
    }

    private static String day(String raw, SimpleDateFormat fmt) throws JSONException {
        if (raw != null && raw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) raw = raw.replace("-", "");
        ParsePosition p = new ParsePosition(0);
        if (raw == null || !raw.matches("[0-9]{8}") || fmt.parse(raw, p) == null || p.getIndex() != 8)
            throw new JSONException("净值记录日期有误。");
        return raw;
    }
    private static String iso(String day) {
        return day.substring(0,4) + "-" + day.substring(4,6) + "-" + day.substring(6,8);
    }
    private static BigDecimal number(JSONObject row, String field) {
        if (row == null || row.isNull(field)) return null;
        String raw = row.optString(field).trim();
        if (!raw.matches("[+-]?[0-9]{1,20}(?:\\.[0-9]{1,18})?(?:[Ee][+-]?[0-9]{1,2})?")) return null;
        return new BigDecimal(raw);
    }
    private static BigDecimal percent(BigDecimal fractional) {
        return fractional == null ? null : fractional.multiply(HUNDRED);
    }
    private static double rounded(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
    private static void put(JSONObject target, String key, BigDecimal value) throws JSONException {
        if (value != null) target.put(key, rounded(value));
    }

    /** Show the counterfactual monetary total only for whole verified non-buy entry cycles. */
    static void addTransfers(JSONObject report, JSONObject cleared, JSONArray candidates) throws JSONException {
        report.remove("transfers");
        JSONArray stocks = cleared == null ? null : cleared.optJSONArray("list");
        if (stocks == null || candidates == null || candidates.length() == 0) return;
        Map<String,JSONObject> cycles = uniqueByCode(candidates, "code");
        Map<String,JSONObject> official = uniqueByCode(stocks, "stockCode");
        Set<String> uncertainYears = new HashSet<>();
        Map<String,BigDecimal> perYear = new TreeMap<>();
        BigDecimal total = BigDecimal.ZERO;
        JSONArray items = new JSONArray();
        for (Map.Entry<String,JSONObject> entry : cycles.entrySet()) {
            String code = entry.getKey();
            JSONObject row = entry.getValue(), stock = official.get(code);
            if (stock == null || row == null) continue;
            String start = row.optString("startDate"), received = row.optString("firstDate"), sale = row.optString("saleDate");
            if (!start.equals(stock.optString("openDate")) || !sale.equals(stock.optString("closeDate"))
                    || !start.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || !received.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                    || !sale.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || start.compareTo(received) > 0 || received.compareTo(sale) > 0
                    || start.compareTo(report.optString("from")) < 0 || sale.compareTo(report.optString("to")) > 0) continue;
            BigDecimal profit = reconciledTransfer(row, stock);
            if (profit == null) continue;
            String name = stock.isNull("stockName") ? row.optString("name", "") : stock.optString("stockName");
            items.put(new Security(code,name,profit).json());
            total = total.add(profit);
            String startYear = start.substring(0,4), saleYear = sale.substring(0,4);
            if (startYear.equals(saleYear)) {
                BigDecimal previous = perYear.get(saleYear);
                perYear.put(saleYear, previous == null ? profit : previous.add(profit));
            } else {
                for (int year = Integer.parseInt(startYear); year <= Integer.parseInt(saleYear); year++)
                    uncertainYears.add(String.valueOf(year));
            }
        }
        if (items.length() == 0) return;
        JSONObject transfers = new JSONObject().put("items",items).put("profit",rounded(total));
        BigDecimal whole = number(report,"profit");
        if (whole != null) put(transfers,"without",whole.subtract(total));
        JSONArray years = report.optJSONArray("years"), adjusted = new JSONArray();
        for (int i = 0; years != null && i < years.length(); i++) {
            JSONObject row = years.getJSONObject(i);
            String year = row.optString("year");
            BigDecimal special = perYear.get(year), amount = number(row,"profit");
            if (special != null && amount != null && !uncertainYears.contains(year))
                adjusted.put(new JSONObject().put("year",year).put("profit",rounded(special)).put("without",rounded(amount.subtract(special))));
        }
        report.put("transfers",transfers.put("byYear",adjusted));
    }

    private static Map<String,JSONObject> uniqueByCode(JSONArray rows, String field) {
        Map<String,JSONObject> result = new TreeMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || row.isNull(field)) continue;
            String code = row.optString(field).trim();
            if (!code.isEmpty()) result.put(code,result.containsKey(code) ? null : row);
        }
        return result;
    }

    private static BigDecimal reconciledTransfer(JSONObject row, JSONObject stock) {
        BigDecimal once = number(stock,"ocCount"), officialFee = number(stock,"fee"), profit = number(stock,"totalProfit");
        BigDecimal qty = number(row,"qty"), cost = number(row,"cost"), proceeds = number(row,"proceeds");
        if (once == null || once.compareTo(BigDecimal.ONE) != 0 || cost == null || cost.signum() <= 0 ||
                qty == null || qty.signum() <= 0 || qty.stripTrailingZeros().scale() > 0 || proceeds == null || proceeds.signum() <= 0 ||
                officialFee == null || officialFee.signum() < 0 || profit == null) return null;
        if (!row.isNull("fees") && !sameCents(number(row,"fees"),officialFee)) return null;
        if (!row.isNull("paidCost") && !sameCents(number(row,"paidCost"),cost)) return null;
        return sameCents(profit, proceeds.subtract(cost).subtract(officialFee)) ? profit : null;
    }

    private static boolean sameCents(BigDecimal a, BigDecimal b) {
        return a != null && a.subtract(b).abs().compareTo(BigDecimal.valueOf(1,2)) <= 0;
    }

    private static final class Year {
        BigDecimal profit = BigDecimal.ZERO;
        int days, missing;
        void add(BigDecimal value) {
            days++;
            if (value == null) missing++;
            else profit = profit.add(value);
        }
    }
    private static void trend(JSONObject out, JSONArray rows, String from, String to, SimpleDateFormat fmt) throws JSONException {
        TreeMap<String,JSONObject> byDate = new TreeMap<>();
        TreeMap<String,Year> annual = new TreeMap<>(Collections.reverseOrder());
        if (rows != null) for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String date = day(row.optString("time"), fmt);
            if (date.compareTo(to) <= 0 && byDate.put(date,row) != null)
                throw new JSONException("账本同一日期有多条净值记录。");
        }
        // Official series may include one preceding NAV as the reference for the first day.
        Map.Entry<String,JSONObject> anchor = byDate.lowerEntry(from);
        String peakDate = anchor == null ? "" : anchor.getKey(), worstFrom = "", worstTo = "";
        BigDecimal peak = anchor == null ? null : number(anchor.getValue(),"totalNetValueIndex");
        boolean hasAnchor = peak != null && peak.signum() > 0;
        boolean completeNav = true;
        int navCount = 0;
        BigDecimal worst = BigDecimal.ZERO;
        JSONArray daily = new JSONArray();
        for (Map.Entry<String,JSONObject> point : byDate.tailMap(from).entrySet()) {
            String date = point.getKey(), year = date.substring(0,4);
            JSONObject row = point.getValue();
            BigDecimal dayPnl = number(row,"dailyProfitLoss");
            if (!annual.containsKey(year)) annual.put(year,new Year());
            annual.get(year).add(dayPnl);
            BigDecimal nav = number(row,"totalNetValueIndex");
            JSONObject dayItem = new JSONObject().put("date", iso(date)).put("missing", dayPnl == null);
            if (dayPnl != null) put(dayItem, "profit", dayPnl);
            if (nav != null && nav.signum() > 0) dayItem.put("nav", nav.setScale(6, RoundingMode.HALF_UP).doubleValue());
            daily.put(dayItem);
            if (nav == null || nav.signum() <= 0) { completeNav = false; continue; }
            navCount++;
            if (peak == null || peak.signum() <= 0 || nav.compareTo(peak) > 0) {
                peak = nav;
                peakDate = date;
            }
            BigDecimal draw = peak.subtract(nav).divide(peak, 12, RoundingMode.HALF_UP);
            if (worstFrom.isEmpty() || draw.compareTo(worst) > 0) {
                worst = draw; worstFrom = peakDate; worstTo = date;
            }
        }
        JSONArray years = new JSONArray();
        for (Map.Entry<String,Year> entry : annual.entrySet()) {
            Year v = entry.getValue();
            JSONObject year = new JSONObject().put("year",entry.getKey()).put("days",v.days).put("missingDays",v.missing);
            if (v.missing == 0) put(year,"profit",v.profit);
            years.put(year);
        }
        out.put("years",years).put("daily",daily);
        if (!annual.isEmpty()) {
            Map.Entry<String,JSONObject> recent = byDate.lastEntry();
            JSONObject last = new JSONObject().put("date",iso(recent.getKey()));
            put(last,"profit",number(recent.getValue(),"dailyProfitLoss"));
            put(last,"returnPct",percent(number(recent.getValue(),"dailyReturnRate")));
            out.put("lastDay",last);
        }
        if (completeNav && (navCount >= 2 || navCount == 1 && hasAnchor)) {
            out.put("maxDrawdown",new JSONObject().put("from",iso(worstFrom)).put("to",iso(worstTo))
                    .put("pct",rounded(percent(worst))));
        }
    }

    private static final class Security {
        final String code, name;
        final BigDecimal profit;
        Security(String code, String name, BigDecimal profit) {
            this.code = code; this.name = name; this.profit = profit;
        }
        JSONObject json() throws JSONException {
            return new JSONObject().put("code",code).put("name",name).put("profit",rounded(profit));
        }
    }
    private static JSONObject closed(JSONArray rows) throws JSONException {
        List<Security> known = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int winning = 0, losing = 0;
        BigDecimal wins = BigDecimal.ZERO, losses = BigDecimal.ZERO;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String code = row.optString("stockCode","").trim();
            if (row.isNull("stockCode") || code.isEmpty()) continue;
            if (!seen.add(code)) throw new JSONException("清仓汇总中证券代码重复，请重新同步。");
            BigDecimal profit = number(row,"totalProfit");
            if (profit == null) continue;
            known.add(new Security(code,row.isNull("stockName") ? "" : row.optString("stockName"),profit));
            if (profit.signum() > 0) { winning++; wins = wins.add(profit); }
            if (profit.signum() < 0) { losing++; losses = losses.add(profit); }
        }
        Collections.sort(known, new Comparator<Security>() {
            @Override public int compare(Security a, Security b) {
                int result = a.profit.compareTo(b.profit);
                return result != 0 ? result : a.code.compareTo(b.code);
            }
        });
        JSONArray worst = new JSONArray(), best = new JSONArray();
        for (int i = 0; i < Math.min(losing,5); i++) worst.put(known.get(i).json());
        BigDecimal topTwo = BigDecimal.ZERO;
        for (int i = 0; i < Math.min(winning,5); i++) {
            Security stock = known.get(known.size() - 1 - i);
            best.put(stock.json());
            if (i < 2) topTwo = topTwo.add(stock.profit);
        }
        JSONObject out = new JSONObject().put("count",known.size()).put("winning",winning).put("losing",losing)
                .put("flat",known.size()-winning-losing).put("skipped",rows.length()-known.size())
                .put("best",best).put("worst",worst);
        if (!known.isEmpty()) {
            put(out,"grossWins",wins);
            put(out,"grossLosses",losses);
            if (wins.signum() > 0 && known.size() == rows.length())
                put(out,"topTwoWinSharePct",topTwo.multiply(HUNDRED).divide(wins,8,RoundingMode.HALF_UP));
        }
        return out;
    }
}
