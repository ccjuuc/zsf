package cn.jiaoyijiancha.app;

import java.time.LocalDate;
import org.json.JSONArray;
import org.json.JSONObject;

public final class QuantFormulasChecks {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static JSONArray bar(String date, double o, double c, double h, double l, double v) {
        return new JSONArray().put(date).put(String.valueOf(o)).put(String.valueOf(c))
                .put(String.valueOf(h)).put(String.valueOf(l)).put(String.valueOf(v));
    }

    public static void main(String[] args) throws Exception {
        // 1. Bullish trend + double-volume accumulation + shrink-volume pullback + reclaim MA5
        JSONArray pullbackBars = new JSONArray();
        LocalDate d = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 60; i++) {
            while (d.getDayOfWeek().getValue() > 5) d = d.plusDays(1);
            double base = 10.0 + i * 0.06;
            double o = base - 0.05, c = base + 0.05, h = base + 0.15, l = base - 0.12, v = 10000;
            if (i == 50) { // Double-volume bull bar within 20 sessions
                o = base - 0.05; c = base + 0.35; h = base + 0.40; l = base - 0.08; v = 22000;
            } else if (i == 57 || i == 58) { // Shrink-volume pullback near MA5/MA10
                c = base - 0.12; o = base + 0.02; h = base + 0.05; l = base - 0.22; v = 6500;
            } else if (i == 59) { // Today: mild volume expansion, bullish reclaim of MA5, low BIAS5
                o = base - 0.08; c = base + 0.16; h = base + 0.22; l = base - 0.14; v = 14500;
            }
            pullbackBars.put(bar(d.toString(), o, c, h, l, v));
            d = d.plusDays(1);
        }
        JSONObject pb = QuantFormulas.evaluate(pullbackBars, pullbackBars.length() - 1);
        check(pb != null && pb.getBoolean("patternMatched"), "pullback setup matched");
        check(pb.has("ma60") && pb.getDouble("ma5") > pb.getDouble("ma20"), "MA60 and bullish MA stack");
        check(pb.getBoolean("shrinkPullback") && pb.getBoolean("doubleVol20"), "TDX shrink pullback + double volume");
        check(pb.getDouble("bias5Pct") <= 5.0 && pb.getInt("score") >= 65, "controlled BIAS5 and high AI score");

        // 2. Overextended chasing bar (BIAS5 > 8%, KDJ overbought) gets penalized and flagged
        JSONArray chased = new JSONArray();
        d = LocalDate.of(2026, 10, 1);
        for (int i = 0; i < 25; i++) {
            while (d.getDayOfWeek().getValue() > 5) d = d.plusDays(1);
            double c = i < 21 ? 10.0 : 10.0 + (i - 20) * 1.1;
            chased.put(bar(d.toString(), c - 0.2, c, c + 0.05, c - 0.25, 15000));
            d = d.plusDays(1);
        }
        JSONObject hot = QuantFormulas.evaluate(chased, chased.length() - 1);
        check(hot != null && hot.getDouble("bias5Pct") > 7.5 && hot.getBoolean("overbought")
                && !hot.getBoolean("patternMatched"), "chasing high BIAS5 flagged as overbought");

        // 3. Oversold reversal pattern (>=10% off 20d high, prior KDJ/RSI oversold, higher low + reclaim MA5)
        JSONArray rev = new JSONArray();
        d = LocalDate.of(2026, 10, 1);
        for (int i = 0; i < 25; i++) {
            while (d.getDayOfWeek().getValue() > 5) d = d.plusDays(1);
            double c = i < 5 ? 14.0 : 14.0 - Math.min(17, i - 4) * 0.22;
            double o = c + 0.08, h = c + 0.15, l = c - 0.12, v = 10000;
            if (i == 22) { c = 10.20; o = 10.45; h = 10.50; l = 10.00; v = 8000; }
            if (i == 23) { c = 10.25; o = 10.22; h = 10.35; l = 10.10; v = 8500; }
            if (i == 24) { o = 10.26; c = 10.65; h = 10.72; l = 10.20; v = 15000; }
            rev.put(bar(d.toString(), o, c, h, l, v));
            d = d.plusDays(1);
        }
        JSONObject turn = QuantFormulas.evaluate(rev, rev.length() - 1);
        check(turn != null && turn.getJSONArray("signals").toString().contains("超跌企稳反转"), "THS oversold reversal matched");
        // Breaking below prior 4-day low (new crash low today) must NOT match oversold reversal
        rev.put(rev.length() - 1, bar("2026-11-04", 10.26, 10.65, 10.72, 9.95, 15000));
        JSONObject newLowBounce = QuantFormulas.evaluate(rev, rev.length() - 1);
        check(newLowBounce != null && !newLowBounce.getJSONArray("signals").toString().contains("超跌企稳反转"),
                "new 5-day crash low rejected by priorLow4 check");

        // 4. VCP Boll squeeze + O'Neil Pocket Pivot + OBV bull + Chip Concentration (COST/WINNER)
        JSONArray vcp = new JSONArray();
        d = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 45; i++) {
            while (d.getDayOfWeek().getValue() > 5) d = d.plusDays(1);
            double c = 20.0 + (i < 20 ? (i % 2 == 0 ? 0.6 : -0.5) : i * 0.015);
            double amp = i < 25 ? 0.90 : 0.12; // tight volatility contraction in recent bars
            double o = c - 0.03, h = c + amp, l = c - amp, v = 9000;
            if (i >= 34 && i <= 43 && i % 3 == 0) { // small down days with max down vol = 8200
                o = c + 0.06; c = c - 0.04; v = 8200;
            }
            if (i == 44) { // Pocket pivot breakout: +2.6% gain, vol 13500 > max prior 10d down vol (8200)
                o = 20.60; c = 21.15; h = 21.22; l = 20.58; v = 13500;
            }
            vcp.put(bar(d.toString(), o, c, h, l, v));
            d = d.plusDays(1);
        }
        JSONObject pp = QuantFormulas.evaluate(vcp, vcp.length() - 1);
        check(pp != null && pp.getBoolean("vcpSqueeze") && pp.getBoolean("pocketPivot") && pp.getBoolean("obvBull"),
                "VCP squeeze + O'Neil pocket pivot + OBV bull detected");
        check("VCP口袋支点".equals(pp.getJSONArray("signals").getString(0)), "VCP pocket pivot ranked top signal");
        check(pp.getDouble("profitChipPct") > 75.0 && pp.getDouble("chipConc90Pct") > 0.0,
                "WINNER profit chips and 90% COST concentration computed");

        // 5. Short history (<20 bars) returns null cleanly
        JSONArray shortBars = new JSONArray();
        for (int i = 0; i < 19; i++) shortBars.put(pullbackBars.getJSONArray(i));
        check(QuantFormulas.evaluate(shortBars, 18) == null, "under 20 bars rejected");
        System.out.println("QuantFormulasChecks passed");
    }
}
