package cn.jiaoyijiancha.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Base64;
import android.view.View;
import android.os.Build;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.net.ssl.SSLException;

public final class MainActivity extends Activity {
    private static final String ORIGIN = "https://trade-check.invalid";
    private static final String PAGE = ORIGIN + "/index.html";
    private static final int PICK_SCREENSHOT = 20;
    private static final int PICK_HISTORY = 21;
    private static final int ALLOW_MARKET_ALERTS = 22;
    private static final int MARKET_NOTIFICATION_SETTINGS = 23;
    private final ExecutorService marketLoader = Executors.newSingleThreadExecutor();
    private Future<?> marketJob;
    private boolean openMarketPending;
    private boolean enablingMarketAlerts;
    private String marketAlertError;
    private final ExecutorService previewLoader = Executors.newSingleThreadExecutor();
    private final OrderScreenshot screenshotReader = new OrderScreenshot();
    private final ExecutorService analyst = Executors.newSingleThreadExecutor();
    private final ExecutorService historyIO = Executors.newSingleThreadExecutor();
    private final ExecutorService poolWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService journalReader = Executors.newSingleThreadExecutor();
    private final ExecutorService outcomeWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService cacheReader = Executors.newSingleThreadExecutor();
    private final ExecutorService attributionWorker = Executors.newSingleThreadExecutor();
    private Future<?> attributionRead;
    private final ExecutorService coachWorker = Executors.newSingleThreadExecutor();
    private final Object bridgeLock = new Object();
    private Future<?> journalRead;
    private int journalReadId;
    private Future<?> journalTradesRead;
    private int journalTradesReadId;
    private Future<?> monthlyRead, poolRead, accountRead;
    private DirectReview.Request coachRequest;
    private int coachRequestId;
    private DirectReview.Request poolRequest;
    private Future<?> poolTask;
    private PickLedger picks;
    private SharedPreferences pairing;
    private DirectReview direct;
    private MobileHistory history;
    private TzzbSync tzzb;
    private final TzzbSync.Listener ledgerListener = this::onLedgerChanged;
    private void onLedgerChanged(boolean dataChanged) {
        if (!ready || isFinishing() || isDestroyed()) return;
        if (dataChanged) {
            importStatus = "";
            call("ledgerUpdated()");
        } else call("tzzbChanged()");
    }
    private DecisionJournal journal;
    private volatile boolean importing;
    private volatile String importStatus = "";
    private Runnable cancelTransport;
    private Future<?> activeJob;
    private String activeId;
    private WebView web;
    private boolean ready;
    private boolean hasShare;
    private Uri screenshot;
    // Only the fields from this open share are kept in memory. A changed image must be read again.
    private byte[] recognizedHash;
    private JSONObject recognizedFields;
    private int revision;
    private int pickerRevision;
    private AlertDialog preview;
    private boolean openingPreview;
    private DirectReview.Request screenshotRequest;
    private Future<?> screenshotJob;
    private boolean resumed;
    private String pendingScreenshotResult;

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (!importing) tzzb.autoOnOpen();
        historyIO.execute(() -> {
            MonthlyLinkageJob.ensureScheduled(getApplicationContext());
            PickPoolJob.ensureScheduled(getApplicationContext());
        });
        MarketAlerts.reconcile(this);
        marketAlertSettingsChanged();
        if (pendingScreenshotResult != null) {
            call(pendingScreenshotResult);
            pendingScreenshotResult = null;
        }
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        HistoricalQuoteCache.INSTANCE.storage(getCacheDir());
        pairing = getSharedPreferences("review_server", MODE_PRIVATE);
        direct = new DirectReview(getApplicationContext());
        history = new MobileHistory(getApplicationContext());
        tzzb = TzzbSync.get(this);
        tzzb.listen(ledgerListener);
        picks = new PickLedger(getApplicationContext());
        journal = DecisionJournal.open(this);
        getWindow().setStatusBarColor(Color.rgb(248, 250, 247));
        int sysUi = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 26) {
            getWindow().setNavigationBarColor(Color.rgb(250, 252, 249));
            sysUi |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(sysUi);
        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        web.setWebViewClient(new AssetClient());
        web.addJavascriptInterface(new AndroidHost(), "AndroidHost");
        setContentView(web);
        if (state != null && state.containsKey("review.revision")) {
            hasShare = state.getBoolean("review.hasShare");
            screenshot = state.getParcelable("review.source");
            revision = state.getInt("review.revision");
            pickerRevision = state.getInt("review.pickerRevision");
            openMarketPending = state.getBoolean("market.openPending");
            enablingMarketAlerts = state.getBoolean("market.requestingPermission");
        } else {
            handleIntent(getIntent());
        }
        web.loadUrl(PAGE);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("review.hasShare", hasShare);
        state.putParcelable("review.source", screenshot);
        state.putInt("review.revision", revision);
        state.putInt("review.pickerRevision", pickerRevision);
        state.putBoolean("market.openPending", openMarketPending);
        state.putBoolean("market.requestingPermission", enablingMarketAlerts);
    }

    private final class AssetClient extends WebViewClient {
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String path = uri.getPath();
            boolean brandMark = "/brand-mark.png".equals(path);
            if ("https".equals(uri.getScheme()) && "trade-check.invalid".equals(uri.getAuthority())
                    && path != null && (brandMark || path.matches("/[a-zA-Z0-9_-]+\\.(html|css|js)"))) {
                String mime = brandMark ? "image/png" : path.endsWith(".css") ? "text/css" :
                        path.endsWith(".js") ? "application/javascript" : "text/html";
                try {
                    InputStream body = getAssets().open(path.substring(1));
                    return new WebResourceResponse(mime, brandMark ? null : "UTF-8", body);
                } catch (IOException ignored) { }
            }
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null,
                    new ByteArrayInputStream(new byte[0]));
        }

        @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return true;
        }

        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return true;
        }

        @Override public void onPageFinished(WebView view, String url) {
            if (PAGE.equals(url) && !ready) {
                ready = true;
                if (openMarketPending) openMarketPage();
                else if (hasShare) startReview();
            }
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (isShareIntent(intent) || (intent != null && MarketAlerts.OPEN_MARKET.equals(intent.getAction()))) {
            setIntent(intent);
            handleIntent(intent);
        }
    }

    private void handleIntent(Intent intent) {
        openMarketPending = intent != null && MarketAlerts.OPEN_MARKET.equals(intent.getAction());
        if (openMarketPending) {
            if (ready) openMarketPage();
            return;
        }
        if (!isShareIntent(intent)) return;
        Uri image = null;
        try {
            image = singleImage(intent);
        } catch (RuntimeException ignored) {
            // Malformed external shares use the same manual-entry path as unreadable images.
        }
        setImage(image);
    }

    private void openMarketPage() {
        openMarketPending = false;
        call("openMarketRadar()");
    }

    private static boolean isShareIntent(Intent intent) {
        return intent != null && (Intent.ACTION_SEND.equals(intent.getAction())
                || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()));
    }

    // Android may mirror one URI in EXTRA_STREAM, ClipData and data. Accept a
    // single screenshot in any of them, but never pick one of two different files.
    static Uri singleImage(Intent intent) {
        String type = Intent.normalizeMimeType(intent.getType());
        if (type != null && !type.startsWith("image/") && !"*/*".equals(type)
                && !"application/octet-stream".equals(type)) return null;

        Uri uri = intent.getData();
        Bundle extras = intent.getExtras();
        Object stream = extras == null ? null : extras.get(Intent.EXTRA_STREAM);
        if (stream instanceof List<?>) {
            List<?> items = (List<?>) stream;
            if (items.size() != 1 || !(items.get(0) instanceof Uri)) return null;
            stream = items.get(0);
        }
        if (stream != null) {
            if (!(stream instanceof Uri) || (uri != null && !uri.equals(stream))) return null;
            uri = (Uri) stream;
        }
        ClipData clip = intent.getClipData();
        if (clip != null) {
            if (clip.getItemCount() != 1 || clip.getItemAt(0).getIntent() != null) return null;
            Uri clipped = clip.getItemAt(0).getUri();
            if (clipped != null) {
                if (uri != null && !uri.equals(clipped)) return null;
                uri = clipped;
            }
        }
        return uri != null && "content".equals(uri.getScheme()) && uri.getAuthority() != null ? uri : null;
    }

    private void setImage(Uri uri) {
        cancelActive();
        cancelScreenshotReview();
        revision++;
        recognizedHash = null;
        recognizedFields = null;
        if (preview != null) preview.dismiss();
        openingPreview = false;
        hasShare = true;
        screenshot = uri != null && "content".equals(uri.getScheme()) ? uri : null;
        if (ready) startReview();
    }

    private void startReview() {
        final int current = revision;
        call("newShare(" + (screenshot != null) + ")");
        if (screenshot == null) {
            call("shareFailed(false,'missing')");
            return;
        }
        screenshotReader.read(this, screenshot, new OrderScreenshot.Callback() {
            @Override public void onSuccess(OrderParser.Fields fields) {
                if (!isCurrent(current)) return;
                JSONObject data = new JSONObject();
                try {
                    data.put("code", fields.code);
                    data.put("side", fields.side);
                    data.put("price", fields.price);
                    data.put("quantity", fields.quantity);
                } catch (JSONException e) {
                    call("shareFailed(true,'ocr')");
                    return;
                }
                call("receiveFields(" + data + ")");
            }

            @Override public void onError(boolean hasImage, String reason) {
                if (isCurrent(current)) call("shareFailed(" + hasImage + "," + quoted(reason) + ")");
            }
        });
    }

    private boolean isCurrent(int current) {
        return revision == current && !isFinishing() && !isDestroyed();
    }

    private void call(String expression) {
        web.evaluateJavascript("window.tradeCheck && window.tradeCheck." + expression, null);
    }

    private static ReviewServer parsePairing(String code) throws Exception {
        if (code == null || code.length() > 4096 || !code.startsWith("tradecheck1:")) {
            throw new IllegalArgumentException();
        }
        byte[] bytes = Base64.decode(code.substring("tradecheck1:".length()),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        JSONObject config = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        return new ReviewServer(config.getString("url"), config.getString("token"), config.getString("fingerprint"));
    }

    private void cancelActive() {
        if (activeJob != null) activeJob.cancel(true);
        if (cancelTransport != null) cancelTransport.run();
        cancelTransport = null;
        activeId = null;
        activeJob = null;
    }

    private void cancelScreenshotReview() {
        pendingScreenshotResult = null;
        if (screenshotRequest != null) screenshotRequest.cancel();
        if (screenshotJob != null) screenshotJob.cancel(true);
        screenshotRequest = null;
        screenshotJob = null;
    }

    private void cancelScreenshotReviewForKeyChange() {
        recognizedHash = null;
        recognizedFields = null;
        cancelForDataChange("手机密钥已变更，请重新点按分析。");
    }

    private void cancelForDataChange(String reason) {
        if (screenshotRequest == null && pendingScreenshotResult == null) return;
        cancelScreenshotReview();
        call("screenshotReviewFinished(null," + quoted(reason) + ")");
    }

    private void beginSharedReview(String amountLimit, String positionLimit, String lossBudget, String lossCostReserve) {
        if (isFinishing() || isDestroyed() || screenshotRequest != null) return;
        if (importing) { call("screenshotReviewFinished(null,'本机资料正在更新，请完成后再分析。')"); return; }
        if (screenshot == null) { call("screenshotReviewFinished(null,'请先选择委托截图。')"); return; }
        if (!direct.hasKey()) { call("screenshotReviewFinished(null,'请先在设置中保存手机 API Key。')"); return; }
        final JSONObject limits = new JSONObject();
        try {
            limits.put("amount", checkedLimit(amountLimit, 1e11)).put("position", checkedLimit(positionLimit, 100))
                    .put("lossBudget", PhoneAdvice.riskMoney(lossBudget)).put("lossCostReserve", PhoneAdvice.riskMoney(lossCostReserve));
        } catch (IllegalArgumentException | JSONException invalid) {
            call("screenshotReviewFinished(null,'请在设置中核对已保存的金额、仓位、亏损预算和费用预留。')");
            return;
        }
        startScreenshotReview(screenshot, revision, limits);
    }

    private static Object checkedLimit(String text, double maximum) {
        if (text == null || text.isEmpty()) return JSONObject.NULL;
        if (!text.matches("[0-9]{1,12}(?:\\.[0-9]{1,3})?")) throw new IllegalArgumentException();
        double value = Double.parseDouble(text);
        if (value <= 0 || value > maximum) throw new IllegalArgumentException();
        return value;
    }

    private void startScreenshotReview(Uri source, int current, JSONObject limits) {
        DirectReview.Request request = direct.newRequest();
        final byte[] savedHash = recognizedHash;
        final JSONObject savedFields = recognizedFields;
        cancelActive();
        screenshotRequest = request;
        call("screenshotReviewStarted()");
        screenshotJob = analyst.submit(() -> {
            OrderScreenshot.PreparedImage image = null;
            String report = null;
            String failure = null;
            try {
                image = OrderScreenshot.prepareForReview(getApplicationContext(), source);
                byte[] fingerprint;
                try { fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(image.bytes); }
                catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
                boolean reused = savedFields != null && Arrays.equals(savedHash, fingerprint);
                JSONObject fields = reused ? savedFields : request.readTicketImage(image.mimeType, image.bytes);
                String code = fields.optString("code", "");
                if (!reused && !code.isEmpty()) runOnUiThread(() -> {
                    if (isCurrent(current) && screenshotRequest == request) {
                        recognizedHash = fingerprint;
                        recognizedFields = fields;
                    }
                });
                JSONObject local = null;
                if (!Thread.currentThread().isInterrupted() && !HistoryLedger.exchange(code).isEmpty()) {
                    try { local = history.screenshotContextFor(code); }
                    catch (Exception unreadable) {
                        throw new IOException("未能读取已导入的成交记录或个股计划，请重新导入后再分析。");
                    }
                }
                JSONObject result = request.runScreenshot(fields, local, limits, reused);
                JSONObject meta = result.optJSONObject("meta");
                report = archived(result, meta == null ? null : meta.optJSONObject("imageOrder"));
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                if (image == null) failure = "无法读取或处理原图，请重新选择或裁剪后再试。";
                else if (e instanceof IOException) failure = userMessage((IOException) e, "截图分析失败，请稍后重试。");
                else failure = "截图分析失败，请稍后重试。";
            } finally {
                if (image != null) Arrays.fill(image.bytes, (byte) 0);
            }
            final String result = report;
            final String reason = failure;
            runOnUiThread(() -> {
                if (!isCurrent(current) || screenshotRequest != request) return;
                screenshotRequest = null;
                screenshotJob = null;
                String callback = result != null ? "screenshotReviewFinished(JSON.parse(" + quoted(result) + "),null)"
                        : "screenshotReviewFinished(null," + quoted(reason) + ")";
                if (resumed) call(callback);
                else pendingScreenshotResult = callback;
            });
        });
    }

    private static String quoted(String value) {
        return JSONObject.quote(value).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private String archived(JSONObject result, JSONObject order) {
        try {
            journal.record(result, order);
        } catch (JSONException | RuntimeException unavailable) {
            try { result.getJSONObject("meta").put("journalFailed", true); }
            catch (JSONException ignored) { }
        }
        return result.toString();
    }

    private void failAnalysis(String id, String reason) {
        call("analysisFailed(" + quoted(id) + "," + quoted(reason) + ")");
    }

    private boolean isPhoneMode() {
        return "phone".equals(pairing.getString("mode", pairing.contains("config") ? "computer" : "phone"));
    }

    private static String userMessage(Exception error, String fallback) {
        String detail = error.getMessage();
        if ((error instanceof IOException || error instanceof IllegalArgumentException)
                && detail != null && detail.length() <= 280
                && (detail.matches("^[\\u3400-\\u9fff].*") || detail.startsWith("OpenAI ") || detail.startsWith("GPT "))) return detail;
        return fallback;
    }

    private void settingsChanged() {
        if (ready && !isFinishing() && !isDestroyed()) call("settingsChanged()");
    }

    private void marketAlertSettingsChanged() {
        if (ready && !isFinishing() && !isDestroyed()) {
            call(marketAlertError == null ? "marketAlertSettingsChanged()"
                    : "marketAlertSettingsChanged(" + quoted(marketAlertError) + ")");
        }
    }

    private void refreshMarketRadar() {
        if (isFinishing() || isDestroyed() || marketJob != null) return;
        marketJob = marketLoader.submit(() -> {
            String result = null;
            try {
                JSONObject snapshot = MarketRadar.load(MonthlyLinkageStore.snapshot(this));
                if (snapshot != null) {
                    MarketAlerts.remember(this, snapshot);
                    result = snapshot.toString();
                }
            } catch (Exception unavailable) { }
            final String json = result;
            runOnUiThread(() -> {
                marketJob = null;
                if (isFinishing() || isDestroyed()) return;
                call(json == null ? "marketRadarResult(null,'未能取得市场行情，请检查网络后再刷新。')"
                        : "marketRadarResult(JSON.parse(" + quoted(json) + "),null)");
            });
        });
    }

    private void setMarketAlerts(boolean enable) {
        if (isFinishing() || isDestroyed()) return;
        marketAlertError = null;
        if (!enable) {
            enablingMarketAlerts = false;
            MarketAlerts.setEnabled(this, false);
            marketAlertSettingsChanged();
            return;
        }
        if (enablingMarketAlerts) return;
        enablingMarketAlerts = true;
        MarketAlerts.createChannel(this);
        if (MarketAlerts.needsPermission(this) && (!marketPermissionPrefs().getBoolean("asked", false)
                || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, ALLOW_MARKET_ALERTS);
        } else if (!MarketAlerts.permitted(this)) {
            Intent system;
            if (Build.VERSION.SDK_INT >= 26) {
                system = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            } else {
                system = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
            }
            try { startActivityForResult(system, MARKET_NOTIFICATION_SETTINGS); }
            catch (ActivityNotFoundException | SecurityException unavailable) { completeMarketAlertRequest(); }
        } else {
            completeMarketAlertRequest();
        }
    }

    private SharedPreferences marketPermissionPrefs() {
        return getSharedPreferences("market_alerts", MODE_PRIVATE);
    }

    private void completeMarketAlertRequest() {
        if (!enablingMarketAlerts) return;
        enablingMarketAlerts = false;
        if (!MarketAlerts.permitted(this)) {
            marketAlertError = "系统通知未开启。可在本机通知设置中允许「市场信号变化」后再开启提醒。";
        } else if (!MarketAlerts.setEnabled(this, true)) {
            marketAlertError = "系统暂未接受后台提醒任务，请稍后重试。";
        }
        marketAlertSettingsChanged();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == ALLOW_MARKET_ALERTS) {
            if (results.length > 0) marketPermissionPrefs().edit().putBoolean("asked", true).apply();
            completeMarketAlertRequest();
        }
    }

    private void editKey() {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setHint("OpenAI API Key");
        field.setSaveEnabled(false);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1024)});
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            field.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        }
        FrameLayout frame = new FrameLayout(this);
        int margin = (int) (24 * getResources().getDisplayMetrics().density);
        frame.setPadding(margin, 0, margin, 0);
        frame.addView(field);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(direct.hasKey() ? "更换 OpenAI API Key" : "添加 OpenAI API Key")
                .setMessage("请输入你自己的新密钥。密钥由本机加密保存，用于向 OpenAI 请求分析；使用量计入你的 API 账户。")
                .setView(frame).setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d -> field.getText().clear());
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String key = field.getText().toString().trim();
            if (key.isEmpty()) { field.setError("请输入新密钥"); return; }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            field.setEnabled(false);
            dialog.setCancelable(false);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
            historyIO.execute(() -> {
                String failure = null;
                try { direct.saveKey(key); }
                catch (Exception e) { failure = userMessage(e, "未能在手机上保存密钥，请重试。"); }
                final String error = failure;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (error == null) {
                        cancelActive();
                        cancelScreenshotReviewForKeyChange();
                        dialog.dismiss();
                        settingsChanged();
                    } else {
                        dialog.setCancelable(true);
                        field.setEnabled(true);
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                        field.setError(error);
                    }
                });
            });
        }));
        dialog.show();
    }

    private void changeLocalData(Uri source, boolean clearKey) {
        if (!clearKey && tzzb.busy()) { message("请等待账本操作完成。"); return; }
        if (importing) { message("请等待当前操作完成。"); return; }
        cancelActive();
        if (clearKey) cancelScreenshotReviewForKeyChange();
        else cancelForDataChange("本机成交记录或计划已变更，请更新完成后重新分析。");
        importing = true;
        importStatus = source != null ? "正在读取文件并核对交易记录…" : "正在清除…";
        settingsChanged();
        historyIO.execute(() -> {
            String failure = null;
            try {
                if (source != null) history.importFile(source);
                else if (clearKey) direct.clearKey();
                else { history.clear(); tzzb.clearReviews(); }
            } catch (Exception e) {
                failure = userMessage(e, source != null ? "导入失败，请检查文件格式、内容或访问权限。" : "清除失败，请重试。");
            }
            final String error = failure;
            runOnUiThread(() -> {
                importing = false;
                importStatus = error == null ? "" : error;
                if (isFinishing() || isDestroyed()) return;
                settingsChanged();
                message(error == null ? (source == null ? "已清除" : "已导入") : error);
            });
        });
    }

    private static String serverError(ReviewServer.Reply reply) {
        try {
            String text = new JSONObject(reply.body).optString("error", "").trim();
            if (!text.isEmpty() && text.length() <= 1024) return text;
        } catch (JSONException ignored) { }
        if (reply.status == 401 || reply.status == 403) return "配对凭证已失效，请重新粘贴电脑端的配对码。";
        if (reply.status == 429 || reply.status == 503) return "电脑服务暂时繁忙，请稍后重试。";
        if (reply.status >= 300 && reply.status < 400) return "配对地址发生跳转，请用电脑端显示的新地址重新配对。";
        return "电脑服务返回错误（HTTP " + reply.status + "），请检查电脑端状态后重试。";
    }

    private JSONObject loadPairedRadar() throws JSONException, java.io.InterruptedIOException {
        JSONObject snapshot = null;
        try {
            snapshot = MarketRadar.load(MonthlyLinkageStore.snapshot(this));
        } catch (java.io.InterruptedIOException cancelled) {
            throw cancelled;
        } catch (Exception unavailable) { }
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
        if (snapshot != null) MarketAlerts.remember(this, snapshot);
        return ReviewEnvironment.radarAt(snapshot, System.currentTimeMillis());
    }

    private static JSONObject payoffPending(String code, String reason) throws JSONException {
        return new JSONObject().put("code", code).put("available", false).put("qualified", false)
                .put("reason", reason).put("summary", "观察。" + reason);
    }

    private static JSONObject pairedQuote(JSONObject quotes, String symbol, long now) {
        JSONObject data = quotes == null || quotes.optInt("rc", -1) != 0 ? null : quotes.optJSONObject("data");
        JSONArray rows = data == null || data.optInt("total", -1) != 1 ? null : data.optJSONArray("diff");
        JSONObject quote = rows == null || rows.length() != 1 ? null : rows.optJSONObject(0);
        if (quote == null || !symbol.substring(2).equals(quote.optString("f12"))
                || quote.optInt("f13", -1) != (symbol.startsWith("sh") ? 1 : 0)) return null;
        double last = quote.optDouble("f2"), previous = quote.optDouble("f18");
        long stamp = quote.optLong("f124", 0) * 1000L;
        return MarketAlertPolicy.duringTrading(now) && PhoneMarket.comparableSnapshot(stamp, now, 180000)
                && last > 0 && previous > 0 && !Double.isInfinite(last) && !Double.isInfinite(previous) ? quote : null;
    }

    static JSONObject pairedPayoff(JSONObject order, JSONObject quotes, JSONObject daily, long now) throws JSONException {
        String code = order.optString("code");
        if (!"限价".equals(order.optString("type")) || !(order.optDouble("price") > 0))
            return payoffPending(code, "限价入场价尚未确定。");
        if (!MarketAlertPolicy.duringTrading(now)) return payoffPending(code, "连续竞价时再核对入场价与风险空间。");
        String symbol;
        try { symbol = PhoneMarket.symbol(code); }
        catch (IOException unsupported) { return payoffPending(code, "证券代码尚未核实。"); }
        JSONObject quote = pairedQuote(quotes, symbol, now);
        if (quote == null) return payoffPending(code, "现价、昨收或报价时点未通过同股核对。");
        long at = quote.optLong("f124", 0) * 1000L;
        double last = quote.optDouble("f2"), previous = quote.optDouble("f18");
        JSONObject result = ScreenerPayoff.measure(daily, symbol, order.getDouble("price"), last, previous,
                Double.NaN, at, now);
        return result.put("code", code).put("quoteAsOf", PhoneMarket.iso(at)).put("priceAsOf", PhoneMarket.iso(at)).put("priceBasis", "委托限价")
                .put("last", last).put("previousClose", previous);
    }

    private static JSONObject loadPairedPayoff(JSONObject order) throws JSONException, java.io.InterruptedIOException {
        String code = order.optString("code");
        long now = System.currentTimeMillis();
        if (!"限价".equals(order.optString("type")) || !MarketAlertPolicy.duringTrading(now))
            return pairedPayoff(order, null, null, now);
        String symbol;
        try { symbol = PhoneMarket.symbol(code); }
        catch (IOException unsupported) { return payoffPending(code, "证券代码尚未核实。"); }
        long deadline = System.nanoTime() + 5_000_000_000L;
        String secid = (symbol.startsWith("sh") ? "1." : "0.") + code;
        JSONObject quote = SectorMembers.read("https://push2.eastmoney.com/api/qt/clist/get?pn=1&pz=1&np=1&fltt=2&fs=i:"
                + secid + "&fields=f2,f12,f13,f18,f124", deadline);
        long checkedAt = System.currentTimeMillis();
        JSONObject row = pairedQuote(quote, symbol, checkedAt);
        if (row == null) return payoffPending(code, "现价、昨收或报价时点未通过同股核对。");
        HistoricalQuoteCache.observe(symbol, row.getDouble("f2"), row.getDouble("f18"), row.getLong("f124") * 1000L, checkedAt);
        JSONObject history = SectorMembers.read(ScreenerPayoff.url(symbol), deadline);
        return pairedPayoff(order, quote, history, System.currentTimeMillis());
    }

    static void applyPairedPayoff(JSONObject response, JSONObject order, JSONObject local, long now) throws JSONException {
        if (!"买入".equals(order.optString("side"))) return;
        String code = order.optString("code");
        JSONObject meta = response.getJSONObject("meta"), remote = meta.optJSONObject("orderPayoff");
        JSONObject finalPayoff = remote;
        String hold = "";
        boolean fresh = local != null && MarketAlertPolicy.duringTrading(now)
                && PhoneMarket.comparableSnapshot(TradeTiming.timestamp(local.optString("quoteAsOf")), now, 180000);
        if (local == null || !local.optBoolean("available") || !fresh) {
            finalPayoff = local != null && !local.optBoolean("available") ? local : payoffPending(code, "盈亏比行情已过期，请刷新后复核。");
            hold = finalPayoff.optString("reason");
        } else if (remote == null || !code.equals(remote.optString("code"))) {
            finalPayoff = local;
            hold = "电脑端尚未确认此单的盈亏比与笔记目标，请更新配对服务后复核。";
        } else if (!remote.optBoolean("available")) {
            hold = remote.optString("reason", "电脑端未能确认当前的参考目标或失效位。");
        } else if (!local.optString("asOf").equals(remote.optString("asOf")) || !local.optString("from").equals(remote.optString("from"))
                || !local.optString("quoteAsOf").equals(remote.optString("quoteAsOf", remote.optString("priceAsOf")))
                || remote.optDouble("entry") != local.optDouble("entry") || remote.optDouble("stop") != local.optDouble("stop")
                || !(remote.optDouble("target") <= local.optDouble("target"))) {
            finalPayoff = payoffPending(code, "手机与电脑核对到的价位或行情时点不一致。");
            hold = finalPayoff.getString("reason");
        } else if (!local.optBoolean("qualified") || !remote.optBoolean("qualified") || remote.optBoolean("observationOnly")) {
            hold = "按当前限价与已核实的目标，潜在上行空间未达到下行空间的两倍。";
        }
        meta.put("orderPayoff", finalPayoff);
        if (hold.isEmpty()) return;
        JSONObject radar = meta.optJSONObject("marketRadar");
        boolean riskHold = radar != null && (radar.optBoolean("expired")
                || radar.optBoolean("alertable") && "risk".equals(radar.optString("state")) || ReboundCandidates.missing(radar, order));
        if (riskHold || "未调用（电脑规则核对）".equals(meta.optString("model"))) return;
        String reason = "本次新增 0 股。" + hold;
        response.put("advice", new JSONObject().put("decisionTitle", "观察，暂不买入").put("summary", reason)
                .put("market", "本单按入场价与历史价位所能核实的空间复核。")
                .put("history", "电脑端读取 " + meta.optInt("historyCount") + " 笔历史成交。")
                .put("actions", new JSONArray().put(reason))
                .put("limitations", new JSONArray().put("入场、目标和失效价按费用忽略情景估算。")));
    }

    static void applyPairedActivity(JSONObject response, JSONObject order, JSONObject activity, long now) throws JSONException {
        if (!"买入".equals(order.optString("side"))) return;
        JSONObject meta = response.getJSONObject("meta");
        if (activity == null || !order.optString("code").equals(activity.optString("code"))
                || !PhoneMarket.lastCompletedDay(now).equals(activity.optString("asOf"))) {
            activity = new JSONObject().put("state", "unknown").put("summary", "近期历史涨幅待核实，本次新增 0 股。");
        }
        meta.put("activityScreen", activity);
        if ("pass".equals(activity.optString("state"))) return;
        JSONObject prior = response.getJSONObject("advice");
        String reason = activity.optString("summary", "历史涨幅门槛未获确认。");
        JSONArray actions = new JSONArray().put("本次新增 0 股。");
        JSONObject rotation = prior.optJSONObject("rotation");
        if (rotation != null && !"未调用（电脑规则核对）".equals(meta.optString("model")))
            actions.put(rotation.getString("summary")).put(rotation.getString("holdingPlan"));
        if ("未调用（电脑规则核对）".equals(meta.optString("model"))) {
            JSONArray restrictions = prior.optJSONArray("actions");
            for (int i = 0; restrictions != null && i < restrictions.length(); i++) actions.put(restrictions.get(i));
        }
        response.put("advice", new JSONObject().put("decisionTitle", "block".equals(activity.optString("state"))
                        ? "历史涨幅未达标，暂停买入" : "历史涨幅待核实，暂不买入")
                .put("summary", reason).put("market", "按已完成交易日核对买入门槛。")
                .put("history", "电脑端读取 " + meta.optInt("historyCount") + " 笔历史成交。")
                .put("rotation", rotation).put("actions", actions).put("limitations", new JSONArray()));
    }

    // Older paired servers ignore the new market field and can still return an unrestricted buy.
    static void applyPairedRadar(JSONObject response, JSONObject order, JSONObject initial, long now) throws JSONException {
        JSONObject radar = ReviewEnvironment.radarAt(initial, now);
        JSONObject meta = response.getJSONObject("meta");
        JSONObject advice = response.getJSONObject("advice");
        JSONObject serverRadar = meta.optJSONObject("marketRadar");
        meta.put("marketRadar", radar);
        boolean expired = radar.optBoolean("expired");
        boolean risk = radar.optBoolean("alertable") && "risk".equals(radar.optString("state"));
        boolean missingLeader = ReboundCandidates.missing(radar, order);
        if (!"买入".equals(order.optString("side")) || !(risk || expired || missingLeader)) return;
        if (risk && serverRadar != null && "risk".equals(serverRadar.optString("state")) && serverRadar.optBoolean("alertable")
                && radar.optString("asOf").equals(serverRadar.optString("asOf"))
                && "未调用（电脑规则核对）".equals(meta.optString("model"))) return;
        String market = radar.optString("market");
        String reason = risk ? "大盘风险信号已触发，本次暂不新增（0%）。" : missingLeader ? ReboundCandidates.HOLD + " 本次新增 0 股。"
                : "市场扫描在等待电脑报告时已过期，本次暂不新增（0%）。";
        JSONObject rotation = missingLeader ? ReboundCandidates.rotation(radar, order) : null;
        OrderComparison.holdingContext(rotation,meta.optJSONObject("orderComparison"));
        JSONObject serverRotation = advice.optJSONObject("rotation");
        if (rotation != null && serverRotation != null && serverRadar != null && serverRadar.optInt("reboundRuleVersion") == 4
                && "未调用（电脑规则核对）".equals(meta.optString("model")) && radar.optString("asOf").equals(serverRadar.optString("asOf"))
                && serverRotation.optLong("validUntilMs") == rotation.optLong("validUntilMs") && serverRotation.opt("holdingPlan") instanceof String) {
            String plan = serverRotation.optString("holdingPlan").trim();
            if (!plan.isEmpty() && plan.length() <= 240) rotation.put("holdingPlan",plan);
        }
        JSONArray actions = new JSONArray();
        if (rotation == null) actions.put(reason).put(risk ? TradeStrategy.REVIEW_HOLDINGS : "刷新市场页后，再核对委托。");
        else actions.put(rotation.getString("summary")).put(rotation.getString("holdingPlan"));
        if ("未调用（电脑规则核对）".equals(meta.optString("model"))) {
            JSONArray restrictions = advice.optJSONArray("actions");
            for (int i = 0; restrictions != null && i < restrictions.length(); i++) actions.put(restrictions.get(i));
        }
        String title = rotation == null ? "暂不新增" : ReboundCandidates.title(rotation);
        response.put("advice", new JSONObject().put("decisionTitle", title).put("summary", reason).put("rotation", rotation)
                .put("market", market).put("actions", actions)
                .put("history", "电脑端读取 " + meta.optInt("historyCount") + " 笔历史成交。")
                .put("limitations", new JSONArray()));
    }

    private void analyzeOrder(String json, String id) {
        if (isFinishing() || isDestroyed() || id == null || id.isEmpty() || id.length() > 96) return;
        if (id.equals(activeId)) return;
        cancelScreenshotReview();
        cancelActive();
        if (json == null || json.length() > 16384) {
            failAnalysis(id, "委托信息过长，请缩短交易说明后重试。");
            return;
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 16384) {
            failAnalysis(id, "委托信息过长，请缩短交易说明后重试。");
            return;
        }
        String code;
        try {
            code = new JSONObject(json).getJSONObject("order").getString("code");
            if (!code.matches("[0-9]{6}")) throw new JSONException("code");
        } catch (JSONException e) {
            failAnalysis(id, "委托信息格式有误，请返回重新核对。");
            return;
        }
        boolean phone = isPhoneMode();
        if (phone && (importing || !direct.hasKey() || !history.hasHistory())) {
            failAnalysis(id, importing ? "正在导入历史，请稍后分析。" :
                    !direct.hasKey() ? "请先在设置中添加自己的 OpenAI API Key。" : "请先在设置中同步投资账本或导入成交记录。");
            return;
        }
        int current = revision;
        ReviewServer.Request computer;
        try {
            computer = phone ? null : parsePairing(pairing.getString("config", null)).new Request();
        } catch (Exception e) {
            failAnalysis(id, "请先粘贴电脑端的配对码。");
            return;
        }
        DirectReview.Request mobile = direct.newRequest();
        Runnable cancel = () -> { mobile.cancel(); if (computer != null) computer.cancel(); };
        activeId = id;
        cancelTransport = cancel;
        activeJob = analyst.submit(() -> {
            String result = null;
            String failure = null;
            try {
                if (phone) {
                    result = archived(mobile.run(json, history.contextFor(code)), new JSONObject(json).getJSONObject("order"));
                } else {
                    JSONObject ticket = new JSONObject(json), order = ticket.getJSONObject("order");
                    JSONObject activity = "买入".equals(order.optString("side")) ? ActivityScreen.load(code, System.currentTimeMillis()) : null;
                    if (activity != null) ticket.put("activityScreen", activity);
                    JSONObject radar = loadPairedRadar();
                    JSONObject payoff = "买入".equals(order.optString("side")) ? loadPairedPayoff(order) : null;
                    if (payoff != null) ticket.put("orderPayoff", payoff);
                    JSONObject comparison = mobile.pairedComparison(code,ReviewEnvironment.radarAt(radar,System.currentTimeMillis()));
                    ticket.put("orderComparison", ModelEvidence.orderComparison(comparison,true));
                    ticket.put("marketRadar", ModelEvidence.marketRadar(ReviewEnvironment.radarAt(radar, System.currentTimeMillis()), code, true));
                    JSONObject monthly = monthlyStock(code);
                    if (monthly != null) ticket.put("monthlyLinkage", monthly);
                    ReviewServer.Reply reply = computer.post(ticket.toString().getBytes(StandardCharsets.UTF_8));
                    if (reply.status >= 200 && reply.status < 300) {
                        JSONObject response = new JSONObject(reply.body);
                        response.getJSONObject("meta").put("orderComparison",comparison);
                        long returnedAt = System.currentTimeMillis();
                        applyPairedRadar(response, order, radar, returnedAt);
                        applyPairedPayoff(response, order, payoff, returnedAt);
                        applyPairedActivity(response, order, activity, returnedAt);
                        if (monthly != null) {
                            if ("ready".equals(monthly.optString("state"))
                                    && !monthly.optString("month").equals(MonthlyLinkageStore.month(returnedAt))) {
                                monthly.put("state", "stale");
                            }
                            response.getJSONObject("meta").put("monthlyLinkage", monthly);
                        }
                        result = archived(response, order);
                    } else {
                        failure = serverError(reply);
                    }
                }
            } catch (SSLException e) {
                failure = phone ? "无法验证远端服务的 HTTPS 连接，请检查设备时间和网络。" : "无法验证电脑端的安全连接，请核对配对码和设备时间。";
            } catch (SocketTimeoutException e) {
                failure = phone ? "手机请求超时，请检查网络后重试。" : "连接或分析超时，请检查电脑服务后重试。";
            } catch (JSONException e) {
                failure = phone ? "未能处理历史、行情或 GPT 的回复，请重新检查。" : "电脑端回复格式有误，请确认服务版本后重试。";
            } catch (Exception e) {
                failure = phone ? userMessage(e, "手机分析失败，请检查历史文件、网络与 Key 后重试。")
                        : "无法连接电脑服务，请确认手机与电脑网络互通、服务已启动，并检查防火墙。";
            }
            final String response = result;
            final String reason = failure;
            runOnUiThread(() -> {
                if (!isCurrent(current) || cancelTransport != cancel) return;
                activeJob = null;
                activeId = null;
                cancelTransport = null;
                if (response != null) {
                    call("analysisDone(" + quoted(id) + ",JSON.parse(" + quoted(response) + "))");
                } else {
                    failAnalysis(id, reason);
                }
            });
        });
    }

    private JSONObject monthlyStock(String code) {
        try {
            return MonthlyLinkageEvidence.forStock(MonthlyLinkageStore.snapshot(this), code,
                    MonthlyLinkageStore.month(System.currentTimeMillis()));
        } catch (JSONException | RuntimeException unavailable) {
            return null;
        }
    }

    private void poolResult(String data,String error,int requestId) {
        if (ready && !isFinishing() && !isDestroyed())
            call("pickPoolResult(JSON.parse("+quoted(data)+"),"+quoted(error)+","+requestId+")");
    }

    private void updatePool(String date,int requestId) {
        if (poolTask!=null && !poolTask.isDone()) {
            poolResult("null","选股中心正在更新，请稍候。",requestId);
            return;
        }
        DirectReview.Request model = date==null ? null : direct.newRequest();
        poolRequest = model;
        poolTask = poolWorker.submit(() -> {
            String error = "";
            String data = "null";
            try {
                if (model!=null) {
                    JSONObject screen = picks.current();
                    if (screen==null || !date.equals(screen.optString("date"))
                            || !PickLedger.reviewable(screen,System.currentTimeMillis()))
                        throw new IOException("这期名单已截止、已复核或暂无可选股票。");
                    JSONObject choice = model.reviewPool(screen);
                    picks.select(date,choice.getString("code"),choice.getString("reason"),System.currentTimeMillis());
                } else {
                    long now=System.currentTimeMillis();
                    PickPoolStore.refresh(this,picks,now);
                    if (!PickLedger.canRecord(PhoneMarket.lastCompletedDay(now),now))
                        error="正在交易时段。这里显示已保存的收盘研究，可到大盘页查看盘中核验。";
                }
            } catch (IOException | IllegalArgumentException problem) {
                error=problem.getMessage()==null ? "更新未完成，请稍后重试。" : problem.getMessage();
            } catch (Exception problem) { error="选股数据暂时无法核实，请稍后重试。"; }
            if (model==null && !Thread.currentThread().isInterrupted()) {
                try { picks.settle(System.currentTimeMillis()); }
                catch (Exception unavailable) { if (error.isEmpty()) error="复盘行情尚未取得，已保存的名单可继续查看。"; }
            }
            try { data=PickPoolStore.view(this,picks,direct).toString(); }
            catch (Exception unreadable) { if (error.isEmpty()) error="本机选股记录暂时无法读取。"; }
            final String reply=data, message=error;
            runOnUiThread(() -> poolResult(reply,message,requestId));
        });
    }

    private final class AndroidHost {
        @JavascriptInterface public void refreshScreenshotAlternatives(String basisJson,int requestId) {
            cacheReader.execute(() -> {
                JSONObject updated = null;
                try {
                    long now = System.currentTimeMillis();
                    String date = OrderAlternatives.closeDate(now);
                    if (!date.isEmpty() && basisJson != null && basisJson.length() <= 2048) {
                        JSONObject basis = new JSONObject(basisJson);
                        if (date.equals(basis.optString("date")))
                            updated = OrderAlternatives.recheckClose(basis,PickPoolStore.cachedClose(MainActivity.this,date),now);
                    }
                } catch (JSONException | RuntimeException unavailable) { /* Leave the original report in place. */ }
                String json = updated == null ? "null" : updated.toString();
                String callback = "window.OrderAlternatives && window.OrderAlternatives.receive("+requestId+",JSON.parse("+quoted(json)+"))";
                runOnUiThread(() -> {
                    if (ready && !isFinishing() && !isDestroyed()) web.evaluateJavascript(callback,null);
                });
            });
        }

        @JavascriptInterface public void requestPickPoolCache(int requestId) {
            synchronized (bridgeLock) {
                if (poolRead != null) poolRead.cancel(false);
                poolRead = cacheReader.submit(() -> {
                    String data = "null", error = "";
                    try { data = PickPoolStore.view(MainActivity.this,picks,direct).toString(); }
                    catch (Exception unreadable) { error = "本机选股记录暂时无法读取。"; }
                    String callback = "window.PickPool && window.PickPool.cacheResult(JSON.parse("
                            + quoted(data) + ")," + quoted(error) + "," + requestId + ")";
                    runOnUiThread(() -> {
                        if (ready && !isFinishing() && !isDestroyed()) web.evaluateJavascript(callback,null);
                    });
                });
            }
        }

        @JavascriptInterface public String pickPoolCached() {
            try { return PickPoolStore.view(MainActivity.this,picks,direct).toString(); }
            catch (Exception unreadable) { return ""; }
        }
        @JavascriptInterface public void refreshPickPool(int requestId) {
            runOnUiThread(() -> updatePool(null,requestId));
        }
        @JavascriptInterface public void forgetShareForManualOrder() {
            runOnUiThread(() -> {
                MainActivity.this.cancelActive();
                MainActivity.this.cancelScreenshotReview();
                revision++;
                hasShare=false;
                screenshot=null;
                recognizedHash=null;
                recognizedFields=null;
                if (preview!=null) preview.dismiss();
                openingPreview=false;
            });
        }
        @JavascriptInterface public void reviewPickPool(String date,int requestId) {
            if (date!=null && date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
                runOnUiThread(() -> updatePool(date,requestId));
        }
        @JavascriptInterface public void lookupMonthlyLinkage(String code, int requestId) {
            if (code == null || !(code.isEmpty() || code.matches("[0-9]{6}"))) return;
            synchronized (bridgeLock) {
                if (monthlyRead != null) monthlyRead.cancel(false);
                monthlyRead = cacheReader.submit(() -> {
                    JSONObject data = new JSONObject();
                    try {
                        JSONObject snapshot = MonthlyLinkageStore.snapshot(MainActivity.this);
                        String month = MonthlyLinkageStore.month(System.currentTimeMillis());
                        JSONObject counts = snapshot == null ? null : snapshot.optJSONObject("coverage");
                        if (counts != null && snapshot.optString("month").compareTo(month) <= 0) {
                            boolean older = !month.equals(snapshot.optString("month"));
                            data.put("coverage", snapshot.optString("month") + " 期 · 收益数据截至 " + snapshot.optString("asOf")
                                    + " · " + counts.optInt("sectors") + " 个细分行业、" + counts.optInt("stocks") + " 只股票"
                                    + (older ? "。本月数据待更新。" : "。"));
                        }
                        if (!code.isEmpty()) data.put("stock", MonthlyLinkageEvidence.forStock(snapshot, code, month));
                    } catch (JSONException | RuntimeException unavailable) { /* The view renders missing coverage. */ }
                    final String message = "monthlyLookupResult(" + requestId + ",JSON.parse(" + quoted(data.toString()) + "))";
                    runOnUiThread(() -> { if (ready && !isFinishing() && !isDestroyed()) call(message); });
                });
            }
        }

        @JavascriptInterface public void marketRadarRefresh() {
            runOnUiThread(MainActivity.this::refreshMarketRadar);
        }

        @JavascriptInterface public String marketRadarCached() { return MarketAlerts.cached(MainActivity.this); }

        @JavascriptInterface public String marketAlertSettings() { return MarketAlerts.settings(MainActivity.this); }

        @JavascriptInterface public void setMarketAlerts(boolean enable) {
            runOnUiThread(() -> MainActivity.this.setMarketAlerts(enable));
        }

        @JavascriptInterface public void requestJournalPage(String mode, String from, String to, String label, long before, int requestId) {
            synchronized (bridgeLock) {
                if (journalRead != null) journalRead.cancel(true);
                journalReadId = requestId;
                journalRead = journalReader.submit(() -> {
                    String payload = "null", error = "";
                    try {
                        JSONObject page = journal.page(before, from, to);
                        JSONObject snapshot = new JSONObject().put("page", page);
                        if (before == 0) {
                            final int generation;
                            synchronized (MobileHistory.COMMIT) { generation = MobileHistory.generation; }
                            JSONObject overview = history.periodOverview(from, to);
                            if ("all".equals(mode)) {
                                JSONObject totals = history.realizedOverview();
                                if (totals != null && overview != null) {
                                    for (java.util.Iterator<String> it = totals.keys(); it.hasNext();) {
                                        String field = it.next();
                                        overview.put(field, totals.get(field));
                                    }
                                } else if (totals != null) overview = totals;
                            }
                            snapshot.put("overview", overview == null ? JSONObject.NULL : overview);
                            snapshot.put("coach", JournalCoach.localDiagnosis(mode, label == null ? "" : label,
                                    overview, page.optJSONArray("items"), page.optJSONObject("summary")));
                            snapshot.put("account", new JSONObject(tzzb.reviewState()));
                            synchronized (MobileHistory.COMMIT) {
                                if (generation != MobileHistory.generation) throw new IOException("账本已变化，请刷新复盘。");
                            }
                        }
                        payload = snapshot.toString();
                    } catch (InterruptedException cancelled) { return; }
                    catch (Exception unreadable) { error = "未能读取本机复盘记录，请重试。"; }
                    if (Thread.currentThread().isInterrupted()) return;
                    postReadResult("journalPageResult", requestId, payload, error);
                });
            }
        }

        @JavascriptInterface public void cancelJournalPage(int requestId) {
            synchronized (bridgeLock) {
                if (journalRead != null && journalReadId == requestId) journalRead.cancel(true);
            }
        }

        @JavascriptInterface public void requestJournalTrades(String from, String to, int offset, int requestId) {
            synchronized (bridgeLock) {
                if (journalTradesRead != null) journalTradesRead.cancel(true);
                journalTradesReadId = requestId;
                journalTradesRead = journalReader.submit(() -> {
                    String payload = "null", error = "";
                    try { payload = history.journalTrades(from, to, offset).toString(); }
                    catch (InterruptedException cancelled) { return; }
                    catch (Exception unreadable) { error = "未能读取本期成交明细，请刷新后重试。"; }
                    if (!Thread.currentThread().isInterrupted()) postReadResult("journalTradesResult", requestId, payload, error);
                });
            }
        }

        @JavascriptInterface public void cancelJournalTrades(int requestId) {
            synchronized (bridgeLock) {
                if (journalTradesRead != null && journalTradesReadId == requestId) journalTradesRead.cancel(true);
            }
        }

        @JavascriptInterface public void requestLedgerReviewState(int requestId) {
            synchronized (bridgeLock) {
                if (accountRead != null) accountRead.cancel(false);
                accountRead = cacheReader.submit(() -> postReadResult("ledgerReviewStateResult", requestId, tzzb.reviewState(), ""));
            }
        }

        @JavascriptInterface public void requestScreenshotOutcomes(String from,String to,boolean retry,int requestId) {
            journalReader.submit(() -> {
                try {
                    long now=System.currentTimeMillis();
                    if (retry) ScreenshotOutcomeStore.retryMissing(journal,from,to,now);
                    boolean due=ScreenshotOutcomeStore.due(journal,now);
                    JSONObject cached=ScreenshotOutcomeStore.page(journal,from,to).put("updating",due);
                    postReadResult("screenshotOutcomesResult",requestId,cached.toString(),"");
                    if (due && !outcomeWorker.isShutdown()) outcomeWorker.submit(() -> {
                        try {
                            ScreenshotOutcomeStore.refresh(journal,System.currentTimeMillis());
                            JSONObject result=ScreenshotOutcomeStore.page(journal,from,to);
                            postReadResult("screenshotOutcomesResult",requestId,result.toString(),"");
                        } catch (Exception unavailable) {
                            postReadResult("screenshotOutcomesResult",requestId,cached.toString(),"公开行情更新暂未完成");
                        }
                    });
                } catch (Exception unavailable) {
                    postReadResult("screenshotOutcomesResult",requestId,"null","本机对照记录暂时无法读取");
                }
            });
        }

        @JavascriptInterface public void requestExposureAttribution(String from,String to,boolean update,int requestId) {
            synchronized (bridgeLock) {
                if (attributionRead!=null) attributionRead.cancel(true);
                attributionRead=attributionWorker.submit(()->{
                    try {
                        JSONObject report=ExposureAttribution.run(MainActivity.this,tzzb,from,to,update);
                        if (!Thread.currentThread().isInterrupted())
                            postReadResult("exposureAttributionResult",requestId,report.toString(),"");
                    } catch (Exception failure) {
                        if (!Thread.currentThread().isInterrupted())
                            postReadResult("exposureAttributionResult",requestId,"null","归因记录或行情暂时无法读取");
                    }
                });
            }
        }
        @JavascriptInterface public void cancelExposureAttribution() {
            synchronized (bridgeLock) { if (attributionRead!=null) attributionRead.cancel(true); }
        }

        private void postReadResult(String callback, int requestId, String payload, String error) {
            String command = callback + "(" + requestId + ",JSON.parse(" + quoted(payload) + ")," + quoted(error) + ")";
            runOnUiThread(() -> { if (ready && !isFinishing() && !isDestroyed()) call(command); });
        }

        @JavascriptInterface public String realizedOverview() {
            try {
                JSONObject overview = history.realizedOverview();
                return overview == null ? "null" : overview.toString();
            } catch (Exception unreadable) { return ""; }
        }

        @JavascriptInterface public String realizedOverviewRange(String from, String to) {
            try {
                JSONObject overview = history.periodOverview(from, to);
                return overview == null ? "null" : overview.toString();
            } catch (Exception unreadable) { return ""; }
        }

        @JavascriptInterface public String decisionPage(long before) {
            try { return journal.page(before).toString(); }
            catch (JSONException | RuntimeException e) { return ""; }
        }

        @JavascriptInterface public String decisionPageRange(long before, String from, String to) {
            try { return journal.page(before, from, to).toString(); }
            catch (JSONException | RuntimeException e) { return ""; }
        }

        @JavascriptInterface public String journalCoachLocal(String mode, String from, String to, String label) {
            try {
                JSONObject overview = history.periodOverview(from, to);
                JSONObject page = journal.page(0, from, to);
                return JournalCoach.localDiagnosis(mode, label == null ? "" : label, overview,
                        page.optJSONArray("items"), page.optJSONObject("summary")).toString();
            } catch (Exception e) { return ""; }
        }

        @JavascriptInterface public void cancelJournalAi(int requestId) {
            synchronized (bridgeLock) {
                if (coachRequest != null && (requestId <= 0 || coachRequestId == requestId)) {
                    coachRequest.cancel();
                    coachRequest = null;
                }
            }
        }

        @JavascriptInterface public void reviewJournalAi(String mode, String from, String to, String label, int requestId) {
            final DirectReview.Request req = direct.newRequest();
            synchronized (bridgeLock) {
                if (coachRequest != null) coachRequest.cancel();
                coachRequest = req;
                coachRequestId = requestId;
            }
            coachWorker.execute(() -> {
                String data = "null", err = "";
                try {
                    JSONObject overview = history.periodOverview(from, to);
                    JSONObject page = journal.page(0, from, to);
                    JSONObject decSummary = page.optJSONObject("summary");
                    JSONArray decItems = page.optJSONArray("items"), slimDec = new JSONArray();
                    for (int i = 0; decItems != null && i < Math.min(25, decItems.length()); i++) {
                        JSONObject d = decItems.optJSONObject(i);
                        if (d == null) continue;
                        JSONObject st = d.optJSONObject("strategy");
                        slimDec.put(new JSONObject()
                                .put("at", d.optString("at"))
                                .put("code", d.optString("code"))
                                .put("name", d.optString("name"))
                                .put("side", d.optString("side"))
                                .put("price", d.opt("price"))
                                .put("quantity", d.opt("quantity"))
                                .put("adviceTitle", st != null ? st.optString("decision") : d.optString("title"))
                                .put("advisedShares", st != null ? st.opt("shares") : JSONObject.NULL)
                                .put("fillShares", d.opt("fillShares")).put("fillTiming", d.opt("fillTiming"))
                                .put("executionCheck", DecisionJournal.executionCheck(d))
                                .put("execution", d.optString("execution")));
                    }
                    JSONArray tradeArr = overview == null ? null : overview.optJSONArray("trades");
                    int tradeCount = tradeArr == null ? 0 : tradeArr.length();
                    int totalDec = decSummary != null ? decSummary.optInt("total") : slimDec.length();
                    if (tradeCount == 0 && totalDec == 0) {
                        throw new IOException("该周期暂无成交明细或委托记录可供 GPT 复盘。");
                    }
                    JSONObject ctx = new JSONObject()
                            .put("periodMode", mode)
                            .put("periodLabel", label == null ? "" : label)
                            .put("from", from == null ? "" : from)
                            .put("to", to == null ? "" : to)
                            .put("decisionSummary", decSummary)
                            .put("decisionsSampled", totalDec > slimDec.length())
                            .put("decisions", slimDec);
                    if (overview != null) {
                        JSONObject coverage = overview.optJSONObject("coverage");
                        JSONObject act = overview.optJSONObject("activity");
                        int fullFills = act == null ? tradeCount : act.optInt("buyFills") + act.optInt("sellFills");
                        if (coverage != null) ctx.put("rangeState", coverage.optString("rangeState"));
                        ctx.put("activity", act)
                                .put("behavior", overview.optJSONObject("behavior"))
                                .put("tradesTotal", fullFills)
                                .put("tradesIncluded", tradeCount)
                                .put("tradesSampled", fullFills > tradeCount)
                                .put("trades", tradeArr);
                        if (!overview.isNull("netYuan")) ctx.put("realizedNetYuan", overview.opt("netYuan"));
                    }
                    JSONObject ai = req.reviewJournalPeriod(ctx);
                    data = ai.toString();
                } catch (InterruptedException cancelled) {
                    return;
                } catch (IOException problem) {
                    err = problem.getMessage() == null ? "未能完成周期复盘，请重试。" : problem.getMessage();
                } catch (Exception problem) {
                    err = "周期复盘处理异常，请稍后重试。";
                } finally {
                    synchronized (bridgeLock) {
                        if (coachRequest == req) coachRequest = null;
                    }
                }
                final String payload = data, errMsg = err;
                runOnUiThread(() -> {
                    if (ready && !isFinishing() && !isDestroyed()) {
                        call("journalCoachAiResult(" + requestId + "," + payload + "," + quoted(errMsg) + ")");
                    }
                });
            });
        }

        @JavascriptInterface public boolean markDecision(long id, String state) {
            try { return journal.mark(id, state); }
            catch (RuntimeException e) { return false; }
        }

        @JavascriptInterface public boolean markDecisionFill(long id, String state, long quantity, String timing) {
            try { return journal.mark(id, state, quantity, timing); }
            catch (RuntimeException e) { return false; }
        }

        @JavascriptInterface public String mobileSettings() {
            JSONObject config = new JSONObject();
            try {
                config.put("mode", isPhoneMode() ? "phone" : "computer");
                config.put("reviewModel", direct.reviewModel());
                config.put("paired", isPaired());
                config.put("hasKey", direct.hasKey());
                config.put("hasHistory", !importing && history.hasHistory());
                String stored = importing ? "" : history.status();
                config.put("historyStatus", importStatus.isEmpty() ? stored : importStatus + (stored.isEmpty() ? "" : " " + stored));
            } catch (JSONException ignored) { }
            return config.toString();
        }

        @JavascriptInterface public String tzzbState() { return tzzb.state(); }
        @JavascriptInterface public String ledgerReviewState() { return tzzb.reviewState(); }
        @JavascriptInterface public void reviewLedger() { runOnUiThread(() -> { if (!importing) tzzb.reviewAccount(); }); }
        @JavascriptInterface public void connectTzzb() { runOnUiThread(tzzb::connect); }
        @JavascriptInterface public void listTzzb() { runOnUiThread(tzzb::listAccounts); }
        @JavascriptInterface public void syncTzzb(String key, String from) {
            runOnUiThread(() -> { if (!importing) tzzb.sync(key, from); });
        }
        @JavascriptInterface public void cancelTzzb() { runOnUiThread(tzzb::cancel); }
        @JavascriptInterface public void disconnectTzzb() { runOnUiThread(tzzb::disconnect); }
        @JavascriptInterface public void setTzzbAuto(boolean enabled) { runOnUiThread(() -> tzzb.setAuto(enabled)); }
        @JavascriptInterface public void useImportedTzzb() { runOnUiThread(() -> { if (!importing) tzzb.useImported(); }); }

        @JavascriptInterface public boolean setReviewMode(String mode) {
            if (!"phone".equals(mode) && !"computer".equals(mode)) return false;
            boolean saved = pairing.edit().putString("mode", mode).commit();
            if (saved) runOnUiThread(MainActivity.this::cancelActive);
            return saved;
        }

        @JavascriptInterface public boolean setReviewModel(String model) {
            return direct.setReviewModel(model);
        }

        @JavascriptInterface public void configureKey() {
            runOnUiThread(MainActivity.this::editKey);
        }

        @JavascriptInterface public void forgetKey() {
            runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this).setTitle("从手机移除密钥？")
                    .setMessage("之后可以重新添加。OpenAI 账户中的密钥仍可由你管理。")
                    .setNegativeButton("取消", null).setPositiveButton("移除", (d,w) -> changeLocalData(null, true)).show());
        }

        @JavascriptInterface public void pickHistory() {
            runOnUiThread(() -> {
                if (importing) { message("请等待当前文件导入完成。"); return; }
                Intent choose = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
                try { startActivityForResult(choose, PICK_HISTORY); }
                catch (ActivityNotFoundException e) { message("未找到系统文件选择器。"); }
            });
        }

        @JavascriptInterface public void clearHistory() {
            runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this).setTitle("清除已导入的记录？")
                    .setMessage("将清除手机内已导入的成交、股票笔记及所有同步账本副本。同花顺中的记录和原导出文件仍会保留。")
                    .setNegativeButton("取消", null).setPositiveButton("清除", (d,w) -> changeLocalData(null, false)).show());
        }
        @JavascriptInterface public boolean savePairing(String input) {
            try {
                String code = input.trim();
                parsePairing(code);
                boolean saved = pairing.edit().putString("config", code).commit();
                if (saved) runOnUiThread(MainActivity.this::cancelActive);
                return saved;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface public boolean isPaired() { return pairing.contains("config"); }

        @JavascriptInterface public void analyze(String json, String id) {
            runOnUiThread(() -> analyzeOrder(json, id));
        }

        @JavascriptInterface public void cancelAnalysis(String id) {
            runOnUiThread(() -> { if (id != null && id.equals(activeId)) cancelActive(); });
        }

        @JavascriptInterface public void openApiBilling(String page) {
            String tab;
            if ("overview".equals(page)) tab = "overview";
            else if ("grants".equals(page)) tab = "credit-grants";
            else return;
            Uri destination = Uri.parse("https://platform.openai.com/settings/organization/billing/" + tab);
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, destination).addCategory(Intent.CATEGORY_BROWSABLE));
                } catch (ActivityNotFoundException | SecurityException e) {
                    call("billingUnavailable()");
                }
            });
        }

        @JavascriptInterface public void openGuideSource(String key) {
            if (key == null) return;
            String url;
            switch (key) {
                case "capture": url = "https://morningstardirect.morningstar.com/clientcomm/customcalculations.pdf"; break;
                case "avwap": url = "https://www.tradingview.com/support/solutions/43000652199-vwap-auto-anchored/"; break;
                case "missed": url = "https://edgewonk.com/blog/how-to-review-your-trading-journal"; break;
                case "factorStudy": url = "https://www.ricequant.com/doc/quant/factor-system"; break;
                case "breakout": url = "https://help.tdx.com.cn/gspt/docs/markdown/tdxgs-1d1olc9o6k8n8/tdxgs-1d1om6jqglcas.html"; break;
                case "rqpattr": url = "https://www.ricequant.com/doc/rqpattr/doc/model-introduction"; break;
                case "futu": url = "https://support.futunn.com/topic257?from_platform=1&lang=zh-cn"; break;
                case "ths": url = "https://quant.10jqka.com.cn/view/dataplatform/detail/285"; break;
                case "distance": url = "https://chartschool.stockcharts.com/table-of-contents/technical-indicators-and-overlays/technical-indicators/distance-from-moving-average"; break;
                case "ibkr": url = "https://www.ibkrguides.com/traderworkstation/open-risk-navigator.htm"; break;
                case "atr": url = "https://www.fidelity.com/learning-center/trading-investing/technical-analysis/technical-indicator-guide/atr"; break;
                case "volume": url = "https://www.tradingview.com/support/solutions/43000635874-how-do-we-calculate-relative-volume-and-relative-volume-at-time/"; break;
                case "qlib": url = "https://github.com/microsoft/qlib"; break;
                case "breadth": url = "https://chartschool.stockcharts.com/table-of-contents/market-indicators/percent-above-moving-average"; break;
                default: return;
            }
            openSourceInBrowser(url);
        }

        @JavascriptInterface public void openMarketSource(String url) {
            if (url == null || url.length() > 320) return;
            boolean filing = url.matches("https://data\\.eastmoney\\.com/notices/detail/[0-9]{6}/AN[0-9]+\\.html");
            boolean centralBank = url.matches("https://www\\.federalreserve\\.gov/newsevents/pressreleases/[A-Za-z0-9_-]+\\.htm");
            boolean domestic = url.matches("https://www\\.stats\\.gov\\.cn/sj/zxfb/[0-9]{6}/t[0-9]{8}_[0-9]+\\.html")
                    || url.matches("https://www\\.csrc\\.gov\\.cn/csrc/c[0-9]+/c[0-9]+/content\\.shtml");
            if (!filing && !centralBank && !domestic) return;
            openSourceInBrowser(url);
        }

        private void openSourceInBrowser(String url) {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));
                } catch (ActivityNotFoundException | SecurityException e) {
                    message("未能打开来源网页。");
                }
            });
        }

        @JavascriptInterface public void openStockNote(String code) {
            runOnUiThread(() -> {
                if (code == null || !code.matches("[0-9]{6}")) {
                    message("请先核对六位股票代码。");
                    return;
                }
                Uri page = Uri.parse("stocknote://stocknote.com/#/stockedit?code=" + code);
                Intent edit = new Intent(Intent.ACTION_VIEW, page).setPackage("com.cqs.stocknotes");
                try {
                    startActivity(edit);
                } catch (ActivityNotFoundException | SecurityException e) {
                    message("请安装或更新「股票笔记」至支持打开个股的版本（4.2.0 或更高）。");
                }
            });
        }

        @JavascriptInterface public void pickImage() {
            runOnUiThread(() -> {
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                        .addCategory(Intent.CATEGORY_OPENABLE);
                pickerRevision = revision;
                try {
                    startActivityForResult(picker, PICK_SCREENSHOT);
                } catch (ActivityNotFoundException e) {
                    message("未找到图片选择器，可从系统相册分享截图。");
                }
            });
        }

        @JavascriptInterface public void reviewScreenshot(String amountLimit, String positionLimit, String lossBudget, String lossCostReserve) {
            runOnUiThread(() -> beginSharedReview(amountLimit, positionLimit, lossBudget, lossCostReserve));
        }

        @JavascriptInterface public void cancelScreenshotReview() {
            runOnUiThread(MainActivity.this::cancelScreenshotReview);
        }

        @JavascriptInterface public void closeReview() {
            runOnUiThread(() -> { MainActivity.this.cancelScreenshotReview(); finish(); });
        }

        @JavascriptInterface public void showImage() {
            runOnUiThread(MainActivity.this::openPreview);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == MARKET_NOTIFICATION_SETTINGS) {
            completeMarketAlertRequest();
            return;
        }
        if (request == PICK_HISTORY) {
            Uri uri = data == null ? null : data.getData();
            if (result == RESULT_OK && uri != null && "content".equals(uri.getScheme())) changeLocalData(uri, false);
            else settingsChanged();
            return;
        }
        if (request == PICK_SCREENSHOT && result == RESULT_OK && data != null
                && pickerRevision == revision) setImage(data.getData());
    }

    private void openPreview() {
        if (screenshot == null) {
            message("未能读取这张图片。");
            return;
        }
        if (openingPreview || preview != null || isFinishing() || isDestroyed()) return;
        openingPreview = true;
        int current = revision;
        Uri source = screenshot;
        previewLoader.execute(() -> {
            try {
                Bitmap bitmap = OrderScreenshot.decodePreview(getApplicationContext(), source);
                runOnUiThread(() -> {
                    if (!isCurrent(current)) { bitmap.recycle(); return; }
                    openingPreview = false;
                    ImageView image = new ImageView(this);
                    image.setContentDescription("本次委托原图");
                    image.setAdjustViewBounds(true);
                    image.setImageBitmap(bitmap);
                    preview = new AlertDialog.Builder(this).setTitle("本次委托原图")
                            .setView(image).setPositiveButton("返回核对", null).create();
                    preview.setOnDismissListener(dialog -> {
                        preview = null;
                        image.setImageDrawable(null);
                    });
                    preview.show();
                });
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                runOnUiThread(() -> {
                    if (!isCurrent(current)) return;
                    openingPreview = false;
                    message("原图暂时无法打开，请重新分享或手动核对。");
                });
            }
        });
    }

    private void message(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    @Override public void onBackPressed() {
        if (!ready) { super.onBackPressed(); return; }
        web.evaluateJavascript("window.tradeCheck && window.tradeCheck.handleBack()", result -> {
            if (!"true".equals(result)) finish();
        });
    }

    @Override protected void onDestroy() {
        tzzb.detach(ledgerListener);
        revision++;
        cancelActive();
        cancelScreenshotReview();
        analyst.shutdownNow();
        marketLoader.shutdownNow();
        if (preview != null) preview.dismiss();
        previewLoader.shutdownNow();
        screenshotReader.close();
        historyIO.shutdown();
        journalReader.shutdownNow();
        outcomeWorker.shutdownNow();
        cacheReader.shutdownNow();
        attributionWorker.shutdownNow();
        synchronized (bridgeLock) {
            if (coachRequest != null) { coachRequest.cancel(); coachRequest = null; }
        }
        coachWorker.shutdownNow();
        if (poolRequest!=null) poolRequest.cancel();
        poolWorker.shutdownNow();
        web.removeJavascriptInterface("AndroidHost");
        web.destroy();
        super.onDestroy();
    }
}
