package cn.jiaoyijiancha.app;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

/** Synthetic broker export and local snapshot regression checks. No user, network or Android data. */
public final class RealizedPerformanceChecks {
    private static final String HEADER = "成交日期,证券代码,买卖标志,成交数量,成交价格,资金账号,成交编号,"
            + "本笔已实现净盈亏（元）,本笔卖出净收入,本次卖出含费成本金额,成交金额,本笔卖出税费合计,币种,业务类型";
    private static final String TRADE = "2025-01-02,000001,卖出,100,11,";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static HistoryLedger load(File input, String... rows) throws Exception {
        String text = HEADER + "\n" + String.join("\n", rows) + "\n";
        Files.write(input.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return BrokerHistoryReader.read(input, new byte[]{'2', '0'});
    }

    private static JSONObject stats(HistoryLedger ledger, String code) throws Exception {
        return HistoryLedger.context(ledger.rows, ledger.warnings, code, HistoryLedger.BROKER, ledger.performanceAudit)
                .getJSONObject("realizedPerformance");
    }

    private static void expectIssue(File broker, File notes, boolean screenshot) throws Exception {
        try {
            MobileHistory.loadContext(broker, notes, "000001", screenshot);
            throw new AssertionError("Expected a local history error");
        } catch (ImportIssue expected) { }
    }

    private static void exercise(File exported, File broker, File notes) throws Exception {
        HistoryLedger ledger = load(exported,
                "2025-01-01,000001,买入,400,1,acct1,id0,99,,,,,CNY,",
                TRADE + "acct1,id1,12.25,,,,,CNY,",
                TRADE + "acct1,id1,12.25,,,,,CNY,",       // Duplicate report line.
                TRADE + "acct2,id1,-7.01,,,,,CNY,",       // Same date/symbol/id, different account.
                TRADE + "acct1,id2,,1088.15,1089.15,,,CNY,", // A partial sale with its own allocated cost.
                TRADE + "acct1,id3,,,1000,1100,10,CNY,",
                "2025-01-02,600000,卖出,100,10,acct3,id4,0,,,,,RMB,",
                TRADE + "acct1,id5,,,,1100,,CNY,",       // Gross proceeds only, with an apparent opening buy.
                TRADE + "acct1,id6,45,,,,,HKD,",
                TRADE + "acct1,id7,45,,,,,,",            // An explicitly present but empty currency.
                TRADE + "acct1,id8,9,1010,1000,,,CNY,",  // Inconsistent independent evidence.
                "2025-01-02,000001,融券卖出,100,10,acct1,id9,999,,,,,CNY,");
        JSONObject result = stats(ledger, "000001"), all = result.getJSONObject("all");
        check(ledger.rows.length() == 11 && all.getInt("sellFills") == 10, "distinct fills and accounts");
        check(all.getInt("coveredFills") == 5 && all.getInt("uncoveredFills") == 5, "coverage");
        check(all.getInt("reportedFills") == 3 && all.getInt("derivedFills") == 2, "basis counts");
        check(all.getInt("winningFills") == 2 && all.getInt("losingFills") == 2 && all.getInt("flatFills") == 1, "signs");
        check(all.getDouble("grossProfitYuan") == 102.25 && all.getDouble("grossLossYuan") == 8.01
                && all.getDouble("netYuan") == 94.24, "exact after-cost amounts");
        check(result.getJSONObject("symbol").getInt("coveredFills") == 4 && !result.toString().contains("acct"),
                "symbol subset and account privacy");
        check(all.getString("basis").contains("币种"), "currency exclusions visible");
        check(ledger.performanceAudit.getJSONObject("all").getDouble("netYuan") == all.getDouble("netYuan"),
                "offline header agrees with scanned report");
        JSONObject flat = stats(ledger, "600000").getJSONObject("symbol");
        check(flat.getInt("coveredFills") == 1 && !flat.isNull("netYuan") && flat.getDouble("netYuan") == 0,
                "known breakeven");
        check(stats(ledger, "000002").getJSONObject("symbol").isNull("netYuan"), "unknown is null");

        String ambiguous = TRADE + "acct1,,15,,,,,CNY,";
        ledger = load(exported, ambiguous, ambiguous, TRADE + "acct1,clean,5,,,,,CNY,",
                TRADE.replace("100,", "200,") + "acct1,other,3,,,,,CNY,");
        all = stats(ledger, "000001").getJSONObject("all");
        check(all.getInt("coveredFills") == 1 && all.getDouble("netYuan") == 3,
                "unidentified duplicate shape excluded, including first and identified lookalike");
        ledger = load(exported, TRADE + "acct,id1,5,,,,,CNY,", TRADE + "acct,id1,8,,,,,CNY,");
        check(stats(ledger, "000001").getJSONObject("all").isNull("netYuan"), "conflicting duplicate ID");
        ledger = load(exported, TRADE + "acct,id1,5,,,,,CNY,", TRADE + "acct,id2,-5,,,,,CNY,卖出冲正");
        all = stats(ledger, "000001").getJSONObject("all");
        check(all.isNull("netYuan") && all.getString("basis").contains("冲正"), "secondary business column reversals");

        Files.write(exported.toPath(), Arrays.asList(
                "成交日期,证券代码,买卖方向,成交数量,成交价格,累计已实现净盈亏,浮动盈亏,成本价,佣金",
                "2025-01-02,000001,卖出,100,20,6000,300,15,5"), StandardCharsets.UTF_8);
        ledger = BrokerHistoryReader.read(exported, new byte[]{'2','0'});
        check(stats(ledger, "000001").getJSONObject("all").isNull("netYuan"), "ambiguous costs never establish P&L");

        check(MobileHistory.loadContext(broker, notes, "000001", true) == null, "screenshot with no imports");
        expectIssue(broker, notes, false);
        JSONObject noTrades = new JSONObject().put("count", 0).put("warnings", new JSONArray()).put("securities", 1);
        JSONObject plan = new JSONObject().put("code", "000001").put("plan", new JSONObject().put("手记操作状态", "停买"));
        Files.write(notes.toPath(), Arrays.asList(noTrades.toString(), plan.toString()), StandardCharsets.UTF_8);
        JSONObject bundle = MobileHistory.loadContext(broker, notes, "000001", true);
        check(bundle.getJSONObject("history").getInt("tradeCount") == 0
                && bundle.getJSONObject("stockNotes").getJSONObject("plan").getString("手记操作状态").equals("停买"),
                "notebook-only restrictions reach screenshot review");
        expectIssue(broker, notes, false);
        JSONObject oldHeader = new JSONObject().put("count", 1).put("securities", 0).put("warnings", new JSONArray());
        String oldFill = "[\"2025-01-02\",\"\",\"000001\",\"卖出\",100,11,0]";
        Files.write(broker.toPath(), Arrays.asList(oldHeader.toString(), oldFill), StandardCharsets.UTF_8);
        bundle = MobileHistory.loadContext(broker, notes, "000001", true);
        all = bundle.getJSONObject("history").getJSONObject("realizedPerformance").getJSONObject("all");
        check(all.isNull("netYuan") && all.getInt("sellFills") == 1 && all.getString("basis").contains("重新导入"),
                "old normalized rows keep their trade count without inventing P&L");
        Files.write(broker.toPath(), Arrays.asList(oldHeader.toString()), StandardCharsets.UTF_8);
        expectIssue(broker, notes, true); // Truncated primary source must not fall through to notes.
        Files.write(broker.toPath(), Arrays.asList(oldHeader.toString(), oldFill), StandardCharsets.UTF_8);
        Files.write(notes.toPath(), Arrays.asList(noTrades.toString(), "{"), StandardCharsets.UTF_8);
        expectIssue(broker, notes, true); // Bad secondary source must not silently lose the plan.
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("realized-fill-check-").toFile();
        File csv = new File(dir, "synthetic.csv"), broker = new File(dir, "broker.jsonl"), notes = new File(dir, "notebook.jsonl");
        try {
            exercise(csv, broker, notes);
        } finally {
            for (File f : Arrays.asList(csv, broker, notes, dir)) Files.deleteIfExists(f.toPath());
        }
        System.out.println("Broker per-fill realized P&L, coverage, legacy history and screenshot plan checks passed.");
    }
}
