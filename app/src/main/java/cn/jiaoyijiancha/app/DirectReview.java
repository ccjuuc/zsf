package cn.jiaoyijiancha.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;
import org.json.JSONException;
import org.json.JSONObject;

public final class DirectReview {
    private static final String ALIAS = "cn.jiaoyijiancha.personal.openai.v1";
    private static final Object KEY_LOCK = new Object();
    private static final String RESPONSES = "https://api.openai.com/v1/responses";
    private static final String QUOTES = "https://qt.gtimg.cn/q=";
    private final Context appContext;
    private final SharedPreferences credentials, modelPreferences;

    public DirectReview(Context context) {
        appContext = context.getApplicationContext();
        credentials = appContext.getSharedPreferences("personal_api_credentials", Context.MODE_PRIVATE);
        modelPreferences = appContext.getSharedPreferences("phone_review_model", Context.MODE_PRIVATE);
    }

    public String reviewModel() {
        String selected = modelPreferences.getString("selected", PhoneAdvice.STANDARD_MODEL);
        return PhoneAdvice.ADVANCED_MODEL.equals(selected) ? PhoneAdvice.ADVANCED_MODEL : PhoneAdvice.STANDARD_MODEL;
    }

    public boolean setReviewModel(String id) {
        return (PhoneAdvice.STANDARD_MODEL.equals(id) || PhoneAdvice.ADVANCED_MODEL.equals(id))
                && modelPreferences.edit().putString("selected", id).commit();
    }

    public boolean hasKey() { return credentials.contains("ciphertext"); }

    static String transportMessage(String stage, Exception failure) {
        boolean timeout = failure instanceof SocketTimeoutException;
        if (stage == null) return timeout ? "腾讯行情请求超时，请稍后重试。" : "手机未能读取腾讯行情，请检查网络后重试。";
        if (failure instanceof SSLException)
            return stage + "失败。手机与 OpenAI 的安全连接失败，请检查手机时间、网络和代理设置后重试。";
        String issue = timeout ? "手机连接 OpenAI 或等待回复超时。" : "手机未能连接 OpenAI 或读取回复。";
        return stage + "失败。" + issue + "请检查手机网络。如使用代理或 VPN，请确认已开启且允许择时笺联网，然后重试。";
    }

    static String httpMessage(String stage, int status, String limit) {
        if (stage == null) return "腾讯行情暂不可用（HTTP " + status + "）。";
        String prefix = stage + "失败（HTTP " + status + "）。";
        switch (status) {
            case 401: return prefix + "OpenAI 拒绝了此 API Key，请在手机上更新密钥。";
            case 403: return prefix + "请核对 OpenAI 项目权限和地区支持情况。";
            case 404: return prefix + "当前项目无法使用所选模型，请核对模型权限。";
            case 407: return prefix + "代理要求身份验证，请检查手机代理的登录状态后重试。";
            case 408: return prefix + "服务端等待请求超时，请稍后重试。";
            case 429: return prefix + limit;
            default: return prefix + (status >= 500 && status < 600 ? "服务暂时不可用，请稍后重试。" : "请核对模型和项目设置。");
        }
    }

    static JSONObject modelReply(byte[] reply, String stage) throws IOException {
        try {
            JSONObject result = new JSONObject(new String(reply, StandardCharsets.UTF_8));
            if ("failed".equals(result.optString("status")))
                throw new IOException(stage + "失败。OpenAI 未完成本次请求，请稍后重试。");
            return result;
        } catch (JSONException invalid) {
            throw new IOException(stage + "失败。收到的 API 回复格式异常，请稍后重试。");
        }
    }

    private static String limitMessage(HttpsURLConnection http) {
        String generic = "OpenAI 额度不足或请求过于频繁，请检查 API 余额或稍后重试。";
        try (InputStream input = http.getErrorStream()) {
            if (input == null) return generic;
            byte[] bytes = new byte[8192];
            int length = 0;
            while (length < bytes.length) {
                int read = input.read(bytes, length, bytes.length - length);
                if (read <= 0) break;
                length += read;
            }
            JSONObject error = new JSONObject(new String(bytes, 0, length, StandardCharsets.UTF_8)).getJSONObject("error");
            String type = error.optString("type", "");
            switch (error.optString("code", "")) {
                case "credit_balance_exhausted":
                    return "OpenAI API 额度不可用（credit_balance_exhausted）。请检查该组织的预付余额。";
                case "organization_usage_limit_exceeded":
                    return "OpenAI API 额度不可用（organization_usage_limit_exceeded）。已达到该组织的 API 用量上限。";
                case "organization_spend_limit_exceeded":
                    return "OpenAI API 额度不可用（organization_spend_limit_exceeded）。已达到该组织设置的支出上限。";
                case "project_spend_limit_exceeded":
                    return "OpenAI API 额度不可用（project_spend_limit_exceeded）。已达到该项目设置的支出上限。";
                case "insufficient_quota": return "OpenAI API 额度不可用（insufficient_quota）。请查看该组织的余额和支出上限。";
                case "rate_limit_exceeded": return "OpenAI 请求触发速率限制，请稍后重试。";
                default:
                    if ("insufficient_quota".equals(type)) return "OpenAI API 额度不可用（insufficient_quota）。请查看该组织的余额和支出上限。";
                    if ("rate_limit_exceeded".equals(type)) return "OpenAI 请求触发速率限制，请稍后重试。";
                    return generic;
            }
        } catch (IOException | JSONException e) {
            return generic;
        }
    }

    private static KeyStore keystore() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    public void saveKey(String input) throws IOException {
        String secret = input == null ? "" : input.trim();
        if (!secret.matches("sk-[A-Za-z0-9_-]{12,508}")) throw new IOException("密钥格式无效，请粘贴完整的 OpenAI API Key。");
        synchronized (KEY_LOCK) {
            byte[] plain = secret.getBytes(StandardCharsets.UTF_8);
            try {
                SecretKey key = (SecretKey) keystore().getKey(ALIAS, null);
                if (key == null) {
                    KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                    generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256).build());
                    key = generator.generateKey();
                }
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key);
                byte[] iv = cipher.getIV();
                byte[] encrypted = cipher.doFinal(plain);
                byte[] packed = ByteBuffer.allocate(1 + iv.length + encrypted.length).put((byte) iv.length).put(iv).put(encrypted).array();
                if (!credentials.edit().putString("ciphertext", Base64.encodeToString(packed, Base64.NO_WRAP)).commit()) {
                    throw new IOException();
                }
            } catch (Exception e) {
                throw new IOException("无法使用本机密钥库保存密钥，请检查设备解锁状态和存储空间。");
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }

    public void clearKey() throws IOException {
        synchronized (KEY_LOCK) {
            try {
                keystore().deleteEntry(ALIAS);
                if (!credentials.edit().remove("ciphertext").commit()) throw new IOException();
            } catch (Exception e) {
                throw new IOException("手机未能清除保存的密钥，请解锁设备后重试。");
            }
        }
    }

    private String loadKey() throws IOException {
        synchronized (KEY_LOCK) {
            String config = credentials.getString("ciphertext", null);
            if (config == null) throw new IOException("请先在本机设置 OpenAI API Key。");
            try {
                ByteBuffer packed = ByteBuffer.wrap(Base64.decode(config, Base64.NO_WRAP));
                int length = packed.get() & 255;
                if (length != 12 || packed.remaining() < length + 16) throw new IOException();
                byte[] iv = new byte[length];
                packed.get(iv);
                byte[] ciphertext = new byte[packed.remaining()];
                packed.get(ciphertext);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, keystore().getKey(ALIAS, null), new GCMParameterSpec(128, iv));
                byte[] plain = cipher.doFinal(ciphertext);
                try { return new String(plain, StandardCharsets.UTF_8); }
                finally { Arrays.fill(plain, (byte) 0); }
            } catch (Exception e) {
                throw new IOException("本机无法解密保存的密钥，请清除后重新输入。");
            }
        }
    }

    public Request newRequest() { return new Request(); }

    public final class Request {
        private final String reviewModel = DirectReview.this.reviewModel();
        private volatile boolean cancelled;
        private volatile HttpsURLConnection connection;
        private JSONObject imageUsage;

        public void cancel() {
            cancelled = true;
            HttpsURLConnection active = connection;
            if (active != null) active.disconnect();
        }

        private void checkCancelled() throws IOException {
            if (cancelled || Thread.currentThread().isInterrupted()) throw new IOException("本次分析已取消。");
        }

        JSONObject reviewPool(JSONObject screen) throws IOException {
            if (!hasKey()) throw new IOException("请先在手机设置中填写 OpenAI API Key。");
            String stage = "盘后名单复核（" + reviewModel + "）";
            try {
                byte[] body = PickModelReview.body(screen,reviewModel).toString().getBytes(StandardCharsets.UTF_8);
                byte[] reply = exchange(RESPONSES,loadKey(),body,stage);
                checkCancelled();
                return PickModelReview.choice(modelReply(reply,stage),screen);
            } catch (JSONException invalid) {
                throw new IOException("盘后名单复核未取得有效选择，可在复核截止前重试。");
            }
        }

        JSONObject reviewJournalPeriod(JSONObject periodContext) throws IOException {
            if (!hasKey()) throw new IOException("请先在手机设置中填写 OpenAI API Key。");
            String stage = "周期操作复盘（" + reviewModel + "）";
            try {
                byte[] body = JournalCoach.body(periodContext, reviewModel).toString().getBytes(StandardCharsets.UTF_8);
                byte[] reply = exchange(RESPONSES, loadKey(), body, stage);
                checkCancelled();
                return JournalCoach.parse(modelReply(reply, stage)).put("model", reviewModel);
            } catch (JSONException invalid) {
                throw new IOException("周期复盘未能解析模型回复，请稍后重试。");
            }
        }

        JSONObject pairedComparison(String code, JSONObject radar) throws IOException, JSONException {
            JSONObject fallback = OrderComparison.assemble(code,null,null,null,radar);
            if (ReboundRecovery.valid(fallback.optJSONObject("stockRecovery")) && fallback.has("turnoverPct") && fallback.has("volumeRatio")) return fallback;
            String symbol = PhoneMarket.symbol(code);
            try {
                String data = new String(exchange(QUOTES + symbol + "," + PhoneMarket.benchmark(symbol) + ",sh000300", null,null,null),Charset.forName("GB18030"));
                checkCancelled();
                JSONObject quote = PhoneMarket.readForReview(data,symbol);
                long now=System.currentTimeMillis();
                quote.put("csi300",PhoneMarket.quote(data,"sh000300",now));
                JSONObject sector=SectorMembers.lookup(code,now);
                java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(2);
                try {
                    java.util.concurrent.Future<JSONObject> days=pool.submit(() -> TrendContext.lookup(code,quote,sector,now));
                    java.util.concurrent.Future<JSONObject> minutes=pool.submit(() -> IntradayVolume.lookup(code,quote,sector,now).put("forStockCode",code));
                    long deadline=System.nanoTime()+8_000_000_000L;
                    JSONObject trends=ReviewEnvironment.optional(days,deadline,"日线待核");
                    JSONObject recovery=trends.optJSONObject("orderRecovery");
                    if (recovery!=null && recovery.has("industryFallback"))
                        OrderComparison.fillIndustry(trends,sector,SectorOrderFlow.load(sector,now,deadline),now);
                    return OrderComparison.assemble(code,trends,quote,ReviewEnvironment.optional(minutes,deadline,"分时量待核"),radar);
                } finally { pool.shutdownNow(); }
            } catch (IOException | JSONException unavailable) {
                checkCancelled();
                return fallback;
            }
        }

        public JSONObject readTicketImage(String mimeType, byte[] bytes) throws IOException {
            checkCancelled();
            if (bytes == null || bytes.length == 0 || bytes.length > 4 * 1024 * 1024)
                throw new IOException("截图数据为空或过大，请裁剪委托区域后重试。");
            if (!"image/png".equals(mimeType) && !"image/jpeg".equals(mimeType) && !"image/webp".equals(mimeType))
                throw new IOException("截图格式无法读取，请另选一张图片。");
            if (!hasKey()) throw new IOException("请先在手机设置中填写 OpenAI API Key。");
            try {
                JSONObject body = TicketVision.body(mimeType, Base64.encodeToString(bytes, Base64.NO_WRAP), PhoneAdvice.STANDARD_MODEL);
                checkCancelled();
                String stage = "截图识别（" + PhoneAdvice.STANDARD_MODEL + "）";
                byte[] reply = exchange(RESPONSES, loadKey(), body.toString().getBytes(StandardCharsets.UTF_8), stage);
                checkCancelled();
                JSONObject response = modelReply(reply, stage);
                JSONObject fields = TicketVision.fields(response);
                imageUsage = usage(response);
                if (fields.getString("code").isEmpty() && !fields.getString("securityName").isEmpty()) {
                    fields.put("code", SectorMembers.codeForExactName(fields.getString("securityName")));
                    if (!fields.getString("code").isEmpty()) fields.put("codeFromName", true);
                }
                return fields;
            } catch (JSONException e) {
                throw new IOException("GPT 没有返回完整的截图识别结果，请重新选择清晰的委托截图。");
            }
        }

        public JSONObject runScreenshot(JSONObject imageFields, JSONObject historyBundle, JSONObject limits, boolean reusedImage) throws IOException {
            checkCancelled();
            try {
                JSONObject input = PhoneAdvice.screenshotTicket(imageFields);
                input.put("limits", limits);
                if (historyBundle == null) {
                    JSONObject empty = new JSONObject().put("source", "未导入成交记录").put("tradeCount", 0);
                    historyBundle = new JSONObject().put("history", empty);
                }
                JSONObject result = review(input, historyBundle, true);
                JSONObject meta = result.getJSONObject("meta");
                try {
                    long now = System.currentTimeMillis();
                    String day = OrderAlternatives.closeDate(now);
                    JSONObject close = day.isEmpty() ? null : PickPoolStore.cachedClose(appContext,day);
                    JSONObject radar = meta.optJSONObject("marketRadar");
                    meta.put("orderAlternatives", OrderAlternatives.evaluate(input,radar,close,now));
                    meta.put("orderAlternativeBasis",OrderAlternatives.closeBasis(input,radar,now));
                } catch (JSONException | RuntimeException unavailable) {
                    meta.put("orderAlternatives",new JSONObject().put("targetCode",input.getJSONObject("order").optString("code"))
                            .put("status","none").put("asOf","").put("rows",new org.json.JSONArray()).put("reason","本次备选证据暂不可用。"));
                }
                result.getJSONObject("meta").put("screenshotReview", true).put("imageOrder", input.getJSONObject("order"))
                        .put("reusedImage", reusedImage)
                        .put("codeFromName", imageFields.optBoolean("codeFromName", false));
                return result;
            } catch (JSONException e) {
                throw new IOException("截图字段不完整，请重新选择清晰的委托截图。");
            }
        }

        public JSONObject run(String ticketJson, JSONObject historyBundle) throws IOException {
            checkCancelled();
            JSONObject input = PhoneAdvice.ticket(ticketJson);
            JSONObject history = historyBundle == null ? null : historyBundle.optJSONObject("history");
            if (history == null || history.optInt("tradeCount", 0) < 1) {
                throw new IOException("尚未读取到有效交易记录，请先在手机上导入成交明细或股票笔记备份。");
            }
            return review(input, historyBundle, false);
        }

        private JSONObject review(JSONObject input, JSONObject historyBundle, boolean screenshot) throws IOException {
            checkCancelled();
            if (!hasKey()) throw new IOException("请先在本机设置 OpenAI API Key。");
            try {
                JSONObject history = historyBundle.getJSONObject("history");
                String code = input.getJSONObject("order").getString("code"), symbol = PhoneMarket.symbol(code);
                JSONObject monthlySnapshot = MonthlyLinkageStore.snapshot(appContext);
                long checkedAt = System.currentTimeMillis();
                JSONObject monthly = MonthlyLinkageEvidence.forStock(monthlySnapshot, code, MonthlyLinkageStore.month(checkedAt));
                boolean buy = "买入".equals(input.getJSONObject("order").optString("side"));
                if (buy) MonthlyLinkageEvidence.matchRecentBuy(monthlySnapshot, monthly, history, checkedAt);
                byte[] quotes = exchange(QUOTES + symbol + "," + PhoneMarket.benchmark(symbol) + ",sh000300"
                        + MonthlyLinkageEvidence.peerSymbols(monthly), null, null, null);
                String quoteText = new String(quotes, Charset.forName("GB18030"));
                JSONObject market = PhoneMarket.readForReview(quoteText, symbol);
                market.put("csi300", PhoneMarket.quote(quoteText, "sh000300", System.currentTimeMillis()));
                PhoneAdvice.verifyOrderName(input.getJSONObject("order"), market);
                checkCancelled();
                ReviewEnvironment environment = ReviewEnvironment.read(market.getString("code"),
                        buy, market, System.currentTimeMillis(), monthly, monthlySnapshot, screenshot);
                checkCancelled();
                long observedAt = System.currentTimeMillis();
                AnchoredVwap.observe(appContext, environment.marketRadar, observedAt);
                JSONObject orderMarketMetrics = OrderMarketMetrics.evaluate(appContext, code, monthlySnapshot, environment, market, observedAt);
                JSONObject buyingPattern = buy ? SectorBuyingPattern.evaluate(market.getString("code"), market.getString("name"),
                        history, environment.sector, System.currentTimeMillis()) : null;
                String sectorBuyingSummary = buyingPattern == null ? null : buyingPattern.optString("summary", null);
                JSONObject screener = ScreenerStrength.forOrder(market.getString("code"), market, environment.sector,
                        environment.intradayVolume, System.currentTimeMillis());
                String notesStatus = historyBundle.optString("notesStatus", "本次未使用股票笔记。");
                JSONObject orderVsQuote = priceComparison(input.getJSONObject("order"), market, System.currentTimeMillis());
                MonthlyLinkageEvidence.comparePeers(monthly, quoteText, market, System.currentTimeMillis());
                input.put("market", market).put("history", history).put("notesStatus", notesStatus)
                        .put("monthlyLinkage", monthly)
                        .put("sector", environment.sector).put("linkage", environment.linkage).put("backdrop", environment.backdrop)
                        .put("marketRadar", ReviewEnvironment.radarAt(environment.marketRadar, System.currentTimeMillis()))
                        .put("screener", screener)
                        .put("activityScreen", environment.activityScreen)
                        .put("sectorBuyingSummary", sectorBuyingSummary)
                        .put("trends", environment.trends).put("intradayVolume", environment.intradayVolume)
                        .put("orderVsQuote", orderVsQuote)
                        .put("stockNotes", historyBundle.isNull("stockNotes") ? JSONObject.NULL : historyBundle.getJSONObject("stockNotes"));
                JSONObject comparison=OrderComparison.assemble(code,environment.trends,market,environment.intradayVolume,input.optJSONObject("marketRadar"));
                input.put("orderComparison",comparison);
                MonthlyLinkageEvidence.checkVintage(monthly, System.currentTimeMillis());
                byte[] body = PhoneAdvice.body(input, reviewModel).toString().getBytes(StandardCharsets.UTF_8);
                if (body.length > 128 * 1024) throw new IOException("本次摘要过长，请缩短个股笔记或减少最近记录后重试。");
                checkCancelled();
                String stage = "交易分析（" + reviewModel + "）";
                byte[] response = exchange(RESPONSES, loadKey(), body, stage);
                checkCancelled();
                JSONObject result = modelReply(response, stage);
                JSONObject advice = PhoneAdvice.parse(result, input);
                long reportedAt = System.currentTimeMillis();
                MonthlyLinkageEvidence.checkVintage(monthly, reportedAt);
                boolean expired = TradeTiming.orderExpired(buy, market, environment.marketRadar, reportedAt);
                if (expired) TradeStrategy.expire(advice);
                JSONObject meta = new JSONObject().put("model", result.optString("model", reviewModel))
                        .put("monthlyLinkage", monthly)
                        .put("marketName", market.getString("name")).put("marketPrice", market.getDouble("last"))
                        .put("orderComparison",comparison).put("orderMarketMetrics",orderMarketMetrics)
                        .put("tradePoint", TradePoint.evaluate(input, advice.optJSONObject("strategy"), reportedAt, expired))
                        .put("marketRadar", ReviewEnvironment.radarAt(environment.marketRadar, reportedAt))
                        .put("orderPayoff", TradeStrategy.payoffForReport(input, advice, expired))
                        .put("activityScreen", environment.activityScreen)
                        .put("sectorBuyingSummary", sectorBuyingSummary)
                        .put("realizedPerformance", history.opt("realizedPerformance"))
                        .put("generatedAt", PhoneMarket.iso(System.currentTimeMillis()))
                        .put("marketSource", market.getString("source")).put("marketAsOf", market.getString("asOf"))
                        .put("marketFreshness", market.getString("freshness")).put("notesStatus", notesStatus)
                        .put("historySource", history.optString("source", "手机导入记录"))
                        .put("historyCount", history.getInt("tradeCount")).put("historyStart", history.optString("coverageStart", ""))
                        .put("historyEnd", history.optString("coverageEnd", ""));
                environment.addProvenance(meta);
                if (screener != null) meta.put("screenerSummary", screener.getString("summary"));
                if (market.has("benchmarkComparison")) {
                    String historical = meta.optString("relativeStrengthSummary");
                    meta.put("relativeStrengthSummary", market.getString("benchmarkComparison") + (historical.isEmpty() ? "" : "\n" + historical));
                }
                meta.put("reviewUsage", usage(result)).put("imageUsage", imageUsage);
                meta.put("orderVsQuote", priceComparison(input.getJSONObject("order"), market, reportedAt));
                return new JSONObject().put("advice", advice).put("meta", meta);
            } catch (JSONException e) {
                throw new IOException("输入摘要或 GPT 回复不完整，请检查导入数据后重试。");
            }
        }

        private byte[] exchange(String address, String secret, byte[] payload, String stage) throws IOException {
            boolean model = payload != null;
            if (model != RESPONSES.equals(address) || (!model && !address.startsWith(QUOTES))) throw new IOException("服务地址无效。");
            HttpsURLConnection http = null;
            int status;
            String throttled = null;
            try {
                checkCancelled();
                http = (HttpsURLConnection) new URL(address).openConnection();
                connection = http;
                http.setConnectTimeout(model ? 12000 : 7000);
                http.setReadTimeout(model ? 125000 : 8000);
                http.setInstanceFollowRedirects(false);
                http.setUseCaches(false);
                http.setRequestProperty("Accept", model ? "application/json" : "text/plain");
                if (model) {
                    http.setRequestMethod("POST");
                    http.setDoOutput(true);
                    http.setRequestProperty("Authorization", "Bearer " + secret);
                    http.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    http.setFixedLengthStreamingMode(payload.length);
                    checkCancelled();
                    try (OutputStream out = http.getOutputStream()) { checkCancelled(); out.write(payload); }
                }
                checkCancelled();
                status = http.getResponseCode();
                if (model && status == 429) throttled = limitMessage(http);
                if (status >= 200 && status < 300) {
                    try (InputStream in = http.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                        byte[] buffer = new byte[4096];
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            checkCancelled();
                            if (bytes.size() + n > (model ? 256 * 1024 : 64000)) break;
                            bytes.write(buffer, 0, n);
                        }
                        if (n == -1) return bytes.toByteArray();
                    }
                }
            } catch (IOException | RuntimeException e) {
                checkCancelled();
                throw new IOException(transportMessage(stage, e));
            } finally {
                connection = null;
                if (http != null) http.disconnect();
            }
            checkCancelled();
            if (status >= 200 && status < 300)
                throw new IOException(model ? stage + "失败。API 回复过大，请稍后重试。" : "腾讯行情回复过大，请稍后重试。");
            if (status < 100) throw new IOException(model ? stage + "失败。未取得有效的 HTTP 响应，请检查手机网络和代理后重试。" : "腾讯行情返回了无效的 HTTP 响应。");
            throw new IOException(httpMessage(stage, status, throttled));
        }
    }

    private static JSONObject usage(JSONObject response) throws JSONException {
        JSONObject counts = response.optJSONObject("usage");
        if (counts == null || counts.optInt("input_tokens", -1) < 0 || counts.optInt("output_tokens", -1) < 0) return null;
        return new JSONObject().put("input", counts.getInt("input_tokens")).put("output", counts.getInt("output_tokens"));
    }

    static JSONObject priceComparison(JSONObject order, JSONObject market, long now) throws JSONException {
        if (order.isNull("price") || market.isNull("last")) return null;
        BigDecimal limit = new BigDecimal(order.get("price").toString());
        BigDecimal last = new BigDecimal(market.get("last").toString());
        BigDecimal delta = limit.subtract(last);
        String direction = delta.signum() == 0 ? "等于" : delta.signum() > 0 ? "高于" : "低于";
        String label = "委托价 " + limit.toPlainString() + " 元" + direction + "行情快照价 " + last.toPlainString() + " 元";
        if (delta.signum() != 0) label += "，相差 " + delta.abs().stripTrailingZeros().toPlainString() + " 元";
        label += "。";
        if ("卖出".equals(order.optString("side")) && "限价".equals(order.optString("type"))
                && order.optString("code").equals(market.optString("code")) && market.optBoolean("usableForCurrentMarket")
                && !market.isNull("bid1") && !market.isNull("ask1") && !TradeTiming.expired(market, now)) {
            BigDecimal bid = new BigDecimal(market.get("bid1").toString());
            BigDecimal ask = new BigDecimal(market.get("ask1").toString());
            label += "快照买一 " + bid.toPlainString() + " 元，卖一 " + ask.toPlainString() + " 元。";
            if (limit.compareTo(bid) <= 0) label += "按当时价格可与买盘匹配，实际成交以券商回报为准。";
            else if (limit.compareTo(ask) == 0) label += "卖出限价与卖一同价，高于买一，申报后可能需要排队等待买盘。";
            else label += "当时买一低于卖出限价，暂没有可匹配的买盘。";
        }
        return new JSONObject().put("description", label).put("asOf", market.getString("asOf"));
    }
}
