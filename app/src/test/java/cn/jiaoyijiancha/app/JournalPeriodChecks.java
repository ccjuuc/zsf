package cn.jiaoyijiancha.app;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

public final class JournalPeriodChecks {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    public static void main(String[] args) throws Exception {
        // 1. Shanghai calendar date conversion across UTC midnight boundaries
        check("2026-12-01".equals(DecisionJournal.shanghaiDate("2026-11-30T16:30:00Z")),
                "UTC 16:30 converts to next day 00:30 in Asia/Shanghai");
        check("2026-11-30".equals(DecisionJournal.shanghaiDate("2026-11-30T15:59:59+08:00")),
                "+08:00 timestamp retains Shanghai date");
        check("".equals(DecisionJournal.shanghaiDate("")), "empty stamp");

        // 2. MobileHistory.periodOverview filters broker realized P&L and trade activity by day/week/month/all
        File dir = Files.createTempDirectory("journal-period-check-").toFile();
        try {
            File broker = new File(dir, "broker.jsonl");
            JSONObject audit = new JSONObject().put("version", 1).put("reversals", 0)
                    .put("currencyExcluded", 0).put("ambiguousFills", false).put("conflictingEvidence", false)
                    .put("all", new JSONObject());
            JSONObject header = new JSONObject().put("count", 3).put("warnings", new JSONArray())
                    .put("securities", 0).put("realizedAudit", audit);
            JSONArray r1 = new JSONArray().put("2026-11-24").put("10:00:00").put("600036").put("买入").put(1000).put(35.0).put("1");
            JSONArray r2 = new JSONArray().put("2026-11-26").put("14:00:00").put("600036").put("卖出").put(1000).put(36.5).put("2")
                    .put(RealizedPerformance.evidence("1480.50", "", "", "", ""));
            JSONArray r3 = new JSONArray().put("2026-12-01").put("10:30:00").put("000001").put("卖出").put(500).put(11.0).put("3")
                    .put(RealizedPerformance.evidence("-210.00", "", "", "", ""));
            String content = header + "\n" + r1 + "\n" + r2 + "\n" + r3 + "\n";
            Files.write(broker.toPath(), content.getBytes(StandardCharsets.UTF_8));

            MobileHistory history = new MobileHistory(null, dir, (from, to) -> {
                if (to.exists()) to.delete();
                if (!from.renameTo(to)) throw new RuntimeException("rename failed");
            });

            // Day slice: 2026-12-01 only
            JSONObject dec1 = history.periodOverview("2026-12-01", "2026-12-01");
            check(dec1.getInt("sellFills") == 1 && dec1.getInt("coveredFills") == 1
                    && Math.abs(dec1.getDouble("netYuan") - (-210.0)) < 1e-6, "single-day realized P&L");
            check(dec1.getJSONObject("activity").getInt("buyFills") == 0
                    && dec1.getJSONObject("activity").getInt("sellFills") == 1
                    && dec1.getJSONObject("activity").getDouble("sellYuan") == 5500.0, "single-day activity");

            // Month slice: November 2026 only
            JSONObject nov = history.periodOverview("2026-11-01", "2026-11-30");
            check(nov.getInt("sellFills") == 1 && Math.abs(nov.getDouble("netYuan") - 1480.50) < 1e-6,
                    "November realized P&L");
            check(nov.getJSONObject("activity").getInt("buyFills") == 1
                    && nov.getJSONObject("activity").getInt("sellFills") == 1
                    && nov.getJSONObject("activity").getInt("tradingDays") == 2, "November activity");

            // All history
            JSONObject all = history.periodOverview("", "");
            check(all.getInt("sellFills") == 2 && Math.abs(all.getDouble("netYuan") - 1270.50) < 1e-6
                    && all.getJSONObject("activity").getInt("stockCount") == 2, "full-history realized P&L & stock count");
            JSONObject allBeh = all.getJSONObject("behavior");
            check(Math.abs(allBeh.getDouble("profitFactor") - (1480.50 / 210.0)) < 0.02
                    && Math.abs(allBeh.getDouble("expectancyYuan") - 635.25) < 0.02
                    && Math.abs(allBeh.getDouble("winRatePct") - 50.0) < 0.1,
                    "TradeZella profit factor, expectancy and win rate computed");
            all.getJSONArray("trades").remove(0);
            check(history.periodOverview("", "").getJSONArray("trades").length() == 3,
                    "a caller cannot mutate the cached period snapshot");

            // 3. TzzbPerformance daily series & TzzbHabits dated episodes
            JSONArray navs = new JSONArray()
                    .put(new JSONObject().put("time", "20261127").put("totalNetValueIndex", 1.00).put("dailyProfitLoss", 100))
                    .put(new JSONObject().put("time", "20261130").put("totalNetValueIndex", 1.02).put("dailyProfitLoss", 200));
            JSONObject tzzb = TzzbPerformance.summarize(new JSONObject().put("netValueTrend", navs), null, "20261127", "20261130");
            check(tzzb.getJSONArray("daily").length() == 2
                    && "2026-11-30".equals(tzzb.getJSONArray("daily").getJSONObject(1).getString("date")),
                    "TZZB daily series preserved for period slicing");

            // 4. Behavioral flags (down-add, same-day T, rebuy higher) & JournalCoach local + AI schema
            File dir2 = Files.createTempDirectory("journal-coach-check-").toFile();
            try {
                File b2 = new File(dir2, "broker.jsonl");
                JSONObject h2 = new JSONObject().put("count", 4).put("warnings", new JSONArray())
                        .put("securities", 0).put("realizedAudit", audit);
                JSONArray f1 = new JSONArray().put("2026-12-01").put("09:40:00").put("600519").put("买入").put(100).put(1500.0).put("10");
                JSONArray f2 = new JSONArray().put("2026-12-01").put("10:20:00").put("600519").put("买入").put(100).put(1450.0).put("11"); // down-add < 0.98
                JSONArray f3 = new JSONArray().put("2026-12-01").put("13:15:00").put("600519").put("卖出").put(200).put(1460.0).put("12"); // same-day T
                JSONArray f4 = new JSONArray().put("2026-12-01").put("14:30:00").put("600519").put("买入").put(100).put(1490.0).put("13"); // rebuy higher
                Files.write(b2.toPath(), (h2 + "\n" + f1 + "\n" + f2 + "\n" + f3 + "\n" + f4 + "\n").getBytes(StandardCharsets.UTF_8));
                MobileHistory mh2 = new MobileHistory(null, dir2, (from, to) -> from.renameTo(to));
                JSONObject dayOv = mh2.periodOverview("2026-12-01", "2026-12-01");
                JSONObject beh = dayOv.getJSONObject("behavior");
                check(beh.getInt("sameDayRoundTrips") == 1 && beh.getInt("downAddCount") == 1
                        && beh.getInt("rebuyHigherCount") == 1 && beh.getInt("maxDailyFills") == 4,
                        "behavioral trade patterns detected");

                JSONArray decs = new JSONArray().put(new JSONObject()
                        .put("code", "600519").put("execution", "已成交")
                        .put("strategy", new JSONObject().put("decision", "本次暂缓买入").put("shares", 0)));
                JSONObject coach = JournalCoach.localDiagnosis("day", "2026-12-01", dayOv, decs);
                check("alert".equals(coach.getString("level")) && "本日".equals(coach.getString("scope"))
                        && coach.getJSONArray("findings").toString().contains("逆纪律成交")
                        && coach.getJSONArray("corrections").toString().contains("亏损加仓"),
                        "local coach pinpoints rule violation and averaging down");
                // Full-period decisionSummary prevents 15-item pagination from hiding older rule violations
                JSONObject fullSummary = new JSONObject().put("total", 20).put("ignoredHold", 2)
                        .put("disciplinedSkip", 14).put("executedOk", 4).put("pendingCount", 0)
                        .put("ignoredCodes", new JSONArray().put("300059").put("002594"));
                JSONObject unpagedCoach = JournalCoach.localDiagnosis("month", "2026-12", null, new JSONArray(), fullSummary);
                check("alert".equals(unpagedCoach.getString("level"))
                        && unpagedCoach.getJSONObject("metrics").getInt("disciplinePct") == 88
                        && unpagedCoach.getJSONObject("metrics").getInt("judgedCount") == 16
                        && unpagedCoach.getJSONArray("findings").toString().contains("300059"),
                        "legacy aggregate retains holds beyond page 1 but cannot certify four positive fills");
                JSONObject receipt = new JSONObject().put("side", "买入").put("quantity", 1000).put("execution", "已成交")
                        .put("strategy", new JSONObject().put("shares", 100).put("buyReady", true));
                check("unverifiedExecution".equals(DecisionJournal.executionCheck(receipt)), "filled label alone does not verify size");
                receipt.put("fillShares", 1000);
                check("overLimit".equals(DecisionJournal.executionCheck(receipt)), "oversize is verified even with timing unknown");
                receipt.put("execution", "部分成交").put("fillShares", 80);
                check("unverifiedExecution".equals(DecisionJournal.executionCheck(receipt)), "partial fill size alone cannot verify timing");
                receipt.put("fillTiming", "confirmed");
                check("executedOk".equals(DecisionJournal.executionCheck(receipt)), "actual 80 within confirmed limit 100 and valid timing");
                receipt.put("fillTiming", "miss");
                check("invalidTiming".equals(DecisionJournal.executionCheck(receipt)), "valid size outside original timing");
                receipt.getJSONObject("strategy").remove("shares");
                receipt.getJSONObject("strategy").put("upperBoundShares", 100);
                receipt.put("fillTiming", "confirmed");
                check("unverifiedExecution".equals(DecisionJournal.executionCheck(receipt)), "theoretical cap alone cannot authorize a trade");
                JSONObject unknownCoach = JournalCoach.localDiagnosis("day", "day",
                        new JSONObject().put("activity", new JSONObject().put("buyFills", 2))
                                .put("behavior", new JSONObject().put("uncertainSequenceDays", 1)), new JSONArray().put(receipt));
                check("neutral".equals(unknownCoach.getString("level")) && unknownCoach.getJSONObject("metrics").isNull("disciplinePct")
                        && unknownCoach.getJSONArray("findings").toString().contains("先后待核"), "unverified records do not imply good discipline");
                fullSummary.put("unverifiedExecution", 1).put("overLimit", 2).put("invalidTiming", 1).put("total", 24);
                JSONObject receiptSummary = JournalCoach.localDiagnosis("month", "", null, new JSONArray(), fullSummary);
                check(receiptSummary.getJSONObject("metrics").getInt("disciplinePct") == 78
                        && receiptSummary.getJSONObject("metrics").getInt("judgedCount") == 23,
                        "full-period verified, oversize and mistimed counts beyond first page");

                JSONObject reqBody = JournalCoach.body(new JSONObject().put("periodMode", "day"), PhoneAdvice.STANDARD_MODEL);
                check(!reqBody.getBoolean("store"), "JournalCoach enforces store=false");
                JSONObject fakeReply = new JSONObject().put("status", "completed").put("output", new JSONArray()
                        .put(new JSONObject().put("type", "message").put("content", new JSONArray()
                                .put(new JSONObject().put("type", "output_text").put("text", new JSONObject()
                                        .put("headline", "当日频繁做T且违纪追买")
                                        .put("diagnosis", "600519同日四次进出并逆势补仓")
                                        .put("corrections", new JSONArray().put("跌破5日低点直接止损").put("单日最多开仓1次"))
                                        .put("nextRule", "红灯信号一律0股观望").toString())))));
                JSONObject parsed = JournalCoach.parse(fakeReply);
                check(parsed.getJSONArray("corrections").length() == 2
                        && parsed.getString("nextRule").contains("0股"), "JournalCoach strict response parsed");

                // 5. Edgewonk Tiltmeter (3-loss streak + revenge buy) & TraderSync early-morning slot leak
                File b3 = new File(dir2, "broker.jsonl");
                JSONObject h3 = new JSONObject().put("count", 4).put("warnings", new JSONArray())
                        .put("securities", 0).put("realizedAudit", audit);
                JSONArray s1 = new JSONArray().put("2026-12-02").put("09:35:00").put("000001").put("卖出").put(1000).put(10.0).put("21")
                        .put(RealizedPerformance.evidence("-300.00", "", "", "", ""));
                JSONArray s2 = new JSONArray().put("2026-12-02").put("09:45:00").put("000002").put("卖出").put(1000).put(10.0).put("22")
                        .put(RealizedPerformance.evidence("-250.00", "", "", "", ""));
                JSONArray s3 = new JSONArray().put("2026-12-02").put("09:55:00").put("000003").put("卖出").put(1000).put(10.0).put("23")
                        .put(RealizedPerformance.evidence("-400.00", "", "", "", ""));
                JSONArray revBuy = new JSONArray().put("2026-12-02").put("10:05:00").put("000004").put("买入").put(2000).put(10.0).put("24");
                Files.write(b3.toPath(), (h3 + "\n" + s1 + "\n" + s2 + "\n" + s3 + "\n" + revBuy + "\n").getBytes(StandardCharsets.UTF_8));
                JSONObject tiltOv = mh2.periodOverview("2026-12-02", "2026-12-02");
                JSONObject tiltBeh = tiltOv.getJSONObject("behavior");
                check(tiltBeh.getInt("currentLossStreak") == 3 && tiltBeh.getInt("maxLossStreak") == 3
                        && tiltBeh.getInt("revengeBuyCount") == 1, "loss streak and revenge buy detected");
                check(tiltBeh.getJSONObject("timeSlots").getJSONObject("open").getInt("losses") == 3,
                        "TraderSync morning slot losses bucketed");
                JSONArray tiltDecs = new JSONArray()
                        .put(new JSONObject().put("code", "000004").put("execution", "未成交")
                                .put("strategy", new JSONObject().put("decision", "暂缓").put("shares", 0)));
                JSONObject tiltCoach = JournalCoach.localDiagnosis("day", "2026-12-02", tiltOv, tiltDecs);
                JSONObject m = tiltCoach.getJSONObject("metrics");
                check("tilt".equals(m.getString("tiltState")) && m.getInt("disciplinePct") == 100
                        && "早盘 09:30-10:00".equals(m.getString("worstSlot"))
                        && tiltCoach.getJSONArray("corrections").toString().contains("连亏熔断")
                        && tiltCoach.getJSONArray("corrections").toString().contains("早盘冲动"),
                        "Edgewonk tiltmeter, disciplinePct and morning leak rules triggered");
                // A replaced ledger must invalidate a cached range. All fills tied on the
                // same timestamp retain the original order even at the 40-row display limit.
                mh2.clear();
                StringBuilder tied = new StringBuilder(h3.put("count", 46).toString()).append('\n');
                for (int i = 0; i < 46; i++) {
                    JSONArray fill = new JSONArray().put(i == 10 ? "2026-12-01" : "2026-12-02")
                            .put("09:35:00").put("000001").put("买入").put(i + 1).put(10.0).put(i);
                    tied.append(fill).append('\n');
                }
                Files.write(b3.toPath(), tied.toString().getBytes(StandardCharsets.UTF_8));
                JSONObject newest = mh2.periodOverview("2026-12-02", "2026-12-02");
                JSONArray sample = newest.getJSONArray("trades");
                check(newest.getJSONObject("activity").getInt("buyFills") == 45 && sample.length() == 40
                        && sample.getJSONObject(0).getInt("qty") == 1 && sample.getJSONObject(39).getInt("qty") == 41,
                        "data replacement invalidates cached period and sample order remains stable");
                Thread.currentThread().interrupt();
                try {
                    mh2.periodOverview("2026-12-02", "2026-12-02");
                    throw new AssertionError("an obsolete read was not cancelled");
                } catch (InterruptedException expected) { /* no scan or partial result */ }
                finally { Thread.interrupted(); }
            } finally {
                for (File f : dir2.listFiles()) Files.deleteIfExists(f.toPath());
                Files.deleteIfExists(dir2.toPath());
            }
        } finally {
            for (File f : dir.listFiles()) Files.deleteIfExists(f.toPath());
            Files.deleteIfExists(dir.toPath());
        }
        System.out.println("JournalPeriodChecks passed");
    }
}
