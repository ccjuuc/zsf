package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only normalized trading fields enter a local ledger. Account labels never leave the importer. */
final class HistoryLedger {
    static final String BROKER = "本地券商历史成交导出", NOTES = "股票笔记手工交易记录";
    static final int MAX_ROWS = 30000;
    final JSONArray rows = new JSONArray(), warnings = new JSONArray();
    final JSONObject plans = new JSONObject();
    private final Map<String, Integer> accounts = new HashMap<>();
    private final Map<String, JSONArray> ids = new HashMap<>();
    private final Map<String, Integer> shapes = new HashMap<>();
    private final Set<String> shapesWithoutId = new HashSet<>();
    private final Set<String> ambiguousShapes = new HashSet<>();
    final JSONObject performanceAudit = new JSONObject();
    private int reversals, currencyExcluded;
    private boolean conflictingEvidence;
    private int skipped, duplicateIds, ambiguous, matchedSheets, ignoredSheets;
    private int[] cols;
    private final List<Integer> statusColumns = new ArrayList<>();
    private final Set<Integer> orderStatusColumns = new HashSet<>();
    private boolean explicitFillQuantity;
    private int orderQuantityColumn;
    private int sheet;
    private boolean date1904;
    private static final String[][] ALIASES = {{"成交日期", "交易日期", "发生日期", "业务日期",
                                                       "操作日期", "日期", "成交日期时间", "成交时间"},
            {"成交时间", "交易时间", "发生时间", "操作时间", "时间"},
            {"证券代码", "股票代码", "标的代码", "证券代号", "代码"},
            {"买卖标志", "买卖方向", "交易方向", "委托方向", "买卖类别", "成交方向", "业务名称", "操作",
                    "操作类别", "业务类型", "交易类别", "交易类型", "摘要", "买卖"},
            {"成交数量", "交易数量", "发生数量", "成交股数", "数量"},
            {"成交价格", "成交均价", "成交价", "交易价格", "成交单价", "价格"},
            {"成交编号", "成交序号", "成交号码", "成交单号"},
            {"资金账号", "资金帐号", "证券账号", "证券帐号", "股东代码", "股东帐号", "证券账户", "股东账号", "账户编号"},
            {"本笔已实现净盈亏", "单笔已实现净盈亏", "本次已实现净盈亏", "本笔已实现盈亏(扣费后)", "本笔平仓净盈亏"},
            {"本笔卖出净收入", "卖出净收入", "本笔卖出净到账金额", "卖出净到账金额", "本笔卖出实收金额"},
            {"本笔卖出含费成本金额", "本次卖出含费成本金额", "本笔卖出对应含费买入成本", "本笔卖出成本金额(含买入费用)"},
            {"成交金额", "本笔卖出成交金额", "卖出成交金额"},
            {"本笔卖出税费合计", "卖出税费合计", "交易税费合计", "本笔交易税费合计"},
            {"币种", "货币", "货币种类", "结算币种", "成交币种", "交易币种"}};
    private static final int NET = 8, PROCEEDS = 9, COST = 10, GROSS = 11, FEES = 12, CURRENCY = 13;

    void beginSheet(boolean uses1904) {
        cols = null;
        statusColumns.clear();
        orderStatusColumns.clear();
        orderQuantityColumn = -1;
        date1904 = uses1904;
        sheet++;
    }
    void endSheet() {
        if (cols == null)
            ignoredSheets++;
    }
    static String exchange(String c) {
        if (c.matches("6[0-9]{5}"))
            return "sh";
        if (c.matches("(00|30)[0-9]{4}"))
            return "sz";
        if (c.matches("([48][0-9]{5}|920[0-9]{3})"))
            return "bj";
        return "";
    }
    static String side(String s) {
        if (s.matches("买|买入|证券买入|买入成交|普通买入|股票买入|担保品买入|融资买入"))
            return "买入";
        if (s.matches("卖|卖出|证券卖出|卖出成交|普通卖出|股票卖出|担保品卖出|卖券还款|融券卖出"))
            return "卖出";
        return "";
    }
    private int[] header(List<String> row) {
        List<String> clean = new ArrayList<>();
        for (String s : row) clean.add(s.trim().replaceAll("[\\s\\uFEFF]|[（(](股|元(/股)?)[)）]", "")
                .replace('（', '(').replace('）', ')'));
        int[] found = new int[ALIASES.length];
        Arrays.fill(found, -1);
        for (int i = 0; i < ALIASES.length; i++) {
            for (String alias : ALIASES[i]) {
                int n = clean.indexOf(alias);
                if (n >= 0) {
                    if (i >= NET && (found[i] >= 0 || clean.lastIndexOf(alias) != n)) {
                        found[i] = -2; // Multiple monetary or currency columns have no unique basis.
                        break;
                    }
                    found[i] = n;
                    if (i < NET) break;
                }
            }
        }
        if (found[0] < 0 || found[2] < 0 || found[3] < 0 || found[4] < 0 || found[5] < 0) return null;
        for (int i = 0; i < clean.size(); i++) {
            if (Arrays.asList(ALIASES[3]).contains(clean.get(i))
                    || clean.get(i).matches("成交状态|交易状态|委托状态|申报状态|业务摘要|状态说明|状态"))
                statusColumns.add(i);
            if (clean.get(i).matches("委托状态|申报状态")) orderStatusColumns.add(i);
            if (clean.get(i).matches("委托数量|申报数量|委托股数")) orderQuantityColumn = orderQuantityColumn == -1 ? i : -2;
        }
        explicitFillQuantity = clean.get(found[4]).matches("成交数量|成交股数");
        return found;
    }
    private String cell(List<String> row, int index) {
        if (cols[index] < 0 || cols[index] >= row.size())
            return "";
        String v = row.get(cols[index]).trim();
        if (v.startsWith("=\"") && v.endsWith("\"") && v.length() > 3)
            return v.substring(2, v.length() - 1);
        return v.startsWith("'") ? v.substring(1) : v;
    }
    static double number(String s) {
        if (!s.matches("[+-]?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]+)?"))
            return Double.NaN;
        try {
            return Double.parseDouble(s.replace(",", ""));
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
    static String formatted(long ms, String pattern, boolean shanghai) {
        SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone(shanghai ? "Asia/Shanghai" : "UTC"));
        return f.format(new Date(ms));
    }
    private String[] timestamp(String date, String time) throws IOException {
        String d;
        if (date.matches("[0-9]{5}(\\.[0-9]+)?")) {
            double serial = number(date);
            long ms = Math.round((serial - (date1904 ? 24107 : 25569)) * 86400000);
            d = formatted(ms, "yyyy-MM-dd", false);
            if (time.isEmpty() && serial != Math.floor(serial))
                time = formatted(ms, "HH:mm:ss", false);
        } else {
            String[] parts = date.split("[T ]+", 2);
            d = parts[0].replace('年', '-').replace('月', '-').replace("日", "").replace('/', '-').replace('.', '-');
            if (time.isEmpty() && parts.length > 1)
                time = parts[1];
            if (d.matches("[0-9]{8}"))
                d = d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6);
        }
        if (!d.matches("\\d{4}-\\d{1,2}-\\d{1,2}"))
            throw new ImportIssue("成交记录含无效日期，请重新导出。");
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        fmt.setLenient(false);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            d = fmt.format(fmt.parse(d));
        } catch (Exception e) {
            throw new ImportIssue("成交日期无效，请核对导出文件。");
        }
        if (!time.isEmpty()) {
            if (time.matches("0(?:\\.\\d+)?"))
                time = formatted(Math.round(number(time) * 86400000), "HH:mm:ss", false);
            if (time.matches("\\d{5,6}")) {
                String t = time.length() == 5 ? "0" + time : time;
                time = t.substring(0, 2) + ":" + t.substring(2, 4) + ":" + t.substring(4);
            }
            if (time.matches("\\d:\\d\\d:\\d\\d"))
                time = "0" + time;
            if (!time.matches("(?:[01]\\d|2[0-3]):[0-5]\\d:[0-5]\\d(?:\\.\\d{1,3})?"))
                throw new ImportIssue("成交时间字段无法读取，请重新导出。");
        }
        return new String[] {d, time};
    }
    void accept(List<String> row) throws Exception {
        if (cols == null) {
            cols = header(row);
            if (cols != null)
                matchedSheets++;
            return;
        }
        if (row.isEmpty() || row.get(0).trim().matches("^(合计|总计|小计|汇总).*"))
            return;
        String raw = cell(row, 2)
                             .toUpperCase(Locale.ROOT)
                             .replaceFirst("^(SH|SZ|BJ)\\.?", "")
                             .replaceFirst("\\.(SH|SZ|BJ)$", "");
        String business = cell(row, 3).replaceAll("\\s+", "");
        for (int i : statusColumns) {
            if (i >= row.size()) continue;
            String status = row.get(i).trim();
            if (status.matches("已撤|已撤单|撤单|委托已撤销")
                    || orderStatusColumns.contains(i) && status.matches("已撤销|已取消|撤销|取消")) {
                double filled = number(cell(row, 4));
                double ordered = orderQuantityColumn >= 0 && orderQuantityColumn < row.size()
                        ? number(row.get(orderQuantityColumn).trim()) : Double.NaN;
                if (explicitFillQuantity && filled > 0 && ordered > filled && ordered <= Integer.MAX_VALUE
                        && Math.rint(ordered) == ordered) continue;
                skipped++;
                return;
            }
            if (status.matches("未成交|未成|未报|待报|已报|已申报|待成交|未成交已撤单|未成交已撤|全撤|全部撤单|废单|无效委托|已拒绝|拒单|委托失败")
                    || orderStatusColumns.contains(i) && status.matches("已作废|作废")) {
                skipped++;
                return;
            }
            if (status.matches("部成|部分成交|部撤|部成部撤|部成已撤|部成待撤|部分成交(?:后|已)?撤(?:单|销)?")) {
                if (!explicitFillQuantity) {
                    // An order quantity cannot establish how many shares actually traded.
                    skipped++;
                    return;
                }
                continue;
            }
            if (status.matches(".*(冲正|冲销|红冲|红字冲|冲账|抹账|成交撤销|撤销成交|交易撤销|撤销交易|成交作废|作废成交|成交取消|已作废|已撤销).*")) {
                reversals++;
                break;
            }
        }
        String direction = side(business);
        if (!raw.matches("\\d{1,6}") || direction.isEmpty()) {
            if (!raw.isEmpty() || !cell(row, 3).isEmpty())
                skipped++;
            return;
        }
        String code = "000000".substring(raw.length()) + raw;
        if (exchange(code).isEmpty()) {
            skipped++;
            return;
        }
        double amount = number(cell(row, 4)), price = number(cell(row, 5));
        if (!(price > 0 && price <= 10000000)
                || !(Math.abs(amount) > 0 && Math.abs(amount) <= Integer.MAX_VALUE)
                || Math.rint(amount) != amount || amount < 0 && direction.equals("买入"))
            throw new ImportIssue("成交价格或股数无效，请核对成交明细。");
        String[] when = timestamp(cell(row, 0), cols[0] == cols[1] ? "" : cell(row, 1));
        String account = cell(row, 7);
        Integer group = accounts.get(account);
        if (group == null) {
            group = accounts.size();
            accounts.put(account, group);
        }
        JSONArray record = new JSONArray()
                                   .put(when[0])
                                   .put(when[1])
                                   .put(code)
                                   .put(direction)
                                   .put((int) Math.abs(amount))
                                   .put(price)
                                   .put(group);
        String id = cell(row, 6), shape = record.toString();
        boolean unverifiedCurrency = cols[CURRENCY] != -1
                && !cell(row, CURRENCY).toUpperCase(Locale.ROOT).matches("人民币|人民币元|CNY|RMB|￥|¥");
        if (direction.equals("买入") && unverifiedCurrency)
            record.put(new JSONObject().put("buyAmountUnverified", true));
        if (direction.equals("卖出") && !business.equals("融券卖出")) {
            if (unverifiedCurrency)
                currencyExcluded++;
            else {
                JSONObject evidence = RealizedPerformance.evidence(cell(row, NET), cell(row, PROCEEDS),
                        cell(row, COST), cell(row, GROSS), cell(row, FEES));
                if (evidence != null) record.put(evidence);
            }
        }
        boolean hasId = !id.isEmpty() && !id.matches("[-0]+");
        if (hasId) {
            String key = when[0] + "/" + group + "/" + code + "/" + id;
            JSONArray previous = ids.get(key);
            if (previous != null) {
                if (!tradeShape(previous).equals(shape))
                    throw new ImportIssue("同一成交编号对应不同明细，请核对导出文件。");
                JSONObject prior = previous.optJSONObject(RealizedPerformance.EVIDENCE);
                JSONObject next = record.optJSONObject(RealizedPerformance.EVIDENCE);
                if (direction.equals("买入")) {
                    if (next != null) previous.put(RealizedPerformance.EVIDENCE, next);
                } else if (prior == null ? next != null : next == null || !prior.optString("netYuan").equals(next.optString("netYuan"))) {
                    previous.put(RealizedPerformance.EVIDENCE, JSONObject.NULL);
                    conflictingEvidence = true;
                }
                duplicateIds++;
                return;
            }
            ids.put(key, record);
        }
        Integer seen = shapes.put(shape, sheet);
        if (seen != null && (!hasId || shapesWithoutId.contains(shape))) {
            if (seen != sheet)
                throw new ImportIssue("工作表间成交重复且缺少唯一编号，请导出不重叠的一份明细。");
            ambiguous++;
            ambiguousShapes.add(shape);
        }
        if (!hasId) shapesWithoutId.add(shape);
        append(record);
    }
    void append(JSONArray row) throws Exception {
        if (rows.length() >= MAX_ROWS)
            throw new ImportIssue("本次历史超过三万条记录，请缩小导出日期范围。");
        rows.put(row);
    }
    private static String tradeShape(JSONArray record) throws Exception {
        if (record.length() == RealizedPerformance.EVIDENCE) return record.toString();
        JSONArray shape = new JSONArray();
        for (int i = 0; i < RealizedPerformance.EVIDENCE; i++) shape.put(record.get(i));
        return shape.toString();
    }
    void finishBroker() throws Exception {
        if (matchedSheets == 0)
            throw new ImportIssue(
                    "找不到成交日期、证券代码、买卖方向、成交数量和成交价格，请选择券商成交明细。");
        if (rows.length() == 0)
            throw new ImportIssue("该文件没有识别到 A 股买卖成交，请检查导出内容。");
        if (skipped > 0)
            warnings.put("已略过 " + skipped + " 条无法识别为 A 股买卖的记录。");
        if (duplicateIds > 0)
            warnings.put("已按成交编号合并 " + duplicateIds + " 条重复记录。");
        if (ambiguous > 0)
            warnings.put(
                    ambiguous + " 条同日同价同量明细缺少唯一编号，保留为可能的分笔成交，频次可能偏高。");
        if (ignoredSheets > 0)
            warnings.put("已跳过 " + ignoredSheets + " 个没有成交表头的工作表。");
        performanceAudit.put("version", 1).put("reversals", reversals).put("currencyExcluded", currencyExcluded)
                .put("ambiguousFills", !ambiguousShapes.isEmpty()).put("buyAmbiguityMarked", true)
                .put("conflictingEvidence", conflictingEvidence);
        RealizedPerformance.Totals all = new RealizedPerformance.Totals();
        for (int i = 0; i < rows.length(); i++) {
            JSONArray record = rows.getJSONArray(i);
            if (!ambiguousShapes.isEmpty() && ambiguousShapes.contains(tradeShape(record))) {
                if ("买入".equals(record.optString(3)))
                    record.put(RealizedPerformance.EVIDENCE, new JSONObject().put("buyAmountUnverified", true));
                else if (record.optJSONObject(RealizedPerformance.EVIDENCE) != null)
                    record.put(RealizedPerformance.EVIDENCE, JSONObject.NULL);
            }
            all.accept(record, RealizedPerformance.verified(performanceAudit));
        }
        performanceAudit.put("all", all.json(RealizedPerformance.basis(true, performanceAudit)));
    }
    static JSONObject context(JSONArray rows, JSONArray warnings, String code, String source, JSONObject audit)
            throws Exception {
        List<JSONArray> list = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) list.add(rows.getJSONArray(i));
        Collections.sort(list, (a, b) -> {
            int day = b.optString(0).compareTo(a.optString(0));
            return day == 0 ? b.optString(1).compareTo(a.optString(1)) : day;
        });
        if (list.isEmpty())
            throw new ImportIssue("尚无可用的交易历史，请导入券商成交明细或含交易的股票笔记备份。");
        Map<String, Integer> days = new HashMap<>();
        Map<String, String[]> groups = new HashMap<>();
        JSONArray recent = new JSONArray(), symbol = new JSONArray();
        int buys = 0, sb = 0, ss = 0, max = 0, missing = 0, both = 0, rebuy = 0;
        boolean verified = BROKER.equals(source) && RealizedPerformance.verified(audit);
        RealizedPerformance.Totals all = new RealizedPerformance.Totals(), forSymbol = new RealizedPerformance.Totals();
        for (JSONArray row : list) {
            String date = row.getString(0), time = row.getString(1), c = row.getString(2),
                   side = row.getString(3);
            boolean buy = side.equals("买入"), selected = c.equals(code);
            all.accept(row, verified);
            if (selected) forSymbol.accept(row, verified);
            if (buy)
                buys++;
            if (selected) {
                if (buy)
                    sb++;
                else
                    ss++;
            }
            if (time.isEmpty())
                missing++;
            int n = (days.containsKey(date) ? days.get(date) : 0) + 1;
            days.put(date, n);
            max = Math.max(n, max);
            String key = date + c + "/" + row.optInt(6);
            String[] g = groups.get(key);
            if (g == null) {
                g = new String[] {"", "", "", ""};
                groups.put(key, g);
            }
            if (buy) {
                g[0] = "1";
                if (time.compareTo(g[2]) > 0)
                    g[2] = time;
            } else {
                g[1] = "1";
                if (!time.isEmpty() && (g[3].isEmpty() || time.compareTo(g[3]) < 0))
                    g[3] = time;
            }
            if (recent.length() < 20 || selected && symbol.length() < 12) {
                JSONObject v = new JSONObject()
                                       .put("date", date)
                                       .put("time", time)
                                       .put("code", c)
                                       .put("side", side)
                                       .put("quantity", row.getInt(4))
                                       .put("price", row.getDouble(5));
                JSONObject detail = row.optJSONObject(RealizedPerformance.EVIDENCE);
                if (buy && detail != null && detail.optBoolean("buyAmountUnverified")) v.put("buyAmountUnverified", true);
                if (recent.length() < 20)
                    recent.put(v);
                if (selected && symbol.length() < 12)
                    symbol.put(v);
            }
        }
        for (String[] g : groups.values()) {
            if (!g[0].isEmpty() && !g[1].isEmpty())
                both++;
            if (!g[3].isEmpty() && g[2].compareTo(g[3]) > 0)
                rebuy++;
        }
        if (missing > 0)
            warnings.put(missing + " 条记录仅有日期，当日先后顺序未知。");
        boolean cloud = TzzbHistory.AUTO.equals(source) || TzzbHistory.MANUAL.equals(source);
        String basis = cloud ? TzzbHistory.PROFIT_BASIS : RealizedPerformance.basis(BROKER.equals(source), audit);
        JSONObject history = new JSONObject()
                .put("source", source)
                .put("tradeCount", list.size())
                .put("buyCount", buys)
                .put("sellCount", list.size() - buys)
                .put("coverageStart", list.get(list.size() - 1).getString(0))
                .put("coverageEnd", list.get(0).getString(0))
                .put("activeTradeDays", days.size())
                .put("maxFillsInOneDay", max)
                .put("sameDayTwoSidedGroups", both)
                .put("timedSellThenBuyGroups", rebuy)
                .put("fillsMissingTime", missing)
                .put("symbolTradeCount", sb + ss)
                .put("symbolBuyCount", sb)
                .put("symbolSellCount", ss)
                .put("realizedPerformance", new JSONObject().put("all", all.json(basis)).put("symbol", forSymbol.json(basis))
                        .put("basis", basis))
                .put("recentTrades", recent)
                .put("omittedRecentCount", list.size() - recent.length())
                .put("recentSymbolTrades", symbol)
                .put("omittedSymbolCount", sb + ss - symbol.length())
                .put("warnings", warnings)
                .put("countBasis",
                        cloud ? "按投资账本返回的 A 股买卖流水逐笔计数，同日同价同量的分笔均保留。"
                                : source.equals(BROKER) ? "按导出成交明细计数，可能含分笔成交。"
                                              : "按手工记录中的开仓、平仓操作计数，未经券商核实。");
        if (BROKER.equals(source)) {
            if (audit != null && audit.optInt("reversals") > 0) history.put("hasReversals", true);
            // Older imports kept duplicate warnings without identifying which buy fills were affected.
            if ((audit == null || !audit.optBoolean("buyAmbiguityMarked"))
                    && (audit != null && audit.optBoolean("ambiguousFills") || warnings.toString().contains("缺少唯一编号")))
                history.put("buyAmountAmbiguous", true);
        }
        return history;
    }
}
