package cn.jiaoyijiancha.app;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Qualifies industries on a completed prior decline and a time-stamped recovery ahead of the two indices. */
final class ReboundBoards {
    private static final String INDEX = "sz399317";
    private static final String EM = "https://push2his.eastmoney.com/api/qt/";
    private static final long MINUTE = 60_000L;

    private ReboundBoards() {}

    static List<JSONObject> select(List<JSONObject> shortlist, JSONObject broad, long marketConfirmedMs, long marketAsOfMs, long now,
                                   long deadline, ExecutorService pool) throws JSONException, InterruptedIOException {
        List<JSONObject> result = new ArrayList<>();
        if (shortlist.isEmpty() || marketConfirmedMs <= 0 || marketAsOfMs < marketConfirmedMs || marketAsOfMs > now) return result;
        List<Callable<JSONObject>> calls = new ArrayList<>();
        calls.add(() -> {
            JSONObject reply = SectorMembers.read("https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param="
                    + INDEX + ",day,,,25,qfq", deadline);
            return closes(TrendContext.tencent(reply, INDEX, false), marketAsOfMs);
        });
        for (JSONObject sector : shortlist) {
            String code = sector.getString("code"), name = sector.getString("name");
            calls.add(() -> {
                JSONObject history = SectorOrderFlow.radarCloses(code, name, now, deadline);
                if (history != null && history.length() >= 21) return history;
                String url = EM + "stock/kline/get?secid=90." + code + "&klt=101&end=20500101&lmt=25"
                        + "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56&fqt=0";
                return closes(TrendContext.east(SectorMembers.read(url, deadline), "90." + code, name), marketAsOfMs);
            });
            calls.add(() -> SectorMembers.read(EM + "stock/trends2/get?secid=90." + code + "&ndays=1"
                    + "&fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13&fields2=f51,f52,f53,f54,f55,f56,f57,f58", deadline));
        }
        JSONObject[] replies = MarketRadar.fetchTasks(pool, deadline, calls);
        for (int i = 0; i < shortlist.size(); i++) {
            JSONObject passed = measure(shortlist.get(i), replies[1+2*i], replies[0], replies[2+2*i], broad,
                    marketConfirmedMs, marketAsOfMs, now);
            if (passed != null) result.add(passed);
        }
        // Both confirmation patterns qualify. Keep the radar's current relative-strength and breadth ordering.
        return result;
    }

    private static boolean positive(double n) { return n > 0 && n < 1e8; }
    private static double pct(double end, double start) { return (end / start - 1) * 100; }
    private static double round(double n) { return Math.round(n * 100) / 100.0; }

    /** An uncached provider response can include today's unfinished candle. Never count it in the prior window. */
    static JSONObject closes(TrendContext.History history, long asOf) throws JSONException {
        JSONObject verified = new JSONObject();
        if (history == null) return verified;
        String previous = "", today = PhoneMarket.iso(asOf).substring(0,10);
        for (int i = 0; i < history.bars.length(); i++) {
            JSONArray bar = history.bars.optJSONArray(i);
            if (bar == null || bar.length() < 6) return new JSONObject();
            String date = bar.optString(0);
            if (date.compareTo(previous) <= 0 || date.compareTo(today) > 0) return new JSONObject();
            previous = date;
            if (date.equals(today)) continue;
            double open = bar.optDouble(1), close = bar.optDouble(2), high = bar.optDouble(3), low = bar.optDouble(4);
            if (!(positive(low) && positive(high) && low <= Math.min(open,close) && Math.max(open,close) <= high
                    && bar.optDouble(5) > 0 && bar.optDouble(5) < 1e16)) return new JSONObject();
            verified.put(date, close);
        }
        return verified;
    }

    static JSONObject measure(JSONObject sector, JSONObject board, JSONObject benchmark, JSONObject minutes,
                              long marketConfirmedMs, long marketAsOfMs, long now) throws JSONException {
        return measure(sector,board,benchmark,minutes,null,marketConfirmedMs,marketAsOfMs,now);
    }

    static JSONObject measure(JSONObject sector, JSONObject board, JSONObject benchmark, JSONObject minutes, JSONObject broad,
                              long marketConfirmedMs, long marketAsOfMs, long now) throws JSONException {
        if (board == null || benchmark == null || minutes == null || marketConfirmedMs <= 0 || marketConfirmedMs > marketAsOfMs
                || marketAsOfMs > now || !PhoneMarket.comparableSnapshot(marketAsOfMs, now, 180_000)
                || !(sector.optDouble("breadthPct") >= 0 && sector.optDouble("breadthPct") <= 100)) return null;
        String today = PhoneMarket.iso(marketAsOfMs).substring(0,10);
        long midnight = TrendContext.parse(today, "yyyy-MM-dd");
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(midnight);
        if (!PhoneMarket.session(day) || marketConfirmedMs < midnight || marketConfirmedMs % MINUTE != 0) return null;
        // The 21 endpoints are the identical sessions in both indices; gaps cannot silently shorten the horizon.
        String[] dates = new String[21];
        for (int i = 0; i < dates.length; i++) {
            do { day.add(Calendar.DATE, -1); } while (!PhoneMarket.session(day));
            String date = PhoneMarket.iso(day.getTimeInMillis()).substring(0,10);
            if (!positive(board.optDouble(date)) || !positive(benchmark.optDouble(date))) return null;
            dates[i] = date;
        }
        String priorThrough = dates[0], priorFrom = dates[20];
        double priorClose = board.getDouble(priorThrough);
        double boardReturn = pct(priorClose, board.getDouble(priorFrom));
        double marketReturn = pct(benchmark.getDouble(priorThrough), benchmark.getDouble(priorFrom));
        String frame = "window20", from = priorFrom;
        double formationBoard = boardReturn, formationMarket = marketReturn;
        if (!hasDeclined(formationBoard, formationMarket)) {
            // Search the twenty latest completed closes, newest first so equal highs use their latest date.
            int peak = 0;
            for (int i = 1; i < 20; i++) if (board.getDouble(dates[i]) > board.getDouble(dates[peak])) peak = i;
            from = dates[peak];
            formationBoard = pct(priorClose, board.getDouble(from));
            formationMarket = pct(benchmark.getDouble(priorThrough), benchmark.getDouble(from));
            if (!hasDeclined(formationBoard, formationMarket)) return null;
            frame = "fromHigh";
        }
        int confirmation = (int)((marketConfirmedMs - midnight) / MINUTE);
        int marketMinute = (int)((marketAsOfMs - midnight) / MINUTE);
        int currentMinute = (int)((now - midnight) / MINUTE);
        MinuteTape tape = tape(sector, minutes, today, priorClose, marketMinute, currentMinute);
        if (tape == null) return null;
        long boardAsOf = midnight + (tape.last+1)*MINUTE;
        double base = board.getDouble(dates[2]);
        long stabilized;
        String why;
        JSONObject out = new JSONObject(sector.toString());
        if (priorBase(board, benchmark, dates) && tape.heldFromOpen(base)) {
            stabilized = TrendContext.parse(priorThrough + " 15:00", "yyyy-MM-dd HH:mm");
            why = priorThrough + " 收盘确认板块连续两日抬高，同期国证A指累计和末日均未上涨；今日分时守住 "
                    + dates[2] + " 的阶段收盘低点。";
            out.put("stabilizationFrame", "priorClose").put("priorBaseDate", dates[2]).put("priorBaseClose", base);
        } else {
            int stable = tape.intradayStable(priorClose, confirmation);
            if (stable < 0) return null;
            stabilized = midnight + stable * MINUTE;
            int lead = confirmation - stable;
            why = "板块 " + PhoneMarket.iso(stabilized).substring(11,16) + " 分时确认企稳，领先沪深分时确认 " + lead + " 分钟。";
            out.put("stabilizationFrame", "intraday").put("leadMinutes", lead);
        }
        String basis = "window20".equals(frame) ? "20日累计" : "板块自窗口最高收盘回落";
        String reason = String.format(Locale.ROOT, "%s（%s 至 %s）板块 %+.1f%%、同期国证A指 %+.1f%%；%s%s",
                basis, from, priorThrough, formationBoard, formationMarket, why, sector.optString("reason"));
        JSONObject recovery=ReboundRecovery.missing("国证A指或行业缺少同一时段的价格。");
        if (broad!=null && "399317".equals(broad.optString("f12")) && broad.optInt("f13",-1)==0) {
            long indexAt=broad.optLong("f124")*1000L;
            double indexNow=broad.optDouble("f2"), priorIndex=benchmark.getDouble(priorThrough);
            if (indexAt>=midnight && indexAt<=now && positive(indexNow)
                    && Math.abs(pct(indexNow,priorIndex)-broad.optDouble("f3"))<=.03) {
                int slot=Math.min(tape.last,(int)((indexAt-midnight)/MINUTE)-1);
                if (slot>=570 && slot<900 && positive(tape.closes[slot])) {
                    recovery=ReboundRecovery.board(sector.getString("code"),"399317",board,benchmark,
                            tape.closes[slot],midnight+(slot+1)*MINUTE,indexNow,indexAt,now);
                }
            }
        }
        long validUntil=Math.min(boardAsOf, marketAsOfMs)+180_000;
        if (recovery.optBoolean("available")) validUntil=Math.min(validUntil,
                Math.min(recovery.getLong("asOfMs"),recovery.getLong("referenceAsOfMs"))+180_000);
        return out.put("earlyStabilized", true).put("priorFrom", priorFrom)
                .put("recovery",recovery)
                .put("priorThrough", priorThrough).put("prior20Pct", round(boardReturn))
                .put("benchmarkPrior20Pct", round(marketReturn)).put("priorExcessPp", round(boardReturn-marketReturn))
                .put("formationFrame", frame).put("formationFrom", from).put("formationSectorPct", round(formationBoard))
                .put("formationBenchmarkPct", round(formationMarket))
                .put("stabilizedAtMs", stabilized).put("marketConfirmedAtMs", marketConfirmedMs)
                .put("boardMinuteAsOfMs", boardAsOf).put("validUntilMs", validUntil)
                .put("stabilizedAt", PhoneMarket.iso(stabilized)).put("marketConfirmedAt", PhoneMarket.iso(marketConfirmedMs)).put("reason", reason);
    }

    private static boolean hasDeclined(double industry, double benchmark) {
        return industry <= -5 + 1e-8 && industry - benchmark <= -2 + 1e-8;
    }

    private static boolean priorBase(JSONObject board, JSONObject benchmark, String[] dates) {
        double bottom = board.optDouble(dates[2]), firstUp = board.optDouble(dates[1]), secondUp = board.optDouble(dates[0]);
        if (!(firstUp > bottom && secondUp > firstUp && pct(secondUp,bottom) >= .35 - 1e-8
                && benchmark.optDouble(dates[0]) <= Math.min(benchmark.optDouble(dates[2]),benchmark.optDouble(dates[1])))) return false;
        // The close before the turn was a new five-session closing low.
        for (int i = 3; i <= 6; i++) if (board.optDouble(dates[i]) <= bottom) return false;
        return true;
    }

    private static final class MinuteTape {
        final double[] closes = new double[901], lows = new double[901], highs = new double[901];
        int last = -1;

        boolean heldFromOpen(double base) {
            for (int m = 570; m <= last; m++) {
                if (m > 690 && m < 780 || m == 690 && lows[m] == 0) continue;
                if (lows[m] < base) return false; // Missing active minutes have zero low.
            }
            return pct(closes[last],base) >= .35 - 1e-8;
        }

        int intradayStable(double priorClose, int confirmation) {
            int start = last >= 780 ? 780 : 570;
            if (confirmation <= start) return -1;
            int first = Math.max(start, confirmation-60);
            while (first < last && closes[first] == 0) first++;
            int trough = first;
            for (int m = first+1; m <= last; m++) {
                if (closes[m] == 0) return -1;
                if (lows[m] <= lows[trough]) trough = m;
            }
            double peak = first == 570 ? priorClose : closes[first];
            for (int m = first; m < trough; m++) peak = Math.max(peak, highs[m]);
            if (pct(lows[trough], peak) > -.35 + 1e-8 || pct(closes[last], lows[trough]) < .35 - 1e-8) return -1;
            for (int m = trough+5; m+1 < confirmation; m++) {
                if (pct(closes[m], lows[trough]) >= .35 - 1e-8 && closes[m] > closes[m-2] && closes[m-2] >= closes[m-5]) return m+1;
            }
            return -1;
        }
    }

    /** An Eastmoney minute is treated conservatively as known at the following whole minute (also used by SectorMembers). */
    private static MinuteTape tape(JSONObject sector, JSONObject reply, String today, double priorClose,
                                   int marketMinute, int currentMinute) {
        JSONObject data = reply.optJSONObject("data");
        if (data == null || reply.optInt("rc", -1) != 0 || data.optInt("market", -1) != 90
                || !sector.optString("code").equals(data.optString("code")) || !sector.optString("name").equals(data.optString("name"))
                || !(Math.abs(data.optDouble("preClose") - priorClose) <= .011)) return null;
        int start = marketMinute >= 780 && marketMinute <= 900 ? 780 : marketMinute >= 570 && marketMinute <= 690 ? 570 : -1;
        if (start < 0) return null;
        JSONArray rows = data.optJSONArray("trends");
        if (rows == null || rows.length() > 250) return null;
        MinuteTape tape = new MinuteTape();
        int previous = -1;
        for (int i = 0; i < rows.length(); i++) {
            String[] f = rows.optString(i).split(",", -1);
            if (f.length != 8 || !f[0].startsWith(today + " ") || f[0].length() != 16
                    || !f[0].substring(11).matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) return null;
            int slot = Integer.parseInt(f[0].substring(11,13))*60 + Integer.parseInt(f[0].substring(14,16));
            if (slot <= previous) return null;
            previous = slot;
            if (slot < 570 || slot + 1 > currentMinute || slot > 690 && slot < 780 || slot >= 900) continue;
            double open = HistoryLedger.number(f[1]), close = HistoryLedger.number(f[2]);
            double high = HistoryLedger.number(f[3]), low = HistoryLedger.number(f[4]);
            if (!(positive(low) && positive(high) && low <= Math.min(open,close) && Math.max(open,close) <= high)) return null;
            tape.closes[slot] = close;
            tape.lows[slot] = low;
            tape.highs[slot] = high;
            tape.last = slot;
        }
        return tape.last >= start && tape.last+1 >= marketMinute ? tape : null;
    }
}
