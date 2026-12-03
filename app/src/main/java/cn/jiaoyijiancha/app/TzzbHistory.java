package cn.jiaoyijiancha.app;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** One private journal per cloud account. A page is never visible to analysis until its complete date window commits. */
final class TzzbHistory {
    static final String AUTO = "同花顺投资账本自动账户", MANUAL = "同花顺投资账本手工账户";
    static final String PROFIT_BASIS = "投资账本流水未提供可核验的逐笔已实现净盈亏或对应含费成本。";
    interface Replace { void move(File from, File to) throws Exception; }
    private final File directory, selection;
    private final Replace replace;
    private static final Set<String> OPENED = new HashSet<>();
    private static final String[] FIELDS = {"stockCode", "stockName", "opName", "entryDate", "entryPrice",
            "entryCount", "entryMoney", "entryCost", "commission", "transferFee", "feeTotal",
            "commissionRate", "transferFeeRate", "accountType", "remark", "valid", "future"};

    TzzbHistory(File directory, Replace replace) {
        this.directory = directory;
        this.selection = new File(directory, "tzzb-selection.json");
        this.replace = replace;
        synchronized (MobileHistory.COMMIT) {
            if (OPENED.add(directory.getAbsolutePath())) {
                File[] abandoned = directory.listFiles((dir, name) -> name.startsWith("tzzb-stage-") && name.endsWith(".tmp"));
                if (abandoned != null) for (File staged : abandoned) staged.delete();
            }
        }
    }
    private File archive(String key) throws IOException {
        if (key == null || !key.matches("[0-9a-f]{64}")) throw new ImportIssue("请重新选择投资账本账户。");
        return new File(directory, "tzzb-" + key + ".jsonl");
    }
    private static BufferedReader reader(File file) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
    }
    private static BufferedWriter writer(OutputStream out) {
        return new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
    }
    private static boolean sameArchive(File previous, File staged) throws IOException {
        long length = staged.length();
        if (!previous.isFile() || previous.length() != length) return false;
        try (DataInputStream old = new DataInputStream(new FileInputStream(previous));
             DataInputStream fresh = new DataInputStream(new FileInputStream(staged))) {
            byte[] a = new byte[32768], b = new byte[32768];
            for (long left = length; left > 0;) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("账本同步已取消。");
                int n = (int)Math.min(left,a.length);
                old.readFully(a,0,n);
                fresh.readFully(b,0,n);
                for (int i=0;i<n;i++) if (a[i]!=b[i]) return false;
                left -= n;
            }
            return old.read()==-1 && fresh.read()==-1;
        }
    }
    private static JSONObject firstLine(File file) throws Exception {
        if (!file.exists()) return new JSONObject();
        try (BufferedReader in = reader(file)) { return new JSONObject(in.readLine()); }
    }
    private File temp() throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new ImportIssue("手机历史存储不可用。");
        return File.createTempFile("tzzb-stage-", ".tmp", directory);
    }
    private void select(String key, boolean active) throws Exception {
        File next = temp();
        try {
            try (FileOutputStream out = new FileOutputStream(next)) {
                out.write(new JSONObject().put("key", key).put("active", active).toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            replace.move(next, selection);
        } finally { next.delete(); }
    }
    File activeFile(File imported) throws Exception {
        JSONObject selected = firstLine(selection);
        if (!selected.optBoolean("active")) return imported;
        File chosen = archive(selected.getString("key"));
        if (!chosen.isFile()) throw new ImportIssue("所选账本的本地记录缺失，请重新同步。");
        return chosen;
    }
    JSONObject state(String key) throws Exception {
        JSONObject selected = firstLine(selection);
        String last = selected.optString("key");
        if (key == null || key.isEmpty()) key = last;
        File source = key.isEmpty() ? null : archive(key);
        JSONObject h = source == null ? new JSONObject() : firstLine(source);
        return new JSONObject().put("activeKey", last).put("active", !last.isEmpty() && last.equals(key) && selected.optBoolean("active"))
                .put("revision", source == null ? "" : source.lastModified() + "/" + source.length())
                .put("label", h.optString("label")).put("manual", h.optBoolean("manual")).put("count", h.optInt("count"))
                .put("flowCount", h.optInt("flowCount")).put("queriedFrom", h.optString("queriedFrom"))
                .put("firstFlowDay", h.optString("firstFlowDay")).put("lastFlowDay", h.optString("lastFlowDay"))
                .put("queriedTo", h.optString("queriedTo")).put("ranges", h.has("ranges") ? h.getJSONArray("ranges") : new JSONArray());
    }
    void useImported() throws Exception {
        JSONObject selected = firstLine(selection);
        if (selected.optBoolean("active")) select(selected.getString("key"), false);
    }
    void clear() throws Exception {
        File[] files = directory.listFiles((dir, name) -> name.matches("tzzb-[0-9a-f]{64}\\.jsonl") || name.equals(selection.getName())
                || name.startsWith("tzzb-stage-") && name.endsWith(".tmp"));
        if (files != null) for (File file : files)
            if (!file.delete()) throw new ImportIssue("投资账本本地历史未能全部清除，请重试。");
    }
    Batch begin(String key, String label, boolean manual, String from, String to) throws Exception {
        return new Batch(key, label, manual, from, to);
    }

    private static Date day(String day) throws IOException {
        if (day == null || !day.matches("[0-9]{8}")) throw new ImportIssue("投资账本日期格式有误。");
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.ROOT);
        f.setLenient(false);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        try { return f.parse(day); }
        catch (java.text.ParseException e) { throw new ImportIssue("投资账本返回无效日期。"); }
    }
    private static JSONArray coverage(JSONArray old, String from, String to) throws Exception {
        List<String[]> intervals = new ArrayList<>();
        intervals.add(new String[]{from, to});
        for (int i = 0; old != null && i < old.length(); i++) {
            JSONArray range = old.getJSONArray(i);
            intervals.add(new String[]{range.getString(0), range.getString(1)});
        }
        Collections.sort(intervals, (a,b) -> a[0].compareTo(b[0]));
        List<String[]> merged = new ArrayList<>();
        for (String[] range : intervals) {
            String[] previous = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (previous == null || day(range[0]).getTime() - day(previous[1]).getTime() > 86400000L) merged.add(range);
            else if (range[1].compareTo(previous[1]) > 0) previous[1] = range[1];
        }
        JSONArray result = new JSONArray();
        for (String[] range : merged) result.put(new JSONArray().put(range[0]).put(range[1]));
        return result;
    }
    private static String recordDay(JSONObject row) throws IOException {
        String date = row.optString("entryDate");
        if (date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) date = date.replace("-", "");
        day(date);
        return date;
    }
    /** Date-only rows deliberately keep an empty intraday time. Only A-share trades enter the analysis. */
    static JSONArray fill(JSONObject row) throws Exception {
        String code = row.optString("stockCode").trim(), side = HistoryLedger.side(row.optString("opName").trim());
        if (side.isEmpty() || HistoryLedger.exchange(code).isEmpty()) return null;
        String valid = row.isNull("valid") ? "" : row.optString("valid").trim();
        String future = row.isNull("future") ? "" : row.optString("future").trim();
        if (!valid.matches("(?i:true|1|有效)?") || !future.matches("(?i:false|0|否)?")) return null;
        double price = HistoryLedger.number(row.optString("entryPrice").trim()), qty = HistoryLedger.number(row.optString("entryCount").trim());
        if (!(price > 0 && price <= 10000000) || !(Math.abs(qty) > 0 && Math.abs(qty) <= Integer.MAX_VALUE)
                || Math.rint(qty) != qty || qty < 0 && side.equals("买入")) return null;
        String day = recordDay(row);
        String date = day.substring(0,4) + "-" + day.substring(4,6) + "-" + day.substring(6);
        return new JSONArray().put(date).put("").put(code).put(side).put((int)Math.abs(qty)).put(price).put(0);
    }
    final class Batch implements Closeable {
        private final String key, label, from, to;
        private final boolean manual;
        private final File previous, incoming;
        private final int epoch;
        private BufferedWriter rows;
        private int flows, fills, sells, pages;
        private String firstFlowDay = "", lastFlowDay = "";
        private boolean reversals, failed;

        private Batch(String key, String label, boolean manual, String from, String to) throws Exception {
            previous = archive(key);
            day(from); day(to);
            if (from.compareTo(to) > 0) throw new ImportIssue("请选择有效的同步日期范围。");
            this.key = key;
            this.manual = manual;
            this.from = from;
            this.to = to;
            this.label = label == null ? "" : label.replaceAll("\\p{Cntrl}", "").trim();
            epoch = MobileHistory.generation;
            incoming = temp();
            try { rows = writer(new FileOutputStream(incoming)); }
            catch (Exception e) { incoming.delete(); throw e; }
        }
        void addPage(JSONArray page) throws Exception {
            if (rows == null || failed || page == null) throw new ImportIssue("账本同步未完成，请重试。");
            try {
                for (int i = 0; i < page.length(); i++) {
                    JSONObject raw = page.getJSONObject(i), record = new JSONObject();
                    for (String field : FIELDS) if (raw.has(field)) record.put(field, raw.get(field));
                    String d = recordDay(record);
                    if (d.compareTo(from) < 0 || d.compareTo(to) > 0) throw new ImportIssue("投资账本返回了所选日期以外的流水，请重试。");
                    append(record, d);
                }
                pages++;
            } catch (Exception e) { failed = true; throw e; }
        }
        private void append(JSONObject record, String d) throws Exception {
            if (firstFlowDay.isEmpty() || firstFlowDay.compareTo(d) > 0) firstFlowDay = d;
            if (lastFlowDay.compareTo(d) < 0) lastFlowDay = d;
            JSONArray norm = fill(record);
            if (norm != null) {
                fills++;
                if ("卖出".equals(norm.optString(3))) sells++;
            }
            String op = record.optString("opName");
            if (op.matches(".*(冲正|冲销|抹账|撤销成交|成交撤销|撤销交易|交易撤销).*")) reversals = true;
            rows.write(record.toString()); rows.newLine();
            flows++;
        }
        private JSONObject retainOutsideWindow() throws Exception {
            if (!previous.exists()) return new JSONObject();
            try (BufferedReader in = reader(previous)) {
                JSONObject h = new JSONObject(in.readLine());
                if (!h.optBoolean("tzzb") || h.getBoolean("manual") != manual) throw new ImportIssue("本地账本类型有误，请重新选择账户。");
                int received = flows, total = 0, replacing = 0;
                for (String line; (line = in.readLine()) != null;) {
                    JSONObject record = new JSONObject(line);
                    String d = recordDay(record);
                    if (d.compareTo(from) < 0 || d.compareTo(to) > 0) append(record, d);
                    else replacing++;
                    total++;
                }
                if (total != h.getInt("flowCount")) throw new ImportIssue("本地账本流水不完整，原文件已保留。");
                if (received == 0 && replacing > 0)
                    throw new ImportIssue("云端此次返回空数据，但这个时段在手机中已有流水，已保留原记录。");
                return h;
            }
        }
        void commit() throws Exception {
            if (rows == null || failed || pages == 0) throw new ImportIssue("账本分页未完成，请重新同步。");
            File staged = null;
            try {
                JSONObject old = retainOutsideWindow();
                rows.close(); rows = null;
                JSONArray ranges = coverage(old.optJSONArray("ranges"), from, to);
                JSONArray warnings = new JSONArray();
                if (flows > fills) warnings.put("另保留 " + (flows - fills) + " 条非 A 股买卖、状态待核或成交字段不完整的账本流水。");
                if (manual) warnings.put("手工账户的流水以账本中现有记录为准。");
                JSONObject h = new JSONObject().put("tzzb", true).put("manual", manual).put("label", label)
                        .put("source", manual ? MANUAL : AUTO).put("count", fills).put("flowCount", flows)
                        .put("sellFills", sells).put("hasReversals", reversals).put("securities", 0).put("warnings", warnings)
                        .put("firstFlowDay", firstFlowDay).put("lastFlowDay", lastFlowDay)
                        .put("ranges", ranges).put("queriedFrom", ranges.getJSONArray(0).getString(0))
                        .put("queriedTo", ranges.getJSONArray(ranges.length() - 1).getString(1));
                staged = temp();
                try (FileOutputStream out = new FileOutputStream(staged); InputStream in = new FileInputStream(incoming)) {
                    out.write(h.toString().getBytes(StandardCharsets.UTF_8)); out.write('\n');
                    byte[] buf = new byte[32768]; int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                    out.getFD().sync();
                }
                synchronized (MobileHistory.COMMIT) {
                    if (MobileHistory.generation != epoch || Thread.currentThread().isInterrupted())
                        throw new ImportIssue("同步期间记录来源发生变化或任务已取消，请重试。");
                    JSONObject selected = firstLine(selection);
                    if (!sameArchive(previous,staged)) replace.move(staged, previous);
                    if (!key.equals(selected.optString("key")) || !selected.optBoolean("active")) select(key, true);
                    MobileHistory.generation++;
                }
            } finally {
                if (staged != null) staged.delete();
                close();
            }
        }
        @Override public void close() {
            if (rows != null) {
                try { rows.close(); } catch (IOException ignored) {}
                rows = null;
            }
            incoming.delete();
        }
    }
}
