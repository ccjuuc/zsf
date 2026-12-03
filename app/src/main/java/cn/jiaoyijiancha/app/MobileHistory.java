package cn.jiaoyijiancha.app;

import android.content.Context;
import android.net.Uri;
import android.system.Os;
import java.io.*;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Atomic import of broker and notebook slots into private normalized line files. */
public final class MobileHistory {
    static final Object COMMIT = new Object();
    static int generation;
    private final Context app;
    private final File directory, broker, notes;
    private final TzzbHistory cloud;
    private int periodGeneration = -1;
    private String periodFrom, periodTo, periodAsOf, periodResult;
    private List<String[]> periodTrades = Collections.emptyList();
    public MobileHistory(Context context) {
        this(context.getApplicationContext(), new File(context.getNoBackupFilesDir(), "history"),
                (from, to) -> Os.rename(from.getAbsolutePath(), to.getAbsolutePath()));
    }
    MobileHistory(Context app, File directory, TzzbHistory.Replace replace) {
        this.app = app;
        this.directory = directory;
        cloud = new TzzbHistory(directory, replace);
        broker = new File(directory, "broker.jsonl");
        notes = new File(directory, "notebook.jsonl");
    }
    TzzbHistory.Batch beginTzzb(String key, String label, boolean manual, String startDay, String endDay) throws Exception {
        synchronized (COMMIT) { return cloud.begin(key, label, manual, startDay, endDay); }
    }
    JSONObject tzzbState(String key) throws Exception {
        synchronized (COMMIT) {
            return cloud.state(key).put("hasImported", header(broker).optInt("count") > 0 || header(notes).optInt("count") > 0);
        }
    }

    JSONObject recoverAttribution(String key,String revision,JSONObject habits) throws Exception {
        final BufferedReader input;
        final int epoch;
        synchronized (COMMIT) {
            JSONObject state=cloud.state(key);
            JSONArray ranges=state.optJSONArray("ranges");
            if (!state.optBoolean("active") || !key.equals(state.optString("activeKey")) || revision.isEmpty() ||
                    !revision.equals(state.optString("revision")) || ranges==null || ranges.length()!=1 ||
                    !state.optString("queriedTo").equals(habits.optString("through")) ||
                    !state.optString("queriedFrom").equals(habits.optString("queriedFrom")) ||
                    !state.optString("firstFlowDay").equals(habits.optString("firstFlowDay"))) return null;
            epoch=generation;
            input=reader(cloud.activeFile(broker));
        }
        try (BufferedReader rows=input) {
            JSONObject header=readHeader(rows);
            if (header.getInt("count")!=habits.optInt("totalFills",-1) || header.getInt("flowCount")!=habits.optInt("flowCount",-1)) return null;
            JSONObject recovered=TzzbHabits.recover(rows,habits);
            synchronized (COMMIT) { return generation==epoch ? recovered : null; }
        }
    }
    JSONObject habits(String expectedKey, JSONObject positionSnapshot, String through) throws Exception {
        final BufferedReader input;
        final int observedGeneration;
        synchronized (COMMIT) {
            JSONObject state=cloud.state(expectedKey);
            if (expectedKey==null || expectedKey.isEmpty() || !expectedKey.equals(state.optString("activeKey"))
                    || !state.optBoolean("active")) return TzzbHabits.unavailable("请先同步并选中要复盘的账本。");
            JSONArray ranges=state.optJSONArray("ranges");
            if (ranges==null || ranges.length()!=1 || !state.optString("queriedTo").equals(through))
                return TzzbHabits.unavailable("需要补齐连续日期的账本流水，并更新至持仓快照当天。");
            observedGeneration=generation;
            input=reader(cloud.activeFile(broker));
        }
        try (BufferedReader rows=input) {
            JSONObject header=readHeader(rows);
            JSONObject result=TzzbHabits.summarize(rows, positionSnapshot, through);
            if ("ready".equals(result.optString("state")) && (header.optInt("flowCount")!=result.optInt("flowCount")
                    || header.optInt("count")!=result.optInt("totalFills")))
                return TzzbHabits.unavailable("本机流水笔数与账本摘要不符，请重新同步。");
            if ("ready".equals(result.optString("state")))
                result.put("queriedFrom",header.optString("queriedFrom")).put("firstFlowDay",header.optString("firstFlowDay"));
            if (!"19901219".equals(header.optString("queriedFrom"))) {
                result.remove("transferCandidates");
                JSONObject all=result.optJSONObject("all");
                if (all!=null && all.optInt("rounds")==0) return TzzbHabits.unavailable("请补齐完整历史后复核证券入账。");
            }
            synchronized (COMMIT) {
                return generation==observedGeneration ? result : TzzbHabits.unavailable("账本已变化，请刷新复盘。");
            }
        }
    }
    void useImportedHistory() throws Exception {
        synchronized (COMMIT) {
            if (header(broker).optInt("count") == 0 && header(notes).optInt("count") == 0)
                throw new ImportIssue("请先导入成交文件。");
            cloud.useImported();
            generation++;
        }
    }
    public void importFile(Uri uri) throws Exception {
        if (uri == null || !"content".equals(uri.getScheme()))
            throw new ImportIssue("请选择系统文件选择器提供的文件。");
        int before;
        synchronized (COMMIT) {
            before = generation;
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new ImportIssue("手机本地存储不可用。");
        File raw = File.createTempFile("incoming-", ".tmp", app.getCacheDir()), staged = null;
        try {
            byte[] prefix = new byte[16];
            int prefixLength = 0;
            try (InputStream in = app.getContentResolver().openInputStream(uri);
                    FileOutputStream dst = new FileOutputStream(raw)) {
                if (in == null)
                    throw new ImportIssue("文件暂时不可读取，请重新选择。");
                byte[] buf = new byte[16384];
                int length = 0, n;
                while ((n = in.read(buf)) != -1) {
                    length += n;
                    if (length > 64 * 1024 * 1024)
                        throw new ImportIssue("文件超过 64 MB，请选择较小备份或缩小成交日期范围。");
                    int copy = Math.min(prefix.length - prefixLength, n);
                    System.arraycopy(buf, 0, prefix, prefixLength, copy);
                    prefixLength += copy;
                    dst.write(buf, 0, n);
                }
            }
            if (prefixLength < 2)
                throw new ImportIssue("文件为空或不完整，请重新选择。");
            boolean db = new String(prefix, "US-ASCII").startsWith("SQLite format 3\0");
            HistoryLedger ledger =
                    db ? NotebookHistoryReader.read(raw) : BrokerHistoryReader.read(raw, prefix);
            if (db && ledger.rows.length() == 0 && ledger.plans.length() == 0)
                throw new ImportIssue("该备份没有可用的 A 股交易或个股笔记。");
            staged = File.createTempFile("validated-", ".tmp", directory);
            JSONObject header = new JSONObject()
                                        .put("count", ledger.rows.length())
                                        .put("warnings", ledger.warnings)
                                        .put("securities", ledger.plans.length());
            if (!db) header.put("realizedAudit", ledger.performanceAudit);
            try (FileOutputStream fd = new FileOutputStream(staged);
                    BufferedWriter out = new BufferedWriter(new OutputStreamWriter(fd, "UTF-8"))) {
                line(out, header.toString());
                for (int i = 0; i < ledger.rows.length(); i++)
                    line(out, ledger.rows.getJSONArray(i).toString());
                Iterator<String> it = ledger.plans.keys();
                while (it.hasNext()) line(out, ledger.plans.getJSONObject(it.next()).toString());
                out.flush();
                fd.getFD().sync();
            }
            synchronized (COMMIT) {
                if (generation != before)
                    throw new ImportIssue("导入期间本机历史发生变化，请重新选择文件。");
                Os.rename(staged.getAbsolutePath(), (db ? notes : broker).getAbsolutePath());
                generation++;
            }
        } catch (ImportIssue e) {
            throw e;
        } catch (Exception e) {
            throw new ImportIssue(
                    "无法读取这个文件。请选择完整的券商成交明细或股票笔记 SQLite 备份，再试一次。");
        } finally {
            raw.delete();
            // Opening a user-exported SQLite file may create SQLite sidecars.
            for (String suffix : new String[] {"-shm", "-wal", "-journal"})
                new File(raw.getPath() + suffix).delete();
            if (staged != null)
                staged.delete();
        }
    }
    private static void line(BufferedWriter w, String s) throws IOException {
        w.write(s);
        w.newLine();
    }
    private static BufferedReader reader(File f) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
    }
    private static JSONObject header(File f) throws Exception {
        if (!f.exists())
            return new JSONObject();
        try (BufferedReader br = reader(f)) {
            return readHeader(br);
        }
    }
    private static JSONObject readHeader(BufferedReader br) throws Exception {
        JSONObject h = new JSONObject(br.readLine());
        if (h.getInt("count") < 0 || h.getInt("securities") < 0 || h.optJSONArray("warnings") == null)
            throw new ImportIssue("本机历史文件头不完整，请重新导入。");
        return h;
    }
    public boolean hasHistory() {
        synchronized (COMMIT) {
            try {
                File trades = cloud.activeFile(broker);
                return trades.exists() ? header(trades).optInt("count") > 0 : header(notes).optInt("count") > 0;
            } catch (Exception e) { return false; }
        }
    }
    /** Reads the small import header for the offline journal. Older ledgers never stored tax/cost fields. */
    public JSONObject realizedOverview() throws Exception {
        synchronized (COMMIT) {
            try {
                JSONObject b = header(cloud.activeFile(broker));
                if (b.optBoolean("tzzb")) {
                    RealizedPerformance.Totals totals = new RealizedPerformance.Totals();
                    totals.sells = b.getInt("sellFills");
                    return totals.json(TzzbHistory.PROFIT_BASIS);
                }
                if (b.optInt("count") > 0) {
                    JSONObject audit = b.optJSONObject("realizedAudit");
                    if (audit != null && audit.optInt("version") == 1 && audit.optJSONObject("all") != null)
                        return audit.getJSONObject("all");
                    return RealizedPerformance.unknownOverview(RealizedPerformance.LEGACY);
                }
                if (header(notes).optInt("count") > 0)
                    return RealizedPerformance.unknownOverview(RealizedPerformance.MANUAL);
            } catch (Exception e) {
                return RealizedPerformance.unknownOverview("本机历史无法读取，请重新导入。");
            }
            return null;
        }
    }

    /** Must hold COMMIT. An active cloud account may legitimately contain no A-share fills. */
    private File periodSource() throws Exception {
        File source = cloud.activeFile(broker);
        if (!source.equals(broker) || header(broker).optInt("count") > 0) return source;
        return header(notes).optInt("count") > 0 ? notes : null;
    }

    /** Computes realized P&L and buy/sell activity within [fromDay, toDay] (inclusive yyyy-MM-dd, or empty for all). */
    public JSONObject periodOverview(String fromRaw, String toRaw) throws Exception {
        String from = fromRaw != null && fromRaw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") ? fromRaw : "";
        String to = toRaw != null && toRaw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") ? toRaw : "";
        if (!from.isEmpty() && !to.isEmpty() && from.compareTo(to) > 0) return null;
        try {
            final BufferedReader snapshot;
            final boolean useBroker;
            final int version;
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
            fmt.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
            String today = fmt.format(new Date());
            synchronized (COMMIT) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (periodGeneration == generation && from.equals(periodFrom) && to.equals(periodTo) && today.equals(periodAsOf))
                    return new JSONObject(periodResult);
                File source = periodSource();
                if (source == null) return null;
                useBroker = !source.equals(notes);
                snapshot = reader(source);
                version = generation;
            }
            // Imports replace files atomically. Keep the opened version while scanning, without
            // blocking header/status reads or a different account's commit.
            try (BufferedReader br = snapshot) {
                JSONObject h = readHeader(br);
                boolean isTzzb = useBroker && h.optBoolean("tzzb");
                JSONObject audit = useBroker && !isTzzb ? h.optJSONObject("realizedAudit") : null;
                boolean verifiedBroker = useBroker && !isTzzb && RealizedPerformance.verified(audit);
                String basis = isTzzb ? TzzbHistory.PROFIT_BASIS
                        : useBroker ? RealizedPerformance.basis(true, audit)
                        : RealizedPerformance.MANUAL;
                boolean legacyOrReversal = useBroker && !isTzzb && (audit == null || audit.optInt("version") != 1 || audit.optInt("reversals") > 0);
                RealizedPerformance.Totals totals = new RealizedPerformance.Totals();
                int buyFills = 0, sellFills = 0;
                int rawRows = 0, periodFlows = 0, repos = 0, dividends = 0;
                java.math.BigDecimal buyYuan = java.math.BigDecimal.ZERO, sellYuan = java.math.BigDecimal.ZERO;
                Set<String> codes = new HashSet<>(), days = new HashSet<>();
                Map<String, Integer> fillsPerDay = new HashMap<>();
                Map<String, Set<String>> sidesPerDayStock = new HashMap<>();
                List<String[]> rawChrono = new ArrayList<>();
                List<String[]> sequenceRows = new ArrayList<>();
                Map<String,TreeSet<String>> positionChanges = new HashMap<>();
                String line;
                while ((line = br.readLine()) != null) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    JSONArray fill = null;
                    String stockName = "";
                    if (isTzzb) {
                        JSONObject raw = new JSONObject(line);
                        rawRows++;
                        String booked = JournalCoverage.day(raw.getString("entryDate"));
                        if (!to.isEmpty() && booked.compareTo(to) > 0) continue;
                        boolean inPeriod = from.isEmpty() || booked.compareTo(from) >= 0;
                        if (inPeriod) periodFlows++;
                        fill = TzzbHistory.fill(raw);
                        if (fill != null && !raw.isNull("stockName")) stockName = raw.optString("stockName");
                        if (fill == null) {
                            String op = raw.optString("opName").trim();
                            String symbol = raw.optString("stockCode").trim();
                            if ("派息".equals(op) || "红利入账".equals(op) || "股息入账".equals(op)) {
                                if (inPeriod) dividends++;
                            } else if (JournalCoverage.repoFlow(symbol, op)) {
                                if (inPeriod) repos++;
                            } else if (!HistoryLedger.exchange(symbol).isEmpty() && !op.contains("税") && !op.contains("利息")) {
                                // Unreconciled transfers, allotments or reversals break this stock's inventory evidence.
                                if (!positionChanges.containsKey(symbol)) positionChanges.put(symbol,new TreeSet<>());
                                positionChanges.get(symbol).add(booked);
                            }
                        }
                    } else if (line.startsWith("[")) {
                        fill = new JSONArray(line);
                    }
                    if (fill == null || fill.length() < 6) continue;
                    String day = fill.optString(0);
                    if (!to.isEmpty() && day.compareTo(to) > 0) continue;
                    String time = fill.optString(1), code = fill.optString(2), side = fill.optString(3);
                    long qty = fill.optLong(4);
                    double price = fill.optDouble(5);
                    if (!"买入".equals(side) && !"卖出".equals(side)) continue;
                    String[] trade = {day,time,code,side,String.valueOf(price),String.valueOf(qty),
                            verifiedSellNet(fill,!legacyOrReversal && verifiedBroker),stockName,JournalSequence.clock(time)};
                    sequenceRows.add(trade);
                    if (!from.isEmpty() && day.compareTo(from) < 0) continue;
                    rawChrono.add(trade);
                    java.math.BigDecimal amt = qty > 0 && price > 0 && !Double.isInfinite(price)
                            ? java.math.BigDecimal.valueOf(price).multiply(java.math.BigDecimal.valueOf(qty))
                            : java.math.BigDecimal.ZERO;
                    fillsPerDay.put(day, (fillsPerDay.containsKey(day) ? fillsPerDay.get(day) : 0) + 1);
                    String dk = day + "|" + code;
                    if (!sidesPerDayStock.containsKey(dk)) sidesPerDayStock.put(dk, new HashSet<>());
                    sidesPerDayStock.get(dk).add(side);
                    if ("买入".equals(side)) {
                        buyFills++;
                        buyYuan = buyYuan.add(amt);
                        codes.add(code);
                        days.add(day);
                    } else if ("卖出".equals(side)) {
                        sellFills++;
                        sellYuan = sellYuan.add(amt);
                        codes.add(code);
                        days.add(day);
                        if (!legacyOrReversal && useBroker) totals.accept(fill, verifiedBroker);
                    }
                }
                if (isTzzb && rawRows != h.getInt("flowCount"))
                    throw new ImportIssue("本地账本流水不完整，请重新同步。");
                Collections.sort(sequenceRows, MobileHistory::compareTradeTime);
                TreeSet<String> starts = new TreeSet<>();
                JSONArray ranges = isTzzb ? h.optJSONArray("ranges") : null;
                for (int i=0; ranges!=null && i<ranges.length(); i++) starts.add(JournalCoverage.day(ranges.getJSONArray(i).getString(0)));
                JournalSequence sequence = JournalSequence.read(sequenceRows,from,starts,positionChanges);
                int sameDayT = 0, maxDaily = 0;
                SlotAgg openSlot = new SlotAgg(), midSlot = new SlotAgg(), closeSlot = new SlotAgg();
                for (int count : fillsPerDay.values()) if (count > maxDaily) maxDaily = count;
                for (Set<String> sides : sidesPerDayStock.values()) if (sides.size() >= 2) sameDayT++;
                for (String[] r : rawChrono) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    SlotAgg slot = pickSlot(r[8],openSlot,midSlot,closeSlot);
                    if (slot != null) slot.record(r[6]);
                }
                JSONObject out = legacyOrReversal || !useBroker
                        ? RealizedPerformance.unknownOverview(basis)
                        : totals.json(basis);
                if (isTzzb) out.put("sellFills", sellFills).put("uncoveredFills", sellFills);
                int covered = out.optInt("coveredFills", 0);
                double gp = out.optDouble("grossProfitYuan", 0), gl = out.optDouble("grossLossYuan", 0);
                Object profitFactor = covered > 0 && gl > 1e-6 ? round2(gp / gl) : JSONObject.NULL;
                Object expectancyYuan = covered > 0 && !out.isNull("netYuan")
                        ? round2(out.optDouble("netYuan", 0) / covered) : JSONObject.NULL;
                Object winRatePct = covered > 0
                        ? Math.round(out.optInt("winningFills", 0) * 1000.0 / covered) / 10.0 : JSONObject.NULL;
                JSONObject timeSlots = new JSONObject()
                        .put("open", openSlot.json("早盘 09:30-10:00"))
                        .put("mid", midSlot.json("盘中 10:00-14:30"))
                        .put("close", closeSlot.json("尾盘 14:30-15:00"));
                out.put("coverage", isTzzb
                        ? JournalCoverage.ledger(h, from, to, today, periodFlows, repos, dividends, buyFills + sellFills)
                        : JournalCoverage.imported(useBroker));
                out.put("activity", new JSONObject()
                        .put("source", isTzzb ? h.optString("source", "同花顺投资账本")
                                : useBroker ? HistoryLedger.BROKER : HistoryLedger.NOTES)
                        .put("buyFills", buyFills)
                        .put("sellFills", sellFills)
                        .put("buyYuan", buyYuan.setScale(2, java.math.RoundingMode.HALF_UP).doubleValue())
                        .put("sellYuan", sellYuan.setScale(2, java.math.RoundingMode.HALF_UP).doubleValue())
                        .put("stockCount", codes.size())
                        .put("tradingDays", days.size()))
                        .put("behavior", new JSONObject()
                                .put("sameDayRoundTrips", sameDayT)
                                .put("rebuyHigherCount", sequence.rebuys.size())
                                .put("downAddCount", sequence.downAdds.size())
                                .put("uncertainSequenceDays", sequence.uncertainDays)
                                .put("maxDailyFills", maxDaily)
                                .put("currentLossStreak", sequence.currentLossStreak)
                                .put("maxLossStreak", sequence.maxLossStreak)
                                .put("revengeBuyCount", sequence.revengeBuys)
                                .put("profitFactor", profitFactor)
                                .put("expectancyYuan", expectancyYuan)
                                .put("winRatePct", winRatePct)
                                .put("timeSlots", timeSlots))
                        .put("generation", version);
                // Stable ordering retains distinct source rows with the same (or unknown) time.
                Collections.sort(rawChrono, (a,b) -> compareTradeTime(b,a));
                out.put("trades", tradeRows(rawChrono, 0, 40, false));
                synchronized (COMMIT) {
                    if (generation != version)
                        return RealizedPerformance.unknownOverview("账本已变化，请刷新复盘。");
                    periodGeneration = version;
                    periodFrom = from;
                    periodTo = to;
                    periodAsOf = today;
                    periodTrades = rawChrono;
                    periodResult = out.toString();
                }
                return out;
            }
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            return RealizedPerformance.unknownOverview("本机历史无法读取，请重新导入。");
        }
    }

    private static int compareTradeTime(String[] a, String[] b) {
        int day = a[0].compareTo(b[0]);
        return day == 0 ? a[8].compareTo(b[8]) : day;
    }

    private static JSONArray tradeRows(List<String[]> newest, int offset, int count, boolean detail) throws Exception {
        JSONArray result = new JSONArray();
        for (int i = offset; i < newest.size() && result.length() < count; i++) {
            String[] r = newest.get(i);
            JSONObject trade = new JSONObject().put("date", r[0]).put("time", r[1]).put("code", r[2])
                    .put("side", r[3]).put("price", Double.parseDouble(r[4])).put("qty", Long.parseLong(r[5]));
            if (!r[6].isEmpty()) trade.put("netYuan", r[6]);
            if (detail) {
                if (!r[7].isEmpty()) trade.put("name", r[7]);
                trade.put("amountYuan", new java.math.BigDecimal(r[4]).multiply(new java.math.BigDecimal(r[5])).doubleValue());
            }
            result.put(trade);
        }
        return result;
    }

    JSONObject journalTrades(String from, String to, int offset) throws Exception {
        if (offset < 0 || from == null || to == null || !(from.isEmpty() && to.isEmpty()
                || from.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && to.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && from.compareTo(to) <= 0))
            throw new IOException("请重新选择复盘日期。");
        // The summary and detail share one range and the same normalized fills. A page never reopens the raw ledger.
        JSONObject overview = periodOverview(from, to);
        synchronized (COMMIT) {
            if (overview != null && (periodGeneration != generation || !from.equals(periodFrom) || !to.equals(periodTo)
                    || !overview.has("activity"))) throw new IOException("请刷新当前账本。");
            List<String[]> rows = overview == null ? Collections.emptyList() : periodTrades;
            int first = Math.min(offset, rows.size());
            JSONArray items = tradeRows(rows, first, 30, true);
            int next = first + items.length();
            return new JSONObject().put("items", items).put("more", next < rows.size()).put("nextOffset", next)
                    .put("total", rows.size()).put("generation", generation);
        }
    }
    public String status() {
        synchronized (COMMIT) { try {
            JSONObject b = header(cloud.activeFile(broker)), n = header(notes);
            List<String> items = new ArrayList<>();
            if (b.optBoolean("tzzb"))
                items.add(b.getString("source") + " · A 股成交 " + b.getInt("count") + " 笔");
            else if (b.has("count"))
                items.add("券商成交 " + b.getInt("count") + " 条");
            if (n.has("count"))
                items.add("股票笔记 " + n.getInt("count") + " 项交易、" + n.optInt("securities")
                        + " 只证券");
            if (items.isEmpty())
                return "尚未导入交易历史";
            return items.size() == 2 ? items.get(0) + "；" + items.get(1) : items.get(0);
        } catch (Exception e) {
            return "本机历史无法读取，请重新导入。";
        } }
    }
    public JSONObject contextFor(String code) throws Exception {
        return loadContext(activeInputs(), code, false);
    }
    public JSONObject screenshotContextFor(String code) throws Exception {
        return loadContext(activeInputs(), code, true);
    }
    private HistoryInputs activeInputs() throws Exception {
        synchronized (COMMIT) { return new HistoryInputs(cloud.activeFile(broker), notes); }
    }
    private static final class HistoryInputs implements Closeable {
        final BufferedReader trades, notes;
        final int version;
        HistoryInputs(File broker, File notebook) throws IOException {
            version = generation;
            trades = broker.exists() ? reader(broker) : null;
            try { notes = notebook.exists() ? reader(notebook) : null; }
            catch (IOException failed) {
                if (trades != null) trades.close();
                throw failed;
            }
        }
        @Override public void close() throws IOException {
            try { if (trades != null) trades.close(); }
            finally { if (notes != null) notes.close(); }
        }
    }
    static JSONObject loadContext(File broker, File notes, String code, boolean screenshot) throws Exception {
        HistoryInputs inputs;
        synchronized (COMMIT) { inputs = new HistoryInputs(broker, notes); }
        return loadContext(inputs, code, screenshot);
    }
    private static JSONObject loadContext(HistoryInputs inputs, String code, boolean screenshot) throws Exception {
        try (HistoryInputs open = inputs) {
            if (code == null || HistoryLedger.exchange(code).isEmpty())
                throw new ImportIssue("请核对六位 A 股证券代码。");
            boolean useBroker = open.trades != null, useNotes = open.notes != null;
            if (!useBroker && !useNotes) {
                if (screenshot) return null;
                throw new ImportIssue("请先导入一份券商历史成交文件或含交易记录的股票笔记备份。");
            }
            try {
                JSONArray trades = new JSONArray();
                JSONObject info = new JSONObject(), note = null;
                for (BufferedReader br : new BufferedReader[]{open.trades, open.notes}) {
                    if (br == null) continue;
                    boolean isNotes = br == open.notes, useTrades = !useBroker || !isNotes;
                    JSONObject fileInfo = readHeader(br);
                    if (useTrades) info = fileInfo;
                    int fills = 0, securities = 0, flows = 0;
                    String s;
                    while ((s = br.readLine()) != null) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        if (!isNotes && fileInfo.optBoolean("tzzb")) {
                            JSONArray fill = TzzbHistory.fill(new JSONObject(s));
                            if (fill != null) { trades.put(fill); fills++; }
                            flows++;
                        } else if (s.startsWith("[")) {
                            JSONArray fill = new JSONArray(s);
                            if (fill.length() < 7) throw new ImportIssue("本机成交记录不完整，请重新导入。");
                            if (useTrades) trades.put(fill);
                            fills++;
                        } else if (isNotes && s.startsWith("{")) {
                            JSONObject entry = new JSONObject(s);
                            if (code.equals(entry.getString("code"))) note = entry;
                            securities++;
                        } else throw new ImportIssue("本机历史格式无效，请重新导入。");
                    }
                    if (fills != fileInfo.getInt("count") || securities != fileInfo.getInt("securities")
                            || (fileInfo.optBoolean("tzzb") ? flows != fileInfo.getInt("flowCount") : fills == 0 && securities == 0))
                        throw new ImportIssue("本机历史记录不完整，请重新导入。");
                }
                JSONObject hist;
                if (screenshot && info.optBoolean("tzzb") && trades.length() == 0)
                    hist = new JSONObject().put("source", info.getString("source")).put("tradeCount", 0);
                else if (screenshot && !useBroker && trades.length() == 0)
                    hist = new JSONObject().put("source", "股票笔记仅含个股笔记或计划").put("tradeCount", 0);
                else hist = HistoryLedger.context(trades, info.getJSONArray("warnings"), code,
                        info.optBoolean("tzzb") ? info.getString("source") : useBroker ? HistoryLedger.BROKER : HistoryLedger.NOTES,
                        info.optJSONObject("realizedAudit"));
                if (info.optBoolean("hasReversals")) hist.put("hasReversals", true);
                String state = !useNotes ? "本次未使用股票笔记。"
                        : note == null         ? "股票笔记没有本次证券的唯一匹配记录。"
                                               : "已匹配 " + code + " 的本机股票笔记。";
                synchronized (COMMIT) {
                    if (open.version != generation) throw new ImportIssue("交易记录已更新，请重新分析。");
                }
                return new JSONObject()
                        .put("history", hist)
                        .put("stockNotes", note == null ? JSONObject.NULL : note)
                        .put("notesStatus", state);
            } catch (ImportIssue | InterruptedException e) {
                throw e;
            } catch (Exception e) {
                throw new ImportIssue("本机历史无法读取，请重新导入。");
            }
        }
    }
    private static String verifiedSellNet(JSONArray fill, boolean verified) {
        if (!verified || !"卖出".equals(fill.optString(3))) return "";
        JSONObject ev = fill.optJSONObject(RealizedPerformance.EVIDENCE);
        if (ev == null) return "";
        String method = ev.optString("method");
        if (!"reported".equals(method) && !"derived".equals(method)) return "";
        String raw = ev.optString("netYuan", "").trim();
        if (raw.isEmpty()) return "";
        try {
            double v = Double.parseDouble(raw);
            return Double.isFinite(v) ? raw : "";
        } catch (NumberFormatException e) {
            return "";
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static SlotAgg pickSlot(String time, SlotAgg open, SlotAgg mid, SlotAgg close) {
        if (time == null || time.length() < 5 || time.charAt(2) != ':') return null;
        try {
            int hh = Integer.parseInt(time.substring(0, 2));
            int mm = Integer.parseInt(time.substring(3, 5));
            int mins = hh * 60 + mm;
            if (mins >= 555 && mins < 600) return open;
            if (mins >= 600 && mins < 870) return mid;
            if (mins >= 870 && mins <= 905) return close;
        } catch (NumberFormatException ignored) {}
        return null;
    }

    private static final class SlotAgg {
        int fills, coveredSells, wins, losses;
        java.math.BigDecimal net = java.math.BigDecimal.ZERO;

        void record(String verifiedNet) {
            fills++;
            if (verifiedNet != null && !verifiedNet.isEmpty()) {
                java.math.BigDecimal v = new java.math.BigDecimal(verifiedNet);
                coveredSells++;
                net = net.add(v);
                if (v.signum() > 0) wins++;
                else if (v.signum() < 0) losses++;
            }
        }

        JSONObject json(String label) throws Exception {
            return new JSONObject()
                    .put("label", label)
                    .put("fills", fills)
                    .put("coveredSells", coveredSells)
                    .put("wins", wins)
                    .put("losses", losses)
                    .put("netYuan", coveredSells > 0
                            ? net.setScale(2, java.math.RoundingMode.HALF_UP).doubleValue()
                            : JSONObject.NULL);
        }
    }

    public void clear() throws Exception {
        synchronized (COMMIT) {
            generation++;
            periodTrades = Collections.emptyList();
            periodResult = null;
            cloud.clear();
            for (File f : new File[] {broker, notes})
                if (f.exists() && !f.delete())
                    throw new ImportIssue("本机历史未能全部清除，请重试。");
        }
    }
}
