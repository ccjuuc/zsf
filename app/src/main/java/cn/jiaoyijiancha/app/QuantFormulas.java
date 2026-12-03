package cn.jiaoyijiancha.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Deterministic, zero-future-function technical formulas adapted from TongDaXin (通达信),
 * TongHuaShun (同花顺) and open-source A-share AI screeners (InStock / daily_stock_analysis):
 * MA(5/10/20/60), BIAS5 anti-chasing filter, VOL(5)/double-volume pillar, MACD(12,26,9),
 * KDJ(9,3,3), RSI(6,12), and four actionable pattern setups with a 0-100 composite score.
 */
final class QuantFormulas {
    private QuantFormulas() {}

    private static double round(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? Double.NaN : Math.round(v * 100.0) / 100.0;
    }

    private static double mean(double[] values, int end, int period) {
        if (end + 1 < period || period <= 0) return Double.NaN;
        double sum = 0;
        for (int i = end - period + 1; i <= end; i++) sum += values[i];
        return sum / period;
    }

    /** Extract validated chronological OHLCV arrays ending at {@code end} (up to 65 bars). */
    static JSONObject evaluate(JSONArray bars, int end) throws JSONException {
        if (bars == null || end < 19 || end >= bars.length()) return null;
        int start = Math.max(0, end - 64);
        List<double[]> valid = new ArrayList<>();
        String prevDate = "";
        for (int i = start; i <= end; i++) {
            JSONArray row = bars.optJSONArray(i);
            if (row == null || row.length() < 6) {
                valid.clear();
                prevDate = "";
                continue;
            }
            String d = row.optString(0);
            if (d.compareTo(prevDate) <= 0) {
                valid.clear();
            }
            prevDate = d;
            try {
                double o = Double.parseDouble(row.optString(1));
                double c = Double.parseDouble(row.optString(2));
                double h = Double.parseDouble(row.optString(3));
                double l = Double.parseDouble(row.optString(4));
                double v = Double.parseDouble(row.optString(5));
                if (!(o > 0 && c > 0 && h > 0 && l > 0 && v > 0
                        && l <= Math.min(o, c) && h >= Math.max(o, c)
                        && !Double.isInfinite(h) && !Double.isInfinite(v))) {
                    valid.clear();
                    continue;
                }
                valid.add(new double[]{o, c, h, l, v});
            } catch (NumberFormatException bad) {
                valid.clear();
            }
        }
        int n = valid.size();
        if (n < 20) return null;
        double[] open = new double[n], close = new double[n], high = new double[n], low = new double[n], vol = new double[n];
        for (int i = 0; i < n; i++) {
            double[] r = valid.get(i);
            open[i] = r[0]; close[i] = r[1]; high[i] = r[2]; low[i] = r[3]; vol[i] = r[4];
        }
        int last = n - 1;
        double c = close[last], o = open[last], l = low[last], prevC = close[last - 1];

        // 1. Moving Averages & BIAS5 (daily_stock_analysis anti-chasing rule: avoid BIAS5 > 5%)
        double ma5 = mean(close, last, 5);
        double ma10 = mean(close, last, 10);
        double ma20 = mean(close, last, 20);
        double prevMa20 = last >= 22 ? mean(close, last - 3, 20) : ma20;
        double ma60 = n >= 60 ? mean(close, last, 60) : Double.NaN;
        double bias5 = (c - ma5) / ma5 * 100.0;
        boolean maBull = ma5 >= ma10 && ma10 >= ma20 && (Double.isNaN(ma60) || ma20 >= ma60 * 0.99);
        boolean trendUp = maBull || (c >= ma20 && ma20 >= prevMa20 && ma5 >= ma20);

        // 2. Volume structure: VOL / REF(MA(V,5),1), shrink-volume pullback, 20-day double-volume bull bar
        double prevVol5 = mean(vol, last - 1, 5);
        double volRatio5 = prevVol5 > 0 ? vol[last] / prevVol5 : 1.0;
        boolean shrinkPullback = false;
        for (int i = Math.max(1, last - 3); i <= last - 1; i++) {
            double mv5 = i >= 5 ? mean(vol, i - 1, 5) : prevVol5;
            boolean nearSupport = low[i] <= mean(close, i, Math.min(10, i + 1)) * 1.025;
            if (mv5 > 0 && vol[i] < mv5 * 0.92 && (close[i] <= open[i] || close[i] <= close[i - 1]) && nearSupport) {
                shrinkPullback = true;
                break;
            }
        }
        boolean doubleVolBull20 = false;
        for (int i = Math.max(1, n - 20); i <= last; i++) {
            if (vol[i] >= vol[i - 1] * 1.8 && close[i] > open[i] && close[i] > close[i - 1]) {
                doubleVolBull20 = true;
                break;
            }
        }

        // 3. TongDaXin MACD(12, 26, 9): EMA12, EMA26, DIF, DEA, MACD = 2*(DIF-DEA)
        double ema12 = close[0], ema26 = close[0], dif = 0, dea = 0, prevDif = 0, prevDea = 0, prevHist = 0;
        for (int i = 1; i < n; i++) {
            prevDif = dif;
            prevDea = dea;
            prevHist = (prevDif - prevDea) * 2.0;
            ema12 = (ema12 * 11.0 + close[i] * 2.0) / 13.0;
            ema26 = (ema26 * 25.0 + close[i] * 2.0) / 27.0;
            dif = ema12 - ema26;
            dea = (dea * 8.0 + dif * 2.0) / 10.0;
        }
        double macdHist = (dif - dea) * 2.0;
        boolean macdGolden = prevDif <= prevDea && dif > dea;
        boolean macdBull = dif > dea && (dif >= 0 || macdHist > prevHist);

        // 4. TongDaXin KDJ(9, 3, 3): RSV(9), SMA(3,1)
        double k = 50.0, d = 50.0, j = 50.0, prevK = 50.0, prevD = 50.0, minJ5 = 100.0;
        for (int i = 0; i < n; i++) {
            int w = Math.max(0, i - 8);
            double llv = low[w], hhv = high[w];
            for (int m = w + 1; m <= i; m++) {
                llv = Math.min(llv, low[m]);
                hhv = Math.max(hhv, high[m]);
            }
            double rsv = hhv > llv ? (close[i] - llv) / (hhv - llv) * 100.0 : 50.0;
            prevK = k;
            prevD = d;
            k = (2.0 * k + rsv) / 3.0;
            d = (2.0 * d + k) / 3.0;
            j = 3.0 * k - 2.0 * d;
            if (i >= n - 5 && i < last) minJ5 = Math.min(minJ5, j);
        }
        boolean kdjGolden = (prevK <= prevD && k > d) || (k > d && k < 82.0);
        boolean kdjOverbought = j > 95.0 || k > 88.0;

        // 5. TongDaXin / TongHuaShun RSI(6, 12): SMA(MAX(C-LC,0), N, 1) / SMA(ABS(C-LC), N, 1) * 100
        double up6 = 0, abs6 = 0, rsi6 = 50.0, prevRsi6 = 50.0, minRsi5 = 100.0;
        for (int i = 1; i < n; i++) {
            double diff = close[i] - close[i - 1];
            double up = Math.max(diff, 0), ad = Math.abs(diff);
            up6 = i == 1 ? up : (up6 * 5.0 + up) / 6.0;
            abs6 = i == 1 ? ad : (abs6 * 5.0 + ad) / 6.0;
            prevRsi6 = rsi6;
            rsi6 = abs6 > 1e-9 ? up6 / abs6 * 100.0 : 50.0;
            if (i >= n - 5 && i < last) minRsi5 = Math.min(minRsi5, rsi6);
        }
        boolean rsiHealthy = rsi6 >= 50.0 && rsi6 <= 80.0;
        boolean rsiTurnUp = (minRsi5 < 38.0 || prevRsi6 < 42.0) && rsi6 > prevRsi6 + 2.0;

        // Price action context
        double high20 = high[n - 20], priorLow4 = low[n - 5], prevHigh10Close = close[n - 11];
        for (int i = n - 20; i <= last; i++) high20 = Math.max(high20, high[i]);
        for (int i = n - 5; i < last; i++) priorLow4 = Math.min(priorLow4, low[i]);
        for (int i = n - 10; i < last; i++) prevHigh10Close = Math.max(prevHigh10Close, close[i]);
        boolean bullishToday = c > prevC && c >= o;
        boolean reclaimMa5 = c >= ma5 && (l <= ma10 * 1.025 || close[last - 1] <= mean(close, last - 1, 5) * 1.015);
        double drawdown20Pct = (high20 - c) / high20 * 100.0;

        // 6. Minervini VCP / Boll Squeeze, O'Neil Pocket Pivot, OBV, and Volume-Weighted Chip Profile (WINNER/COST)
        int pre = last - 1;
        double bollWidthPct = bollWidth(close, last);
        double preBollWidth = pre >= 19 ? bollWidth(close, pre) : bollWidthPct;
        double checkBw = Double.isNaN(preBollWidth) ? bollWidthPct : Math.min(bollWidthPct, preBollWidth);
        double minBollWidth = checkBw;
        for (int i = Math.max(19, last - 39); i < pre; i++) {
            double bw = bollWidth(close, i);
            if (!Double.isNaN(bw)) minBollWidth = Math.min(minBollWidth, bw);
        }
        double hPre5 = high[pre - 4], lPre5 = low[pre - 4];
        for (int i = pre - 4; i <= pre; i++) { hPre5 = Math.max(hPre5, high[i]); lPre5 = Math.min(lPre5, low[i]); }
        int priorStart = Math.max(0, pre - 24);
        double hPrior = high[priorStart], lPrior = low[priorStart];
        for (int i = priorStart; i < pre - 4; i++) { hPrior = Math.max(hPrior, high[i]); lPrior = Math.min(lPrior, low[i]); }
        double amp5 = (hPre5 - lPre5) / lPre5, ampPrior = (hPrior - lPrior) / lPrior;
        boolean vcpSqueeze = (!Double.isNaN(checkBw) && checkBw <= minBollWidth * 1.35 && checkBw <= 18.0)
                || (ampPrior > 0.05 && amp5 <= ampPrior * 0.65 && (Double.isNaN(checkBw) || checkBw <= 22.0));

        double maxDownVol10 = 0;
        for (int i = Math.max(1, last - 10); i < last; i++) {
            if (close[i] < close[i - 1]) maxDownVol10 = Math.max(maxDownVol10, vol[i]);
        }
        boolean pocketPivot = bullishToday && (c - prevC) / prevC * 100.0 > 1.2
                && (maxDownVol10 > 0 ? vol[last] > maxDownVol10 : volRatio5 >= 1.5);

        double obv = 0, obvEma10 = 0, prevObv = 0;
        for (int i = 1; i < n; i++) {
            prevObv = obv;
            if (close[i] > close[i - 1]) obv += vol[i];
            else if (close[i] < close[i - 1]) obv -= vol[i];
            obvEma10 = i == 1 ? obv : (obvEma10 * 9.0 + obv * 2.0) / 11.0;
        }
        boolean obvBull = obv > obvEma10 && obv > prevObv;

        double[] chipMetrics = chipProfile(high, low, close, vol, c);
        double profitChipPct = chipMetrics[0]; // WINNER(C) %
        double chipConc90Pct = chipMetrics[1]; // 90% cost concentration %
        boolean tightChips = chipConc90Pct <= 18.0 && profitChipPct >= 70.0;

        // 7. Five classic TDX / THS / CANSLIM / VCP pattern formulas
        List<String> signals = new ArrayList<>();
        // Pattern 0: VCP口袋支点 (Minervini VCP/Boll Squeeze + O'Neil Pocket Pivot + OBV + Chip Lockup)
        boolean patternVcp = trendUp && (vcpSqueeze || tightChips) && (pocketPivot || volRatio5 >= 1.35)
                && obvBull && profitChipPct >= 65.0 && c >= ma5 && bias5 <= 5.5 && !kdjOverbought;
        if (patternVcp) signals.add("VCP口袋支点");

        // Pattern 1: 多头缩量回踩 (MA bullish trend + prior shrink-volume pullback + reclaim MA5 + low BIAS5)
        boolean patternPullback = trendUp && (shrinkPullback || reclaimMa5) && bullishToday
                && c >= ma5 && bias5 >= -1.0 && bias5 <= 5.0 && !kdjOverbought;
        if (patternPullback) signals.add("多头缩量回踩");

        // Pattern 2: 倍量蓄势突破 (20d double-volume accumulation + breakout over 10d close platform / volume expansion)
        boolean patternBreakout = doubleVolBull20 && bullishToday && c >= ma5 && dif >= dea
                && ((c > prevHigh10Close && volRatio5 >= 1.15) || (volRatio5 >= 1.6 && c > ma10))
                && bias5 <= 6.5 && !kdjOverbought;
        if (patternBreakout) signals.add("倍量蓄势突破");

        // Pattern 3: 指标金叉共振 (MACD + KDJ + RSI triple bullish alignment)
        boolean patternResonance = macdBull && kdjGolden && rsiHealthy && bullishToday
                && volRatio5 >= 0.9 && bias5 <= 5.5;
        if (patternResonance) signals.add("指标金叉共振");

        // Pattern 4: 超跌企稳反转 (THS oversold reversal: >=10% below 20d high, prior KDJ/RSI oversold, higher low above prior 4d low + reclaim MA5)
        boolean patternReversal = drawdown20Pct >= 10.0 && (minJ5 < 22.0 || rsiTurnUp)
                && l > priorLow4 && c >= ma5 && bullishToday && volRatio5 >= 1.05 && bias5 <= 5.0;
        if (patternReversal) signals.add("超跌企稳反转");

        // 8. Multi-factor AI composite score (0 - 100)
        int score = 0;
        // Trend & Chip Structure (0 - 30)
        if (maBull) score += 18;
        else if (trendUp) score += 12;
        else if (c >= ma5) score += 6;
        if (c >= ma20 && ma20 > prevMa20) score += 6;
        if (tightChips) score += 6;
        else if (profitChipPct >= 65.0) score += 3;
        // Volume-price, VCP & Pocket Pivot (0 - 28)
        if (pocketPivot) score += 8;
        else if (doubleVolBull20) score += 6;
        if (vcpSqueeze || shrinkPullback) score += 9;
        if (obvBull) score += 5;
        if (bullishToday && volRatio5 >= 1.1 && volRatio5 <= 3.2) score += 6;
        else if (bullishToday && volRatio5 >= 0.85) score += 3;
        // Indicator resonance (0 - 22)
        if (macdGolden) score += 9;
        else if (macdBull) score += 6;
        if (kdjGolden && !kdjOverbought) score += 7;
        if (rsiHealthy || rsiTurnUp) score += 6;
        // Anti-chasing BIAS5 discipline (0 - 20)
        if (bias5 >= -0.5 && bias5 <= 3.0) score += 20;
        else if (bias5 > 3.0 && bias5 <= 5.0) score += 14;
        else if (bias5 > 5.0 && bias5 <= 7.0) score += 5;
        else if (bias5 > 7.5) score -= 12;
        if (kdjOverbought) score -= 8;
        score = Math.max(0, Math.min(100, score));

        String primary = !signals.isEmpty() ? signals.get(0)
                : bias5 > 6.5 ? "短线乖离偏大"
                : trendUp ? "均线多头观察" : "震荡观察";
        StringBuilder desc = new StringBuilder();
        if (!signals.isEmpty()) {
            desc.append("命中【").append(join(signals)).append("】");
        } else {
            desc.append(primary);
        }
        desc.append(String.format(Locale.ROOT, "，量化评分 %d 分（BIAS5 %+.2f%%，获利盘 %.0f%%，90%%筹码集中度 %.1f%%",
                score, bias5, profitChipPct, chipConc90Pct));
        if (pocketPivot) desc.append("，口袋支点");
        if (vcpSqueeze) desc.append("，波动收缩");
        if (macdGolden) desc.append("，MACD金叉");
        else if (dif > dea) desc.append("，MACD多头");
        desc.append("）。");

        JSONArray tagArr = new JSONArray();
        for (String s : signals) tagArr.put(s);
        JSONObject out = new JSONObject()
                .put("score", score)
                .put("primaryPattern", primary)
                .put("patternMatched", !signals.isEmpty())
                .put("signals", tagArr)
                .put("ma5", round(ma5))
                .put("ma10", round(ma10))
                .put("ma20", round(ma20))
                .put("bias5Pct", round(bias5))
                // Keep the 0% and 5% filter boundaries independent of two-decimal presentation.
                .put("bias20Pct", Math.rint((c - ma20) / ma20 * 100.0 * 1e9) / 1e9)
                .put("volRatio5", round(volRatio5))
                .put("shrinkPullback", shrinkPullback)
                .put("doubleVol20", doubleVolBull20)
                .put("bollWidthPct", round(bollWidthPct))
                .put("vcpSqueeze", vcpSqueeze)
                .put("pocketPivot", pocketPivot)
                .put("obvBull", obvBull)
                .put("profitChipPct", round(profitChipPct))
                .put("chipConc90Pct", round(chipConc90Pct))
                .put("macdDif", round(dif))
                .put("macdDea", round(dea))
                .put("macdHist", round(macdHist))
                .put("macdBull", macdBull)
                .put("kdjK", round(k))
                .put("kdjD", round(d))
                .put("kdjJ", round(j))
                .put("rsi6", round(rsi6))
                .put("overbought", kdjOverbought || bias5 > 7.5)
                .put("summary", desc.toString());
        if (!Double.isNaN(ma60)) out.put("ma60", round(ma60));
        return out;
    }

    private static double bollWidth(double[] close, int end) {
        if (end < 19) return Double.NaN;
        double mid = mean(close, end, 20);
        if (!(mid > 0)) return Double.NaN;
        double sq = 0;
        for (int i = end - 19; i <= end; i++) {
            double d = close[i] - mid;
            sq += d * d;
        }
        double std = Math.sqrt(sq / 20.0);
        return 4.0 * std / mid * 100.0;
    }

    /** Approximates TongDaXin WINNER(C) and 90% COST concentration using decayed typical-price volume profile. */
    private static double[] chipProfile(double[] high, double[] low, double[] close, double[] vol, double spot) {
        int n = close.length;
        double[][] pairs = new double[n][2];
        double totalWeight = 0, profitWeight = 0;
        double decay = 1.0;
        for (int i = n - 1; i >= 0; i--) {
            double typ = (high[i] + low[i] + 2.0 * close[i]) / 4.0;
            double w = vol[i] * decay;
            pairs[i][0] = typ;
            pairs[i][1] = w;
            totalWeight += w;
            if (typ <= spot * 1.002) profitWeight += w;
            decay *= 0.96;
        }
        if (!(totalWeight > 0)) return new double[]{50.0, 20.0};
        java.util.Arrays.sort(pairs, (a, b) -> Double.compare(a[0], b[0]));
        double p05 = pairs[0][0], p95 = pairs[n - 1][0], cum = 0;
        boolean got05 = false;
        for (double[] p : pairs) {
            cum += p[1];
            if (!got05 && cum >= totalWeight * 0.05) { p05 = p[0]; got05 = true; }
            if (cum >= totalWeight * 0.95) { p95 = p[0]; break; }
        }
        double conc90 = (p95 + p05) > 0 ? (p95 - p05) / (p95 + p05) * 100.0 : 20.0;
        return new double[]{profitWeight / totalWeight * 100.0, conc90};
    }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append("·");
            sb.append(items.get(i));
        }
        return sb.toString();
    }
}
