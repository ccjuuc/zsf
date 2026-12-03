package cn.jiaoyijiancha.app;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Cache completed mainland daily bars only. Minute data, quotes, AI requests and user records bypass it. */
final class HistoricalQuoteCache {
    static final HistoricalQuoteCache INSTANCE = new HistoricalQuoteCache();
    private static final int LIMIT = 64, BYTES = 128 * 1024;
    private static final String TX = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=";
    private static final String EM = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=";
    private static final String SOHU = "https://q.stock.sohu.com/hisHq?";
    private static final Pattern TX_REQ = Pattern.compile("(sh[0-9]{6}|sz[0-9]{6}|bj[0-9]{6}),day,,,(25|65|90),qfq");
    private static final Pattern EM_REQ = Pattern.compile("(0\\.[0-9]{6}|1\\.[0-9]{6}|90\\.BK[0-9]{4,6})&.*");
    private static final Pattern EM_LONG = Pattern.compile("(0\\.[0-9]{6}|1\\.[0-9]{6})&klt=101&end=([0-9]{8})&lmt=185"
            + "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f59,f60(,f57)?&fqt=0");
    private static final Pattern SOHU_QUERY = Pattern.compile("code=(cn_([0-9]{6}))&start=([0-9]{8})&end=([0-9]{8})&(?:stat=0&)?order=A&(?:period=d&)?rt=json");
    private static final TimeZone CN = TimeZone.getTimeZone("Asia/Shanghai");
    private static final class Bounded<T> extends LinkedHashMap<String,T> {
        Bounded() { super(16, .75f, true); }
        @Override protected boolean removeEldestEntry(Map.Entry<String,T> row) { return size() > LIMIT; }
    }
    interface Fetch { JSONObject get(String url, long deadline) throws InterruptedIOException; }
    static String sohuCode(String url) {
        if (!url.startsWith(SOHU)) return "";
        Matcher query = SOHU_QUERY.matcher(url.substring(SOHU.length()));
        return query.matches() ? query.group(1) : "";
    }
    private final Map<String,JSONObject> records = new Bounded<>(), anchors = new Bounded<>();
    private final Map<String,FutureTask<String>> pending = new HashMap<>();
    private File disk;

    synchronized void storage(File appCache) {
        if (appCache != null) disk = new File(appCache, "public-daily-bars-v1");
    }

    private static final class Request {
        final String symbol, secid;
        final boolean tencent, index, sohu;
        String rawEnd = "";
        boolean rawAmount;
        Request(String symbol, String secid, boolean tencent, boolean index) {
            this.symbol = symbol; this.secid = secid; this.tencent = tencent; this.index = index; this.sohu = secid.startsWith("cn_");
        }
        static Request of(String url) {
            if (url.startsWith(TX)) {
                Matcher match = TX_REQ.matcher(url.substring(TX.length()));
                if (!match.matches()) return null;
                String symbol = match.group(1);
                return new Request(symbol, "", true, symbol.equals("sh000001") || symbol.equals("sh000300")
                        || symbol.startsWith("sz399") || symbol.equals("bj899050"));
            }
            if (url.startsWith(SOHU)) {
                String code = sohuCode(url);
                if (code.isEmpty()) return null;
                try { return new Request(PhoneMarket.symbol(code.substring(3)), code, false, false); }
                catch (IOException unsupported) { return null; }
            }
            if (!url.startsWith(EM)) return null;
            Matcher raw = EM_LONG.matcher(url.substring(EM.length()));
            if (raw.matches()) try {
                Request req = new Request(PhoneMarket.symbol(raw.group(1).substring(2)), raw.group(1), false, true);
                req.rawEnd = raw.group(2);
                req.rawAmount = raw.group(3) != null;
                return req;
            } catch (IOException unsupported) { return null; }
            if (!url.contains("&klt=101&") || !url.contains("&fields2=f51,f52,f53,f54,f55,f56")
                    || !url.contains("&end=20500101&") || !url.matches(".*&lmt=(25|30|65)(&.*)?")
                    || !url.matches(".*&fqt=[01](&.*)?")) return null;
            Matcher match = EM_REQ.matcher(url.substring(EM.length()));
            if (!match.matches()) return null;
            String id = match.group(1), code = id.substring(id.indexOf('.') + 1);
            boolean board = id.startsWith("90.");
            String symbol = board ? code : id.startsWith("1.") ? "sh" + code
                    : code.matches("(?:[48][0-9]{5}|920[0-9]{3})") ? "bj" + code : "sz" + code;
            return new Request(symbol, id, false, board || url.matches(".*&fqt=0(&.*)?"));
        }
    }

    private static String phase(long now) {
        Calendar day = Calendar.getInstance(CN);
        day.setTimeInMillis(now);
        return PhoneMarket.iso(now).substring(0, 10) + "/" + PhoneMarket.lastCompletedDay(now)
                + "/" + PhoneMarket.phase(PhoneMarket.minutes(day));
    }

    static void observe(String symbol, double last, double previousClose, long quoteMs, long now) {
        INSTANCE.rememberAnchor(symbol, last, previousClose, quoteMs, now);
    }

    synchronized void rememberAnchor(String symbol, double last, double previousClose, long quoteMs, long now) {
        if (symbol == null || !(last > 0 && previousClose > 0) || !PhoneMarket.comparableSnapshot(quoteMs, now, 180000)) return;
        String completed = PhoneMarket.lastCompletedDay(now);
        double close = PhoneMarket.iso(now).startsWith(completed) ? last : previousClose;
        if (!Double.isInfinite(close)) try {
            anchors.put(symbol, new JSONObject().put("day", completed).put("close", close));
        } catch (JSONException ignored) { }
    }

    JSONObject read(String url, long deadline, long now, Fetch fetch) throws InterruptedIOException {
        Request req = Request.of(url);
        if (req == null) return fetch.get(url, deadline);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消");
        String phase = phase(now), key = phase + "|" + url;
        FutureTask<String> task;
        boolean leader = false;
        synchronized (this) {
            JSONObject hit = cached(url, req, phase, now);
            if (hit != null) return hit;
            if (req.tencent && (url.endsWith(",25,qfq") || url.endsWith(",65,qfq"))) {
                int want = url.endsWith(",65,qfq") ? 65 : 25;
                JSONObject longer = cached(url.replace("," + want + ",qfq", ",90,qfq"), req, phase, now);
                if (longer != null) try {
                    JSONObject series = longer.getJSONObject("data").getJSONObject(req.symbol);
                    String field = req.index ? "day" : "qfqday";
                    JSONArray all = series.getJSONArray(field), tail = new JSONArray();
                    for (int i = Math.max(0, all.length() - want); i < all.length(); i++) tail.put(all.get(i));
                    series.put(field, tail);
                    return longer;
                } catch (JSONException invalid) { /* Fall through to the exact request. */ }
            }
            task = pending.get(key);
            if (task == null) {
                leader = true;
                long started = System.nanoTime();
                task = new FutureTask<>(() -> {
                    JSONObject reply = fetch.get(url, deadline);
                    if (req.rawAmount) reply = activityAmountLast(reply);
                    long completed = now + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                    if (phase.equals(phase(completed))) {
                        try {
                            JSONObject prepared = req.sohu ? freezeSohu(reply, url, req, completed) : freeze(reply, req, completed);
                            if (prepared != null) synchronized (this) {
                                prepared.put("phase", phase).put("at", completed).put("url", url);
                                if (valid(prepared, req, phase, completed)) {
                                    records.put(url, prepared);
                                    if (disk != null) persist(url, prepared);
                                    return prepared.getString("payload");
                                }
                                // The fresh stock quote contradicts the history provider's adjusted anchor.
                                return "{}";
                            }
                        } catch (JSONException malformed) { /* Invalid or partial feeds are never stored. */ }
                    }
                    return reply.toString();
                });
                pending.put(key, task);
            }
        }
        try {
            if (leader) task.run();
            return new JSONObject(task.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new InterruptedIOException("日线查询已取消");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof InterruptedIOException && Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消");
            return new JSONObject();
        } catch (JSONException | TimeoutException failed) { return new JSONObject(); }
        finally { if (leader) synchronized (this) { pending.remove(key); } }
    }

    // Eastmoney orders response fields by ID. Retain the original eight daily fields, then append f57 (yuan).
    private static JSONObject activityAmountLast(JSONObject reply) throws JSONException {
        JSONObject data=reply.optJSONObject("data");
        JSONArray nativeRows=data==null?null:data.optJSONArray("klines");
        if (nativeRows==null) return reply;
        JSONObject result=new JSONObject(reply.toString());
        JSONArray rows=result.getJSONObject("data").getJSONArray("klines");
        for(int i=0;i<rows.length();i++){
            String[] f=rows.optString(i).split(",",-1);
            if(f.length!=9) continue;
            String yuan=f[6]; f[6]=f[7]; f[7]=f[8]; f[8]=yuan;
            StringBuilder normalized=new StringBuilder(f[0]);
            for(int j=1;j<f.length;j++) normalized.append(',').append(f[j]);
            rows.put(i,normalized.toString());
        }
        return result;
    }

    private JSONObject cached(String url, Request req, String phase, long now) {
        JSONObject record = records.get(url);
        if (record == null && disk != null) record = restore(url);
        if (!valid(record, req, phase, now)) return null;
        try {
            JSONObject payload = new JSONObject(record.getString("payload"));
            records.put(url, record);
            return payload;
        } catch (JSONException invalid) { records.remove(url); return null; }
    }

    // Sohu returns the published daily change and percentage against its own daily reference price.
    // On corporate action dates this raw close has a different basis from a forward-adjusted series.
    private static JSONObject freezeSohu(JSONObject reply, String url, Request req, long now) throws JSONException {
        if (reply.optInt("status", -1) != 0 || !req.secid.equals(reply.optString("code"))) return null;
        JSONArray rows = reply.optJSONArray("hq");
        if (rows == null || rows.length() < 60 || rows.length() > 240) return null;
        String expected = PhoneMarket.lastCompletedDay(now), today = PhoneMarket.iso(now).substring(0, 10), previous = "";
        Matcher query = SOHU_QUERY.matcher(url.substring(SOHU.length()));
        if (!query.matches() || !(query.group(4).equals(expected.replace("-", ""))
                || query.group(4).equals(today.replace("-", "")))) return null;
        Calendar sessionDay = Calendar.getInstance(CN);
        long first = TrendContext.parse(query.group(3), "yyyyMMdd");
        if (first < 0) return null;
        sessionDay.setTimeInMillis(first);
        while (!PhoneMarket.session(sessionDay)) sessionDay.add(Calendar.DATE, 1);
        if (today.equals(expected) && PhoneMarket.iso(now).substring(11, 16).compareTo("15:30") < 0) return null;
        JSONArray kept = new JSONArray();
        double endClose = Double.NaN;
        for (int i=0; i<rows.length(); i++) {
            JSONArray r = rows.optJSONArray(i);
            if (r == null || r.length()<8) return null;
            String date = r.optString(0);
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || date.compareTo(previous)<=0 || date.compareTo(today)>0) return null;
            if (date.compareTo(expected)>0) {
                if (!today.equals(date) || i!=rows.length()-1) return null;
                continue;
            }
            if (!PhoneMarket.iso(sessionDay.getTimeInMillis()).startsWith(date)) return null;
            do { sessionDay.add(Calendar.DATE, 1); } while (!PhoneMarket.session(sessionDay));
            double open = r.optDouble(1), close = r.optDouble(2), change = r.optDouble(3), low = r.optDouble(5), high = r.optDouble(6);
            String pct = r.optString(4);
            if (!(low>0 && low<=Math.min(open,close) && Math.max(open,close)<=high && high<1e8 && r.optDouble(7)>0 && close-change>0)
                    || !pct.matches("[+-]?[0-9]+(\\.[0-9]+)?%")) return null;
            if (Math.abs(100*change/(close-change)-Double.parseDouble(pct.substring(0,pct.length()-1)))>.06) return null;
            kept.put(r); previous = date; endClose = close;
        }
        if (!expected.equals(previous) || kept.length()<60) return null;
        JSONObject clean = new JSONObject().put("status",0).put("code", req.secid).put("hq", kept);
        return new JSONObject().put("end", expected).put("close", endClose).put("payload",clean.toString());
    }

    private boolean valid(JSONObject record, Request req, String phase, long now) {
        if (record == null || !phase.equals(record.optString("phase"))) return false;
        long age = now - record.optLong("at");
        // Allow corrections just after the close to replace preliminary daily bars promptly.
        String hm = PhoneMarket.iso(now).substring(11, 16);
        long ttl = hm.compareTo("15:00") >= 0 && hm.compareTo("15:30") < 0 ? 120000L : 1800000L;
        if (age < 0 || age >= ttl) return false;
        JSONObject anchor = anchors.get(req.symbol);
        return req.index || req.sohu || anchor == null || !record.optString("end").equals(anchor.optString("day"))
                || Math.abs(record.optDouble("close") - anchor.optDouble("close")) <= .005001;
    }

    private static JSONObject freeze(JSONObject reply, Request req, long now) throws JSONException {
        JSONObject data = reply.optJSONObject("data");
        if (data == null) return null;
        String seriesKey = req.tencent ? req.index ? "day" : "qfqday" : "klines";
        JSONObject series = req.tencent ? data.optJSONObject(req.symbol) : data;
        if (series == null || (req.tencent ? reply.optInt("code", -1) != 0 : reply.optInt("rc", -1) != 0
                || !req.secid.equals(data.optString("market") + "." + data.optString("code")))) return null;
        JSONArray rows = series.optJSONArray(seriesKey), out = new JSONArray();
        boolean activity = !req.rawEnd.isEmpty();
        if (rows == null || rows.length() < (activity ? 60 : 20) || rows.length() > (activity ? 185 : 95)) return null;
        String expected = PhoneMarket.lastCompletedDay(now), today = PhoneMarket.iso(now).substring(0, 10);
        if (activity && !expected.replace("-", "").equals(req.rawEnd)) return null;
        String old = "";
        double endClose = Double.NaN;
        Calendar next = Calendar.getInstance(CN);
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row;
            if (req.tencent) row = rows.optJSONArray(i);
            else row = new JSONArray(Arrays.asList(rows.optString(i).split(",", -1)));
            if (row == null || row.length() < 6) return null;
            String date = row.optString(0);
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || date.compareTo(old) <= 0 || date.compareTo(today) > 0) return null;
            if (date.compareTo(expected) > 0) {
                if (!today.equals(date) || i != rows.length() - 1) return null;
                continue;
            }
            if (old.isEmpty()) {
                long ms = TrendContext.parse(date, "yyyy-MM-dd");
                if (ms < 0 || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return null;
                next.setTimeInMillis(ms);
            } else {
                do { next.add(Calendar.DATE, 1); } while (!PhoneMarket.session(next));
            }
            if (!PhoneMarket.session(next) || !PhoneMarket.iso(next.getTimeInMillis()).startsWith(date)) return null;
            double open = row.optDouble(1), close = row.optDouble(2), high = row.optDouble(3), low = row.optDouble(4);
            if (!(low > 0 && low <= Math.min(open, close) && Math.max(open, close) <= high && high < 1e8
                    && row.optDouble(5) > 0 && row.optDouble(5) < 1e16)) return null;
            if (activity) {
                double reference = close - row.optDouble(7);
                if ((row.length() != 8 && !(req.rawAmount && row.length()==9))
                        || !(reference > 0 && Math.abs(100*(close/reference-1)-row.optDouble(6)) <= .06)) return null;
            }
            out.put(req.tencent ? row : rows.getString(i));
            old = date; endClose = close;
        }
        if (out.length() < 20 || !old.equals(expected)) return null;
        JSONObject pruned;
        if (req.tencent) {
            JSONObject quotes = series.optJSONObject("qt");
            JSONArray q = quotes == null ? null : quotes.optJSONArray(req.symbol);
            if (q == null || !req.symbol.substring(2).equals(q.optString(2))) return null;
            String time = q.optString(30), compact = expected.replace("-", "");
            long stamp = TrendContext.parse(time, "yyyyMMddHHmmss");
            if (!time.matches("[0-9]{14}") || stamp <= 0 || stamp > now) return null;
            JSONObject kept = new JSONObject().put(seriesKey, out);
            if (time.startsWith(compact) && time.substring(8).compareTo("150000") >= 0) {
                if (!(Math.abs(q.optDouble(3) - endClose) <= .005001)) return null;
                JSONArray proof = new JSONArray().put(2, req.symbol.substring(2)).put(3, endClose).put(30, time);
                kept.put("qt", new JSONObject().put(req.symbol, proof));
            } else if (!time.startsWith(today.replace("-", "")) || today.equals(expected)
                    || !(Math.abs(q.optDouble(4) - endClose) <= .005001)) return null;
            pruned = new JSONObject().put("code", 0).put("data", new JSONObject().put(req.symbol, kept));
        } else {
            // This endpoint carries no close timestamp. Give same-day daily bars time to settle.
            if (today.equals(expected) && PhoneMarket.iso(now).substring(11, 16).compareTo("15:30") < 0) return null;
            JSONObject kept = new JSONObject().put("market", data.get("market")).put("code", data.get("code"))
                    .put("name", data.optString("name")).put("klines", out);
            pruned = new JSONObject().put("rc", 0).put("data", kept);
        }
        return new JSONObject().put("end", expected).put("close", endClose).put("payload", pruned.toString());
    }

    private static String filename(String url) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder();
            for (byte b : digest) name.append(Character.forDigit((b & 255) >> 4, 16)).append(Character.forDigit(b & 15, 16));
            return name + ".json";
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private JSONObject restore(String url) {
        File file = new File(disk, filename(url));
        if (!file.isFile() || file.length() <= 0 || file.length() > BYTES) return null;
        byte[] bytes = new byte[(int)file.length()];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readFully(bytes);
            JSONObject record = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            return url.equals(record.optString("url")) ? record : null;
        } catch (IOException | JSONException invalid) { return null; }
    }

    private void persist(String url, JSONObject record) {
        File tmp = null;
        try {
            if (!disk.isDirectory() && !disk.mkdirs()) return;
            byte[] bytes = record.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > BYTES) return;
            File file = new File(disk, filename(url));
            tmp = File.createTempFile("bars-", ".tmp", disk);
            try (FileOutputStream stream = new FileOutputStream(tmp)) { stream.write(bytes); }
            if (!tmp.renameTo(file) && (!file.delete() || !tmp.renameTo(file))) return;
            File[] files = disk.listFiles((dir, name) -> name.endsWith(".json"));
            if (files != null && files.length > LIMIT) {
                Arrays.sort(files, (a,b) -> Long.compare(a.lastModified(), b.lastModified()));
                for (int i = 0; i < files.length - LIMIT; i++) files[i].delete();
            }
        } catch (IOException | SecurityException ignored) { /* Android may reclaim cache storage. */ }
        finally { if (tmp != null && tmp.exists()) tmp.delete(); }
    }
}
