package cn.jiaoyijiancha.app;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/** Keep the large research tables for the latest close; the ledger retains just the frozen picks. */
final class PickPoolStore {
    private static JSONObject latestResearch;
    private static AtomicFile file(Context c) {
        return new AtomicFile(new File(c.getFilesDir(),"close-research-v1.json"));
    }
    private static synchronized JSONObject research(Context c) throws IOException,JSONException {
        if (latestResearch == null) {
            JSONObject saved = null;
            try { saved = new JSONObject(new String(file(c).readFully(),StandardCharsets.UTF_8)); }
            catch (FileNotFoundException firstRun) { }
            JSONObject table = saved == null ? null : saved.optJSONObject("discovery");
            if (table == null || !table.has("entryScreen")) {
                try (InputStream in=c.getAssets().open("linkage/stock-discovery.json")) {
                    JSONObject bundled = new JSONObject(MonthlyLinkageDownload.read(in,2*1024*1024));
                    if (saved == null || bundled.optString("date").equals(saved.optString("date"))) saved = bundled;
                }
            }
            latestResearch = saved;
        }
        return latestResearch;
    }
    private static synchronized void save(Context c,JSONObject snapshot) throws IOException {
        AtomicFile file = file(c);
        FileOutputStream out = file.startWrite();
        try {
            out.write(snapshot.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (IOException failed) { file.failWrite(out); throw failed; }
        latestResearch = snapshot;
    }

    static JSONObject cachedClose(Context context, String date) {
        try {
            JSONObject snapshot = research(context);
            return snapshot != null && !snapshot.optBoolean("referenceOnly") && date.equals(snapshot.optString("date"))
                    ? snapshot.optJSONObject("discovery") : null;
        } catch (JSONException | IOException unreadable) {
            return null;
        }
    }
    static JSONObject view(Context context,PickLedger ledger,DirectReview direct) throws JSONException,IOException {
        JSONObject rules = ledger.current(), research = research(context);
        JSONObject screen = rules == null ? new JSONObject() : rules;
        boolean legacyEmpty = PickLedger.legacyEmpty(screen);
        if (legacyEmpty) {
            screen.put("legacyEmpty",true).put("coverage","旧版空名单未记录逐股历史覆盖情况。")
                    .put("poolPending",PickLedger.canRecord(screen.optString("date"),System.currentTimeMillis()));
        }
        if (research != null && !research.optString("date").isEmpty() && research.optString("date").compareTo(screen.optString("date")) >= 0
                && research.optString("date").compareTo(PhoneMarket.lastCompletedDay(System.currentTimeMillis()))<=0) {
            if (!research.optString("date").equals(screen.optString("date")))
                screen = new JSONObject().put("date",research.getString("date")).put("asOf",research.getString("asOf"))
                        .put("coverage",research.optString("coverage")).put("poolPending",!research.optBoolean("referenceOnly"))
                        .put("referenceOnly",research.optBoolean("referenceOnly")).put("candidates",new org.json.JSONArray());
            if (legacyEmpty && research.has("activityCoverage") && research.optString("date").equals(rules.optString("date")))
                screen.put("coverage",research.optString("coverage"));
            screen.put("discovery",research.optJSONObject("discovery"));
        }
        return new JSONObject().put("screen",screen).put("history",ledger.history()).put("hasKey",direct.hasKey())
                .put("reviewable",PickLedger.reviewable(screen,System.currentTimeMillis()));
    }

    // Serialize background and foreground scans while leaving reads and model review independent.
    private static final Object SCAN_LOCK = new Object();
    static void refresh(Context c,PickLedger ledger,long now) throws Exception {
        synchronized (SCAN_LOCK) {
            now = Math.max(now,System.currentTimeMillis());
            String date = PhoneMarket.lastCompletedDay(now);
            if (PickLedger.canRecord(date,now)) {
                JSONObject frozen = ledger.current();
                boolean current = frozen != null && date.equals(frozen.optString("date")) && frozen.optLong("frozenAtMs")>0
                        && !PickLedger.legacyEmpty(frozen);
                boolean haveResearch;
                try {
                    JSONObject stored = research(c), discovery = stored.optJSONObject("discovery");
                    JSONObject entries = discovery == null ? null : discovery.optJSONObject("entryScreen");
                    haveResearch = date.equals(stored.optString("date")) && entries != null && date.equals(entries.optString("date"))
                            && entries.optInt("version") >= StockDiscovery.ENTRY_VERSION
                            && (entries.optBoolean("breakoutSettled") || !StockDiscovery.breakoutWindow(date,now))
                            && (entries.optInt("breakoutMissing")==0 || now-entries.optLong("checkedAt") < 1_800_000L)
                            && (entries.optInt("pending")==0 || now-entries.optLong("checkedAt") < 300_000L);
                }
                catch (JSONException | IOException unreadable) { haveResearch = false; }
                if (!current || !haveResearch) {
                    JSONObject scan = CloseScreen.scan(MonthlyLinkageStore.snapshot(c),now);
                    if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                    JSONObject discovery = scan.getJSONObject("discovery");
                    scan.remove("discovery");
                    save(c,new JSONObject().put("date",scan.getString("date")).put("asOf",scan.getString("asOf"))
                            .put("coverage",scan.optString("coverage")).put("activityCoverage",scan.getJSONObject("activityCoverage")).put("discovery",discovery));
                    if (!current && !scan.optBoolean("poolPending") && !ledger.record(scan,System.currentTimeMillis()).has("frozenAtMs"))
                        throw new IOException("已保存行业研究，本期观察名单未在有效窗口冻结。");
                    if (scan.optBoolean("poolPending")) throw new IOException("行业和策略已更新。观察池的历史活跃度待核实，可稍后重试。");
                }
            }
        }
    }
}
