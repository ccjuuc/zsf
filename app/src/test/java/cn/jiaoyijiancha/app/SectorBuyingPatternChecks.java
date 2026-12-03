package cn.jiaoyijiancha.app;

import java.time.Instant;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

final class SectorBuyingPatternChecks {
    private static final long AT = Instant.parse("2026-11-30T02:00:00Z").toEpochMilli();

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JSONObject fill(String code, String date, String side) throws Exception {
        return new JSONObject().put("code", code).put("date", date).put("time", "09:35:00").put("side", side)
                .put("price", 10).put("quantity", 100);
    }

    private static JSONObject assess(JSONObject h, JSONObject s) throws Exception {
        return SectorBuyingPattern.evaluate("601228", "广州港", h, s, AT);
    }

    private static void importedFills(JSONObject sector) throws Exception {
        HistoryLedger ledger = new HistoryLedger();
        ledger.beginSheet(false);
        ledger.accept(Arrays.asList("成交日期", "证券代码", "买卖方向", "成交数量", "成交价格", "委托状态", "成交编号", "委托数量"));
        for (String status : Arrays.asList("未成交", "已撤", "废单", "已报", "已撤销"))
            ledger.accept(Arrays.asList("2026-11-27", "601880", "买入", "2000", "10", status, ""));
        ledger.accept(Arrays.asList("2026-11-27", "601880", "买入", "100", "1.42", "部分成交已撤销", "id-1"));
        ledger.accept(Arrays.asList("2026-11-27", "601880", "买入", "100", "1.42", "部成部撤", "id-1"));
        ledger.accept(Arrays.asList("2026-11-27", "601880", "买入", "100", "1.42", "已撤", "id-2", "1000"));
        ledger.accept(Arrays.asList("2026-11-27", "601880", "卖出", "200", "1.45", "已成交", "id-3"));
        ledger.accept(Arrays.asList("2026-11-26", "601228", "买入", "200", "3.12", "已成交", "id-4"));
        for (int i = 0; i < 2; i++)
            ledger.accept(Arrays.asList("2026-11-25", "601880", "买入", "50", "1.41", "已成交", ""));
        ledger.endSheet();
        ledger.beginSheet(false);
        ledger.accept(Arrays.asList("交易日期", "证券代码", "交易方向", "数量", "价格", "成交状态"));
        ledger.accept(Arrays.asList("2026-11-27", "601880", "买入", "10000", "10", "部分成交后撤单"));
        ledger.endSheet();
        ledger.beginSheet(false);
        ledger.accept(Arrays.asList("成交日期", "证券代码", "买卖方向", "成交数量", "成交价格", "成交编号", "币种"));
        ledger.accept(Arrays.asList("2026-11-27", "601880", "买入", "100", "1.40", "id-5", "CNY"));
        ledger.accept(Arrays.asList("2026-11-27", "601880", "买入", "100", "1.40", "id-5", "HKD"));
        ledger.endSheet();
        ledger.finishBroker();
        check(ledger.rows.length() == 7, "ignore unfilled or ambiguous order quantities and deduplicate execution IDs");
        JSONObject h = HistoryLedger.context(ledger.rows, ledger.warnings, "601228", HistoryLedger.BROKER, ledger.performanceAudit);
        String summary = assess(h, sector).getString("summary");
        check(summary.contains("合计 908 元") && summary.contains("广州港（601228）累计买入 624 元")
                        && summary.contains("68.7%") && summary.contains("另有 3 条"),
                "count verified partial executions, omit ambiguous duplicates and currencies, and keep sales separate");
        JSONObject legacy = new JSONObject(ledger.performanceAudit.toString());
        legacy.remove("buyAmbiguityMarked");
        h = HistoryLedger.context(ledger.rows, ledger.warnings, "601228", HistoryLedger.BROKER, legacy);
        summary = assess(h, sector).getString("summary");
        check(summary.contains("金额待核") && !summary.contains("%"), "unlocated duplicates in an old import cannot establish an amount");
        h.put("hasReversals", true);
        check(assess(h, sector) == null, "unreconciled reversals cannot establish a buying pattern");
    }

    public static void main(String[] args) throws Exception {
        JSONArray members = new JSONArray().put(new JSONObject().put("code", "601880").put("name", "辽港股份"));
        JSONObject sector = new JSONObject().put("name", "航运港口").put("boardCode", "BK0450")
                .put("membershipCheckedOn", "2026-11-30").put("membershipSample", members);
        JSONArray fills = new JSONArray().put(fill("601880", "2026-11-27", "卖出"))
                .put(fill("601880", "2026-11-23", "买入")).put(fill("601880", "2026-11-30", "买入").put("time", "14:00:00"))
                .put(fill("601880", "2026-11-30", "买入").put("time", "10:00:00.001"))
                .put(fill("601880", "2026-11-29", "买入")).put(fill("600008", "2026-11-27", "买入"));
        JSONObject h = new JSONObject().put("source", HistoryLedger.BROKER).put("recentTrades", fills);
        check(assess(h, sector) == null, "exclude sales, unknown members, weekend, old rows and future fills");
        fills.put(fill("601880", "2026-11-27", "买入")).put(fill("601880", "2026-11-27", "买入"));
        JSONObject match = assess(h, sector);
        check(match.getInt("matchedStockCount") == 1 && match.getString("summary").contains("另一只")
                && match.getString("summary").contains("11-27 辽港股份（601880）"), "same-day partial fills do not inflate distinct symbols");
        check(match.getString("summary").contains("合计 2000 元") && !match.getString("summary").contains("%"),
                "one stock has a known bought amount but no concentration comparison");
        fills.put(fill("601228", "2026-11-30", "买入"));
        match = assess(h, sector);
        check(match.getInt("matchedStockCount") == 2 && match.getString("summary").contains("2 只"), "two distinct actual buys");
        check(match.getString("summary").contains("合计 3000 元") && match.getString("summary").contains("辽港股份（601880）累计买入 2000 元")
                && match.getString("summary").contains("66.7%"), "largest share uses amounts aggregated by stock, not a single fill");
        fills.put(fill("601228", "2026-11-30", "买入"));
        fills.put(fill("601880", "2026-11-27", "买入").put("quantity", JSONObject.NULL));
        fills.put(fill("601880", "2026-11-27", "买入").put("price", "未知"));
        fills.put(fill("601880", "2026-11-27", "买入").put("quantity", 1.5));
        String tied = assess(h, sector).getString("summary");
        check(tied.contains("合计 4000 元") && tied.contains("50%（并列最高）") && tied.contains("另有 3 条"),
                "ties and missing or fractional quantities are explicit");
        h.put("source", HistoryLedger.NOTES);
        check(assess(h, sector).getString("summary").contains("手工记录"), "self-reported fills use their own attribution");
        check(assess(h, new JSONObject(sector.toString()).put("membershipCheckedOn", "2026-11-27")) == null,
                "a past classification snapshot cannot become a current classification");
        check(assess(h, new JSONObject().put("name", "航运港口").put("peers", members)) == null,
                "name similarity or financial-report-only peers cannot establish current board membership");
        h.put("recentTrades", new JSONArray().put(fill("601228", "2026-11-30", "买入")));
        check(assess(h, sector) == null, "one prior buy of just the order stock is not cross-stock sector buying");
        JSONArray capped = new JSONArray();
        for (int i = 0; i < 20; i++) capped.put(fill("601228", "2026-11-27", "买入"));
        capped.put(fill("601880", "2026-11-27", "买入"));
        h.put("recentTrades", capped).put("order", fill("601880", "2026-11-30", "买入"));
        check(assess(h, sector) == null, "the 21st record and a proposed order cannot enter the sample");
        importedFills(sector);
        System.out.println("Sector buying pattern checks passed.");
    }
}
