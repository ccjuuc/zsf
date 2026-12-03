package cn.jiaoyijiancha.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One phone session, shared across activity recreation. Only labels and opaque selection keys reach the view. */
final class TzzbSync {
    interface Listener { void changed(boolean historyChanged); }
    private interface Work { String run() throws Exception; }
    private interface Read<T> { T run(TzzbClient client) throws Exception; }
    private static final class Notice extends IOException { Notice(String message) { super(message); } }
    private static final int PAGE_SIZE = 250;
    private static final String EARLIEST = "19901219";
    static final String DEFAULT_ORDINARY = "default-ordinary";
    private static final TimeZone SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai");
    private static TzzbSync instance;
    static synchronized TzzbSync get(Context context) {
        if (instance == null) instance = new TzzbSync(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final MobileHistory history;
    private final TzzbAuth auth;
    private final SharedPreferences prefs;
    private final SharedPreferences reviews;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService queue = Executors.newSingleThreadExecutor();
    private volatile Listener listener;
    private List<TzzbClient.Account> accounts = Collections.emptyList();
    private boolean accountsLoaded;
    private String message = "";
    private boolean busy, cancelled, canCancel, changed, error, needsLogin;
    private Thread worker;
    private volatile TzzbClient transport;

    private TzzbSync(Context context) {
        this.context = context;
        history = new MobileHistory(context);
        auth = new TzzbAuth(context);
        prefs = context.getSharedPreferences("tzzb_sync", Context.MODE_PRIVATE);
        if (!prefs.contains("autoEnabled")) {
            SharedPreferences.Editor migrated = prefs.edit()
                    .putBoolean("autoEnabled", migratedAutoEnabled(prefs.getString("autoKey", null)))
                    .remove("autoKey");
            if ("latest-manual".equals(prefs.getString("mode", "")))
                migrated.putString("mode", DEFAULT_ORDINARY);
            migrated.apply();
        }
        reviews = context.getSharedPreferences("tzzb_performance", Context.MODE_PRIVATE);
    }
    void listen(Listener next) { listener = next; }
    void detach(Listener previous) { if (listener == previous) listener = null; }
    synchronized boolean busy() { return busy; }
    private void notifyView(boolean data) {
        main.post(() -> { Listener target = listener; if (target != null) target.changed(data); });
    }
    private static SimpleDateFormat format() {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.ROOT);
        f.setTimeZone(SHANGHAI);
        f.setLenient(false);
        return f;
    }
    private static String today() { return format().format(new Date()); }
    private static String display(String value) {
        return value != null && value.matches("[0-9]{8}") ?
                value.substring(0, 4) + "-" + value.substring(4, 6) + "-" + value.substring(6) : "";
    }
    static String startDay(String requested, String previousEnd, String end) throws IOException {
        if (requested == null || !requested.isEmpty() && !requested.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
            throw new Notice("请核对同步起始日期。");
        SimpleDateFormat format = format();
        try {
            if (!requested.isEmpty()) {
                String compact = requested.replace("-", "");
                format.parse(compact);
                if (compact.compareTo(EARLIEST) < 0 || compact.compareTo(end) > 0) throw new ParseException("", 0);
                return compact;
            }
            if (previousEnd.isEmpty()) return EARLIEST;
            Calendar day = Calendar.getInstance(SHANGHAI);
            day.setTime(format.parse(previousEnd.compareTo(end) > 0 ? end : previousEnd));
            day.add(Calendar.DAY_OF_MONTH, -7);
            String from = format.format(day.getTime());
            return from.compareTo(EARLIEST) < 0 ? EARLIEST : from;
        } catch (ParseException invalid) { throw new Notice("请填写有效日期，最晚可以选今天。"); }
    }
    private static String label(TzzbClient.Account a) {
        String type = "manualId".equals(a.type) ? "手工账户" : "rzrqFundKey".equals(a.type) ? "信用账户" : "普通股票账户";
        return a.name.isEmpty() || type.equals(a.name) ? type : a.name + " · " + type;
    }
    static boolean migratedAutoEnabled(String legacyKey) {
        // The old unchecked default had no preference. An explicit opt-out wrote an empty string.
        return legacyKey == null || !legacyKey.isEmpty();
    }
    static String ordinaryKey(List<TzzbClient.Account> found, String verified) {
        String candidate = "";
        int ordinary = 0;
        for (TzzbClient.Account a : found) {
            if (!"fundKey".equals(a.type)) continue;
            if (a.key.equals(verified)) return verified;
            candidate = a.key;
            ordinary++;
        }
        return ordinary == 1 ? candidate : "";
    }
    private static String chooseOrdinaryMessage(List<TzzbClient.Account> found) {
        for (TzzbClient.Account a : found)
            if ("fundKey".equals(a.type)) return "有多个普通股票账户，请在列表中选择要同步的账户。";
        return "本次授权未返回普通股票账户，请在列表中选择其他账本，或检查同花顺绑定的实盘账户。";
    }
    String state() {
        JSONObject out = new JSONObject();
        try {
            JSONObject saved = history.tzzbState("");
            String key = saved.optBoolean("active") ? saved.optString("activeKey") : "";
            boolean connected = auth.hasSession();
            JSONArray rows = new JSONArray();
            String mode = prefs.getString("mode", DEFAULT_ORDINARY);
            String verified = prefs.getString("verified", "");
            synchronized (this) {
                String preferred = ordinaryKey(accounts, verified);
                String selected = "";
                for (TzzbClient.Account a : accounts) {
                    rows.put(new JSONObject().put("key", a.key).put("label", label(a)));
                    if (a.key.equals(mode)) selected = a.key;
                }
                if (connected && !accountsLoaded && !key.isEmpty() && key.equals(verified)
                        && (key.equals(mode) || DEFAULT_ORDINARY.equals(mode) && !saved.optBoolean("manual"))) {
                    rows.put(new JSONObject().put("key", key).put("label", saved.optString("label")));
                    selected = key;
                    if (DEFAULT_ORDINARY.equals(mode)) preferred = key;
                }
                out.put("preferredKey", preferred);
                out.put("selectedKey", DEFAULT_ORDINARY.equals(mode) ? preferred : selected);
                out.put("selectionMode", mode);
                out.put("message", message).put("busy", busy).put("error", error).put("cancellable", busy && canCancel && !cancelled);
                out.put("needsLogin", needsLogin);
            }
            String archive = "";
            if (!key.isEmpty()) archive = "分析使用 " + saved.optString("label") + "，共 " +
                    saved.optInt("count") + " 笔 A 股成交（" + saved.optInt("flowCount") + " 条流水）。";
            if (!key.isEmpty() && !saved.optString("firstFlowDay").isEmpty())
                archive += "\n实际流水 " + display(saved.optString("firstFlowDay")) + " 至 " + display(saved.optString("lastFlowDay")) + "。";
            if (!key.isEmpty() && !saved.optString("queriedTo").isEmpty()) archive += " 已查询至 " + display(saved.optString("queriedTo")) + "。";
            out.put("archive", archive).put("accounts", rows).put("activeKey", key).put("connected", connected)
                    .put("auto", prefs.getBoolean("autoEnabled", true))
                    .put("canUseImported", !key.isEmpty() && saved.optBoolean("hasImported")).put("today", display(today()));
        } catch (Exception ignored) {
            try { out.put("error", true).put("message", "无法读取手机上的账本状态，请重新打开设置。"); } catch (Exception impossible) { }
        }
        return out.toString();
    }

    private synchronized void start(String progress, boolean stoppable, Work task) {
        if (busy) return;
        busy = true; canCancel = stoppable; cancelled = false; changed = false; error = false; message = progress;
        notifyView(false);
        queue.execute(() -> {
            synchronized (this) { worker = Thread.currentThread(); }
            String result;
            boolean failed = false;
            try { check(); result = task.run(); }
            catch (Exception e) {
                failed = true;
                if (e instanceof TzzbClient.Unauthorized) synchronized (this) { needsLogin = true; }
                result = e instanceof Notice || e instanceof ImportIssue || e instanceof TzzbAuth.Failure ? e.getMessage() :
                        e instanceof TzzbClient.Unauthorized ? "投资账本授权已失效，请重新授权。" :
                        "未能完成操作，请检查手机网络和账本授权后重试。";
            }
            boolean updated;
            synchronized (this) {
                if (cancelled) { result = "已取消，本机历史记录已保留。"; failed = false; }
                message = result; error = failed; updated = changed;
                busy = false; worker = null; canCancel = false;
            }
            Thread.interrupted();
            notifyView(updated);
        });
    }
    private synchronized void progress(String text) { if (!cancelled) { message = text; notifyView(false); } }
    private synchronized void check() throws IOException { if (cancelled || Thread.currentThread().isInterrupted()) throw new IOException(); }
    synchronized void cancel() {
        if (!busy || !canCancel) return;
        cancelled = true;
        message = "正在取消…";
        auth.cancelLogin();
        if (worker != null) worker.interrupt();
        TzzbClient inFlight = transport;
        if (inFlight != null) inFlight.close();
        notifyView(false);
    }
    private synchronized void beginCommit() throws IOException { check(); canCancel = false; }
    private final class Session implements AutoCloseable {
        String token = auth.accessToken();
        TzzbClient client = new TzzbClient(token);
        Session() throws Exception { transport = client; }
        <T> T read(Read<T> request) throws Exception {
            check();
            try { return request.run(client); }
            catch (TzzbClient.Unauthorized expired) {
                check(); client.close();
                token = auth.refreshAfterUnauthorized(token);
                client = new TzzbClient(token);
                transport = client;
                check();
                return request.run(client);
            }
        }
        public void close() { transport = null; client.close(); }
    }
    private List<TzzbClient.Account> load(Session session) throws Exception {
        List<TzzbClient.Account> found = session.read(TzzbClient::accounts);
        check();
        synchronized (this) {
            accounts = new ArrayList<>(found);
            accountsLoaded = true;
        }
        return found;
    }
    private String list() throws Exception {
        try (Session session = new Session()) {
            List<TzzbClient.Account> found = load(session);
            if (found.isEmpty()) return "已授权，投资账本未返回股票账户。请核对同花顺登录账号。";
            if (!DEFAULT_ORDINARY.equals(prefs.getString("mode", DEFAULT_ORDINARY))) return "已读取账本列表。";
            return ordinaryKey(found, prefs.getString("verified", "")).isEmpty()
                    ? chooseOrdinaryMessage(found) : "已默认选择普通股票账户。";
        }
    }
    void connect() {
        start("正在打开同花顺授权页…", true, () -> {
            auth.login(url -> {
                check();
                context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                progress("请在浏览器完成同花顺授权，随后返回择时笺。");
            });
            synchronized (this) { accounts = Collections.emptyList(); accountsLoaded = false; needsLogin = false; }
            String priorVerified = prefs.getString("verified", "");
            String priorMode = prefs.getString("mode", DEFAULT_ORDINARY);
            prefs.edit().remove("verified").putString("mode", DEFAULT_ORDINARY).apply();
            progress("手机已授权，正在读取账本…");
            try (Session s = new Session()) {
                List<TzzbClient.Account> found = load(s);
                if (found.isEmpty()) return "已授权，同花顺未返回可用的股票账户。";
                if (priorMode.equals(priorVerified)) {
                    for (TzzbClient.Account a : found)
                        if (a.key.equals(priorMode)) return syncAccount(s, a, priorMode, "");
                }
                String choice = ordinaryKey(found, priorVerified);
                for (TzzbClient.Account a : found)
                    if (a.key.equals(choice)) return syncAccount(s, a, DEFAULT_ORDINARY, "");
                return chooseOrdinaryMessage(found);
            }
        });
    }
    void listAccounts() { start("正在读取投资账本…", true, this::list); }
    void clearReviews() {
        reviews.edit().clear().apply();
        context.getSharedPreferences("exposure-attribution",Context.MODE_PRIVATE).edit().clear().apply();
        context.getSharedPreferences("legacy-attribution-rounds",Context.MODE_PRIVATE).edit().clear().apply();
    }

    JSONObject attributionInput() throws Exception {
        JSONObject h=history.tzzbState("");
        if (!h.optBoolean("active")) return new JSONObject();
        String key=h.getString("activeKey"), revision=h.optString("revision");
        JSONObject out=new JSONObject().put("account",key).put("revision",revision).put("accountLabel",h.optString("label"));
        String raw=reviews.getString(key,"");
        if (raw.isEmpty()) return out.put("reason","尚无已核验的普通交易轮次，请在收盘后同步并更新账本盈亏。");
        JSONObject cached=new JSONObject(raw);
        if (revision.isEmpty() || !revision.equals(cached.optString("revision")))
            return out.put("reason","流水版本与已核验的复盘不一致，请在收盘后同步并更新账本盈亏。");
        JSONArray current=cached.optJSONArray("localAttribution");
        if (current!=null) return out.put("rounds",current);
        JSONObject habits=cached.optJSONObject("habits");
        if (habits==null || !"ready".equals(habits.optString("state"))) return out.put("reason","请在收盘后更新账本盈亏，核对完整持仓轮次。");
        android.content.SharedPreferences migrated=context.getSharedPreferences("legacy-attribution-rounds",Context.MODE_PRIVATE);
        JSONObject recovered=new JSONObject(migrated.getString(key,"{}"));
        if (!revision.equals(recovered.optString("revision")) || !recovered.has("legacyUnresolved")) {
            try { recovered=history.recoverAttribution(key,revision,habits); }
            catch (org.json.JSONException | ArithmeticException | NumberFormatException malformedEvidence) { recovered=null; }
            if (recovered==null) return out.put("reason","旧版复盘与本机流水未能核对，请在收盘后同步并更新账本盈亏。");
            recovered.put("revision",revision);
            if (!sameAttributionSource(out)) return new JSONObject();
            migrated.edit().putString(key,recovered.toString()).apply();
        }
        return out.put("rounds",recovered.getJSONArray("rounds")).put("legacyTotal",recovered.getInt("legacyTotal"))
                .put("legacyUnresolved",recovered.getJSONArray("legacyUnresolved"));
    }

    boolean sameAttributionSource(JSONObject initial) throws Exception {
        JSONObject state=history.tzzbState("");
        return state.optBoolean("active") && initial.optString("account").equals(state.optString("activeKey"))
                && initial.optString("revision").equals(state.optString("revision"));
    }

    String reviewState() {
        JSONObject out = new JSONObject();
        try {
            JSONObject h = history.tzzbState("");
            if (!h.optBoolean("active") || h.optString("firstFlowDay").isEmpty()) return "{}";
            out.put("active", true).put("connected", auth.hasSession()).put("label", h.optString("label"))
                    .put("syncedTo", display(h.optString("queriedTo")))
                    .put("lastFlowDay", display(h.optString("lastFlowDay")));
            synchronized (this) {
                out.put("busy", busy).put("status", message).put("error", error);
            }
            String snapshot = reviews.getString(h.getString("activeKey"), "");
            if (!snapshot.isEmpty()) {
                JSONObject report = new JSONObject(snapshot);
                out.put("refreshSuggested", !h.optString("revision").equals(report.optString("revision")));
                report.remove("localTransfers");
                report.remove("localAttribution");
                out.put("report", report);
            }
        } catch (Exception ignored) { }
        return out.toString();
    }
    void reviewAccount() {
        start("正在核对账本盈亏及本机买卖轮次…", true, () -> {
            JSONObject h = history.tzzbState("");
            if (!h.optBoolean("active")) throw new Notice("请先在设置中同步要复盘的账本。");
            String key = h.getString("activeKey"), from = h.getString("firstFlowDay"), to = h.getString("queriedTo");
            if (display(from).isEmpty() || display(to).isEmpty()) throw new Notice("请先更新账本流水。");
            try (Session s = new Session()) {
                for (TzzbClient.Account a : s.read(TzzbClient::accounts)) {
                    if (!key.equals(a.key)) continue;
                    JSONObject pnl = s.read(c -> c.performance(a, from, to));
                    if (pnl.isNull("totalProfitLoss") && pnl.optJSONArray("netValueTrend") == null)
                        throw new Notice("投资账本未返回该区间的盈亏，请核对账本后重试。");
                    JSONObject closed = null;
                    try { closed = s.read(c -> c.closedStocks(a, display(from), display(to))); }
                    catch (TzzbClient.Unauthorized expired) { throw expired; }
                    catch (Exception unavailable) { check(); }
                    JSONObject report = TzzbPerformance.summarize(pnl, closed, from, to);
                    JSONObject habits = new JSONObject().put("state", "unavailable")
                            .put("reason", "请在收盘后把本机流水更新至今天，再核对期末持仓与完整买卖轮次。");
                    Calendar now = Calendar.getInstance(SHANGHAI);
                    if (today().equals(to) && (!PhoneMarket.session(now) || PhoneMarket.minutes(now) >= 900)) {
                        try {
                            JSONObject pos = s.read(c -> c.positions(a));
                            if (pos.optJSONArray("holdings") != null) {
                                TzzbClient.Page latest = s.read(c -> c.history(a, from, to, 1, 1));
                                String newest = latest.rows.length() == 0 ? "" : latest.rows.getJSONObject(0).optString("entryDate").replace("-", "");
                                if (h.optString("lastFlowDay").equals(newest) && latest.maxPage == h.optInt("flowCount")) {
                                    pos.put("complete", true).put("asOf", to);
                                    habits = history.habits(key, pos, to);
                                } else habits.put("reason", "账本最新流水与手机记录不同，请先同步后再复盘。");
                            }
                        } catch (TzzbClient.Unauthorized expired) { throw expired; }
                        catch (Exception unavailable) {
                            check();
                            habits.put("reason", "本次未能核对持仓和流水，可重新分析。");
                        }
                    }
                    JSONArray special = habits.optJSONArray("transferCandidates");
                    // A later offline/unfinished trading day can still display the previously reconciled local rounds.
                    if (!"ready".equals(habits.optString("state"))) {
                        String saved = reviews.getString(key, "");
                        JSONObject old = saved.isEmpty() ? null : new JSONObject(saved);
                        if (old != null && h.getString("revision").equals(old.optString("revision"))
                                && old.optJSONObject("habits") != null && "ready".equals(old.getJSONObject("habits").optString("state"))) {
                            habits = old.getJSONObject("habits");
                            special = old.optJSONArray("localTransfers");
                            report.put("localAttribution",old.optJSONArray("localAttribution"));
                        }
                    }
                    TzzbPerformance.addTransfers(report, closed, special);
                    if (special != null) report.put("localTransfers", special);
                    habits.remove("transferCandidates");
                    Object rounds=habits.remove("attributionRounds");
                    if (rounds instanceof JSONArray) report.put("localAttribution",rounds);
                    report.put("revision",h.getString("revision")).put("habits", habits).put("updatedAt", System.currentTimeMillis());
                    beginCommit();
                    JSONObject current = history.tzzbState("");
                    if (!current.optBoolean("active") || !key.equals(current.optString("activeKey")) ||
                            !h.getString("revision").equals(current.optString("revision")))
                        throw new Notice("成交来源已切换，请重新分析当前账本。");
                    if (!reviews.edit().putString(key, report.toString()).commit())
                        throw new Notice("未能保存账本复盘，请重试。");
                    return "账本复盘已更新。";
                }
                throw new Notice("本次授权未返回当前账本，请核对连接账户。");
            }
        });
    }
    void disconnect() {
        start("正在解除本机授权…", false, () -> {
            auth.disconnect();
            synchronized (this) { accounts = Collections.emptyList(); accountsLoaded = false; needsLogin = false; }
            prefs.edit().remove("mode").remove("verified").remove("lastAttempt").apply();
            return "已移除手机授权，已同步的本机记录仍可使用。";
        });
    }
    void useImported() {
        start("正在切换历史来源…", false, () -> {
            history.useImportedHistory();
            changed = true;
            return "分析已切回导入文件。";
        });
    }
    void setAuto(boolean enable) {
        prefs.edit().putBoolean("autoEnabled", enable).apply();
        notifyView(false);
    }
    void autoOnOpen() {
        if (!prefs.getBoolean("autoEnabled", true) || busy() || needsLogin || !auth.hasSession()) return;
        long now = System.currentTimeMillis();
        long since = now - prefs.getLong("lastAttempt", 0);
        if (since >= 0 && since < 15 * 60_000L) return;
        try {
            JSONObject h = history.tzzbState("");
            if (!h.optBoolean("active") || !h.optString("activeKey").equals(prefs.getString("verified", ""))) return;
        } catch (Exception e) { return; }
        sync(prefs.getString("mode", DEFAULT_ORDINARY), "");
    }
    void sync(String key, String from) {
        start("正在读取成交记录…", true, () -> {
            boolean follow = DEFAULT_ORDINARY.equals(key);
            if (!follow && (key == null || !key.matches("[0-9a-f]{64}"))) throw new Notice("请先选择要同步的账本。");
            prefs.edit().putLong("lastAttempt", System.currentTimeMillis()).apply();
            try (Session session = new Session()) {
                TzzbClient.Account account = null;
                List<TzzbClient.Account> found = load(session);
                String chosen = follow ? ordinaryKey(found, prefs.getString("verified", "")) : key;
                for (TzzbClient.Account a : found) if (chosen.equals(a.key)) { account = a; break; }
                if (account == null && follow) throw new Notice(chooseOrdinaryMessage(found));
                if (account == null) throw new Notice("本次授权未返回所选账本，请重新选择。");
                return syncAccount(session, account, key, from);
            }
        });
    }
    private String syncAccount(Session s, TzzbClient.Account a, String mode, String from) throws Exception {
        String result = download(s, a, from);
        SharedPreferences.Editor edit = prefs.edit().putString("verified", a.key).putString("mode", mode)
                .putLong("lastAttempt", System.currentTimeMillis());
        edit.apply();
        return result;
    }
    private String download(Session s, TzzbClient.Account a, String from) throws Exception {
        JSONObject prior = history.tzzbState(a.key);
        String end = today(), start = startDay(from, prior.optString("queriedTo"), end);
        TzzbClient.Page first = s.read(c -> c.history(a, start, end, 1, PAGE_SIZE));
        if (first.rows.length() == 0 && (prior.optInt("flowCount") == 0 || start.compareTo(prior.optString("queriedFrom")) <= 0))
            throw new Notice("所选账本在这个时段返回 0 条流水。已保留现有历史；可换选手工账户，或先在同花顺同步实盘账户。");
        try (TzzbHistory.Batch batch = history.beginTzzb(a.key, label(a), "manualId".equals(a.type), start, end)) {
            batch.addPage(first.rows);
            for (int p = 2; p <= first.maxPage; p++) {
                progress("正在读取第 " + p + " / " + first.maxPage + " 页…");
                final int current = p;
                TzzbClient.Page page = s.read(c -> c.history(a, start, end, current, PAGE_SIZE));
                if (page.maxPage != first.maxPage || page.count != first.count) throw changedDuringRead();
                batch.addPage(page.rows);
            }
            if (first.maxPage > 1) {
                TzzbClient.Page again = s.read(c -> c.history(a, start, end, 1, PAGE_SIZE));
                if (again.maxPage != first.maxPage || !again.rows.toString().equals(first.rows.toString())) throw changedDuringRead();
            }
            beginCommit();
            progress("正在保存到手机…");
            batch.commit();
            changed = true;
        }
        return "同步完成。此次核对 " + display(start) + " 至 " + display(end) + "。";
    }
    private static Notice changedDuringRead() { return new Notice("分页期间账本发生变化，本次未写入。请重新同步。"); }
}
