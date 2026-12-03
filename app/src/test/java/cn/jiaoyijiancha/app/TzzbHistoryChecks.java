package cn.jiaoyijiancha.app;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class TzzbHistoryChecks {
    private static final String A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static JSONObject row(String day, String op, String quantity) throws Exception {
        return new JSONObject().put("entryDate", day).put("stockCode", "600000").put("stockName", "测试股票")
                .put("opName", op).put("entryCount", quantity).put("entryPrice", "10.00")
                .put("feeTotal", "2.33").put("privateAccountId", "secret-must-not-persist");
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void refresh(MobileHistory store, String key, boolean manual, String from, String to, JSONArray rows) throws Exception {
        try (TzzbHistory.Batch batch = store.beginTzzb(key, "测试账本", manual, from, to)) {
            batch.addPage(rows);
            batch.commit();
        }
    }
    private static MobileHistory open(File folder) {
        return new MobileHistory(null, folder,
                (from, to) -> Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE));
    }
    private static JSONObject history(MobileHistory store) throws Exception {
        return store.contextFor("600000").getJSONObject("history");
    }
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("tzzb-history-checks-");
        try {
            File folder = dir.toFile();
            verifyArchiveRevision(folder);
            verifyStorage(folder);
            verifyPeriodSource(folder);
        } finally {
            for (File file : dir.toFile().listFiles()) Files.deleteIfExists(file.toPath());
            Files.delete(dir);
        }
        System.out.println("TzzbHistoryChecks passed");
    }
    private static void verifyArchiveRevision(File folder) throws Exception {
        int[] moves = {0};
        MobileHistory store = new MobileHistory(null,folder,(from,to) -> {
            Files.move(from.toPath(),to.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            if (to.getName().endsWith(".jsonl")) moves[0]++;
        });
        String day = "20261202";
        JSONArray rows = new JSONArray();
        for (int i=0;i<250;i++) rows.put(row(day,"买入","100").put("remark","example A"));
        refresh(store,A,false,day,day,rows);
        File archive = new File(folder,"tzzb-"+A+".jsonl");
        check(archive.length()>32768 && archive.setLastModified(1600000000000L),"large archive with a distinct revision");
        String revision = store.tzzbState(A).getString("revision");
        try (TzzbHistory.Batch stale=store.beginTzzb(B,"测试账本",false,day,day)) {
            stale.addPage(new JSONArray());
            refresh(store,A,false,day,day,rows);
            check(moves[0]==1 && revision.equals(store.tzzbState(A).getString("revision")),
                    "fully identical repeat retains the same archive and revision");
            try { stale.commit(); throw new AssertionError("identical refresh failed to fence an older batch"); }
            catch (ImportIssue expected) { }
        }
        refresh(store,B,false,day,day,new JSONArray());
        refresh(store,A,false,day,day,rows);
        check(moves[0]==2 && store.tzzbState(A).getBoolean("active") && revision.equals(store.tzzbState(A).getString("revision")),
                "an unchanged archive still becomes the active account");
        long length=archive.length();
        rows.getJSONObject(rows.length()-1).put("remark","example B");
        refresh(store,A,false,day,day,rows);
        check(moves[0]==3 && archive.length()==length && !revision.equals(store.tzzbState(A).getString("revision"))
                && new String(Files.readAllBytes(archive.toPath()),StandardCharsets.UTF_8).contains("example B"),
                "same-length correction past the first buffer must replace the archive");
        try (TzzbHistory.Batch renamed=store.beginTzzb(A,"复核账本",false,day,day)) {
            renamed.addPage(rows);
            renamed.commit();
        }
        check(moves[0]==4 && archive.length()==length && "复核账本".equals(store.tzzbState(A).getString("label")),
                "same-length header change must replace the archive");
        store.clear();
    }
    private static void verifyPeriodSource(File folder) throws Exception {
        Path notes = new File(folder, "notebook.jsonl").toPath();
        Files.write(notes, ("{\"count\":1,\"securities\":0,\"warnings\":[]}\n"
                + "[\"2020-11-30\",\"10:00:00\",\"600000\",\"买入\",100,13,0]\n").getBytes(StandardCharsets.UTF_8));
        MobileHistory store = open(folder);
        String day = "2020-11-30";
        JSONObject repoBuy = row(day, "买入", "100").put("stockCode", "204001");
        JSONObject repoSell = row(day, "卖出", "100").put("stockCode", "204001");
        JSONObject dividend = row(day, "派息", "0");
        refresh(store, B, false, "20201130", "20201201", new JSONArray().put(dividend));
        JSONObject onlyDividend = store.periodOverview(day, day);
        check(onlyDividend.getJSONObject("activity").getInt("buyFills") == 0
                && "tzzb".equals(onlyDividend.getJSONObject("coverage").getString("kind")), "empty active ledger cannot fall back to notes");
        check(store.journalTrades(day, day, 0).getInt("total") == 0, "no notebook trades appear in empty cloud-ledger detail");
        JSONArray data = new JSONArray().put(repoBuy).put(repoSell).put(dividend);
        for (int i = 0; i < 28; i++) data.put(row(day, "买入", i == 0 ? "200" : "100"));
        for (int i = 0; i < 4; i++) data.put(row(day, "卖出", Integer.toString(200 + i * 100)));
        refresh(store, B, false, "20201130", "20201201", data);
        JSONObject period = store.periodOverview(day, day);
        JSONObject c = period.getJSONObject("coverage"), act = period.getJSONObject("activity");
        check(act.getInt("buyFills") == 28 && act.getInt("sellFills") == 4
                && c.getInt("flowCount") == 35 && c.getInt("repoFlows") == 2 && c.getInt("dividendFlows") == 1
                && c.getInt("otherFlows") == 0 && "covered".equals(c.getString("rangeState")), "raw flows reconcile to fills and excluded categories");
        JSONObject p1 = store.journalTrades(day, day, 0), p2 = store.journalTrades(day, day, p1.getInt("nextOffset"));
        check(p1.getBoolean("more") && !p2.getBoolean("more") && p1.getInt("nextOffset") == 30 && p2.getInt("nextOffset") == 32
                && p1.getInt("total") == 32 && p2.getInt("total") == 32
                && p1.getJSONArray("items").length() == 30 && p2.getJSONArray("items").length() == 2,
                "all 32 A-share fills are paged as 30 + 2 with the same source revision");
        double buyYuan = 0, sellYuan = 0;
        int buyCount = 0, sellCount = 0;
        for (JSONObject page : new JSONObject[]{p1, p2}) {
            JSONArray items = page.getJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject trade = items.getJSONObject(i);
                check(trade.getString("time").isEmpty() && day.equals(trade.getString("date"))
                        && "600000".equals(trade.getString("code")) && "测试股票".equals(trade.getString("name")),
                        "unpublished execution time is never invented and repos are excluded");
                double amount = trade.getDouble("amountYuan");
                check(amount == trade.getInt("qty") * trade.getDouble("price"), "detail amount equals price times quantity");
                if ("买入".equals(trade.getString("side"))) { buyYuan += amount; buyCount++; }
                else { sellYuan += amount; sellCount++; }
            }
        }
        check(buyCount == act.getInt("buyFills") && sellCount == act.getInt("sellFills")
                && buyYuan == act.getDouble("buyYuan") && sellYuan == act.getDouble("sellYuan"),
                "two complete pages reconcile to overview amounts and counts");
        check(p2.getJSONArray("items").getJSONObject(0).getInt("qty") == 400
                && p2.getJSONArray("items").getJSONObject(1).getInt("qty") == 500, "source order within tied execution dates remains stable");
        JSONObject next = store.periodOverview("2020-12-01", "2020-12-01");
        c = next.getJSONObject("coverage");
        check("awaitingFlows".equals(c.getString("rangeState")) && day.equals(c.getString("lastFlowDay"))
                && "2020-12-01".equals(c.getString("queriedTo")) && c.getInt("flowCount") == 0, "past last booked date is pending despite query coverage");
        JSONObject coach = JournalCoach.localDiagnosis("day", "2020-12-01", next, new JSONArray());
        check("neutral".equals(coach.getString("level")) && !coach.toString().contains("空仓"), "no inference of trades or positions from unpublished rows");
        check(store.journalTrades("2020-12-01", "2020-12-01", 0).getInt("total") == 0, "no detail leaks from previously opened day");
        refresh(store, B, false, "20201204", "20201204", new JSONArray().put(row("2020-12-04", "买入", "777")));
        check("unqueried".equals(store.periodOverview("2020-12-02", "2020-12-02").getJSONObject("coverage").getString("rangeState")),
                "gap between two queried ranges is not covered");
        check("partial".equals(store.periodOverview(day, "2020-12-04").getJSONObject("coverage").getString("rangeState")),
                "partial date range retains only observed totals");
        JSONObject across = store.journalTrades(day, "2020-12-04", 0);
        check(across.getInt("total") == 33 && across.getInt("generation") != p1.getInt("generation")
                && "2020-12-04".equals(across.getJSONArray("items").getJSONObject(0).getString("date"))
                && day.equals(across.getJSONArray("items").getJSONObject(1).getString("date")),
                "refreshed multi-day page uses new generation and descending dates");
        check(store.journalTrades("2020-12-02","2020-12-02",0).getInt("total") == 0, "unqueried day has no rows");
        refresh(store, A, true, "20201130","20201130", new JSONArray().put(row(day, "买入", "12345")));
        JSONObject switched = store.journalTrades(day, day, 0);
        check(switched.getInt("generation") != across.getInt("generation") && switched.getInt("total") == 1
                && switched.getJSONArray("items").getJSONObject(0).getInt("qty") == 12345, "changing accounts invalidates pages for the same date");
        store.useImportedHistory();
        JSONObject notebook = store.journalTrades(day, day, 0);
        check(notebook.getInt("total") == 1 && notebook.getJSONArray("items").getJSONObject(0).getInt("qty") == 100
                && "10:00:00".equals(notebook.getJSONArray("items").getJSONObject(0).getString("time")), "notes are read only after an explicit source switch");
        store.clear();
    }
    private static void verifyStorage(File folder) throws Exception {
        Path broker = new File(folder, "broker.jsonl").toPath();
        byte[] imported = ("{\"count\":1,\"securities\":0,\"warnings\":[]}\n"
                + "[\"2025-01-02\",\"10:15:00\",\"600000\",\"买入\",100,13,0]\n").getBytes(StandardCharsets.UTF_8);
        Files.write(broker, imported);
        MobileHistory store = open(folder);
        JSONObject buy = row("2026-11-12", "买入", "100").put("remark", "private-ledger-note");
        JSONObject sell = row("2026-11-16", "卖出", "100");
        check(TzzbHistory.fill(new JSONObject(sell.toString()).put("valid", JSONObject.NULL).put("future", "")) != null,
                "official default status represents normal returned trades");
        check(TzzbHistory.fill(new JSONObject(sell.toString()).put("valid", false)) == null &&
                TzzbHistory.fill(new JSONObject(buy.toString()).put("future", true)) == null, "invalid and future entries are not actual fills");
        JSONArray initial = new JSONArray().put(sell).put(buy).put(buy).put(row("2026-11-13", "派息", "0"));
        try (TzzbHistory.Batch failed = store.beginTzzb(A, "手工副本", true, "20261101", "20261130")) {
            failed.addPage(initial);
            check(history(store).getString("source").equals(HistoryLedger.BROKER), "interrupted initial sync must not select account");
        }
        refresh(store, A, true, "20261101", "20261130", initial);
        JSONObject first = history(store), state = store.tzzbState("");
        check(first.getString("source").equals(TzzbHistory.MANUAL) && first.getInt("tradeCount") == 3, "cloud source & duplicate fill multiplicity");
        check(first.getInt("fillsMissingTime") == 3 && first.getInt("timedSellThenBuyGroups") == 0, "no fabricated ordering");
        check(first.getJSONObject("realizedPerformance").getJSONObject("all").isNull("netYuan"), "no fabricated realized profit");
        check(state.getInt("flowCount") == 4 && state.getInt("count") == 3 && state.getBoolean("hasImported"), "cash flows retained separately");
        check(store.realizedOverview().getInt("sellFills") == 1 && store.realizedOverview().isNull("netYuan"), "offline review uses selected account");
        Path archive = new File(folder, "tzzb-" + A + ".jsonl").toPath();
        byte[] saved = Files.readAllBytes(archive);
        String cloudText = new String(saved, StandardCharsets.UTF_8);
        check(cloudText.contains("派息") && cloudText.contains("2.33") && !cloudText.contains("secret-must-not-persist"), "field preservation and minimization");
        check(cloudText.contains("private-ledger-note") && !first.toString().contains("private-ledger-note"), "cloud remarks stay local");
        try (TzzbHistory.Batch invalid = store.beginTzzb(A, "变更名称", true, "20261101", "20261130")) {
            invalid.addPage(new JSONArray().put(buy));
            try {
                invalid.addPage(new JSONArray().put(row("2026-12-01", "买入", "100")));
                throw new AssertionError("out-of-window page accepted");
            } catch (ImportIssue expected) { }
            try { invalid.commit(); throw new AssertionError("incomplete range published"); }
            catch (ImportIssue expected) { }
        }
        check(Arrays.equals(saved, Files.readAllBytes(archive)), "mid-page error keeps archive byte-for-byte");
        refresh(store, A, true, "20261101", "20261130", initial);
        check(history(store).getInt("tradeCount") == 3, "refresh is idempotent");
        refresh(store, A, true, "20261115", "20261215", new JSONArray().put(row("2026-11-16", "卖出", "200")));
        refresh(store, A, true, "20261001", "20261031", new JSONArray().put(row("2026-10-15", "买入", "300")));
        state = store.tzzbState(A);
        check(state.getInt("count") == 4 && state.getInt("flowCount") == 5 && state.getJSONArray("ranges").length() == 1, "overlap and contiguous backfill");
        check(state.getString("queriedFrom").equals("20261001") && state.getString("queriedTo").equals("20261215"), "true queried coverage");
        check(state.getString("firstFlowDay").equals("20261015") && state.getString("lastFlowDay").equals("20261116"), "retained and new records determine actual dates");
        check(history(store).getJSONArray("recentTrades").getJSONObject(0).getInt("quantity") == 200, "corrected day replaces prior sells");
        refresh(store, A, true, "20260501", "20260531", new JSONArray());
        check(store.tzzbState(A).getJSONArray("ranges").length() == 2, "disjoint empty month does not cover unqueried gap");
        check(store.tzzbState(A).getString("firstFlowDay").equals("20261015"), "empty earlier query does not move first actual flow");
        saved = Files.readAllBytes(archive);
        try {
            refresh(store, A, true, "20261112", "20261113", new JSONArray());
            throw new AssertionError("empty cloud response deleted local fills in overlapping range");
        } catch (ImportIssue expected) { check(expected.getMessage().contains("云端"), "empty response reason"); }
        check(Arrays.equals(saved, Files.readAllBytes(archive)), "empty overlapping subset preserves entire archive");
        refresh(store, A, true, "20261118", "20261119", new JSONArray());
        check(store.tzzbState(A).getInt("flowCount") == 5, "truly empty interval can be checked again");
        try {
            refresh(store, A, true, "19901219", "20261231", new JSONArray());
            throw new AssertionError("total disappearance replaced active history");
        } catch (ImportIssue expected) { }
        try (TzzbHistory.Batch stale = store.beginTzzb(A, "手工副本", true, "20261101", "20261130")) {
            stale.addPage(initial);
            refresh(store, B, false, "20261101", "20261130", new JSONArray().put(sell));
            try { stale.commit(); throw new AssertionError("stale commit switched account"); }
            catch (ImportIssue expected) { }
        }
        check(history(store).getString("source").equals(TzzbHistory.AUTO) && history(store).getInt("tradeCount") == 1, "independent account storage");
        check(store.tzzbState(A).getInt("count") == 4 && !store.tzzbState(A).getBoolean("active"), "unselected account archive survives");
        check(history(open(folder)).getString("source").equals(TzzbHistory.AUTO), "source persists across restart");
        store.useImportedHistory();
        check(Arrays.equals(imported, Files.readAllBytes(broker)) && history(store).getString("source").equals(HistoryLedger.BROKER), "original imported file restored intact");
        check(store.tzzbState("").getString("activeKey").equals(B) && !store.tzzbState("").getBoolean("active"), "remembers inactive last sync");
        store.clear();
        check(folder.list().length == 0 && !store.hasHistory(), "clear local history removes all account archives");
    }
}
