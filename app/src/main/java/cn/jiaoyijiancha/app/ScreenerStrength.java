package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/** Relative price change since the previous close, used for both market candidates and the submitted stock. */
final class ScreenerStrength {
    private ScreenerStrength() {}

    static double relativeChange(double assetPct, double benchmarkPct) {
        if (!(assetPct > -100 && benchmarkPct > -100) || Double.isInfinite(assetPct) || Double.isInfinite(benchmarkPct))
            return Double.NaN;
        double result = (assetPct - benchmarkPct) / (1 + benchmarkPct / 100);
        return Double.isInfinite(result) ? Double.NaN : result;
    }

    private static boolean synchronous(long stamp, long stockStamp, long now) {
        return PhoneMarket.comparableSnapshot(stamp, now, 180000) && Math.abs(stamp - stockStamp) < 180000;
    }

    private static String describeGaps(double industry, double stock) {
        // A display tolerance in percentage points, not an execution threshold.
        if (Math.abs(stock) < 0.10 && industry <= -0.10) return "个股贴近同行，落后主要来自行业";
        if (stock <= -0.10 && industry >= 0.10) return "行业领先大盘，个股落后同行";
        if (stock <= -0.10 && industry <= -0.10) return "行业落后大盘，个股又落后同行";
        if (stock <= -0.10 && Math.abs(industry) < 0.10) return "行业贴近大盘，落后主要来自个股";
        return "";
    }

    private static String assessment(double marketRelative, double industryRelative, JSONObject bar) {
        if (Double.isNaN(marketRelative) || Double.isNaN(industryRelative)) return "同步基准不足";
        if (bar == null) return "同刻量能待确认";
        String trend = bar.optString("priceTrend");
        if (marketRelative > 0 && industryRelative > 0) {
            if (bar.optDouble("slotVolumeRatio") < 1) return "相对走强，同期量能偏低";
            return "上涨".equals(trend) ? "相对强势与分时价量一致" : "相对走强，分时涨势待确认";
        }
        if (marketRelative < 0 && industryRelative < 0)
            return "上涨".equals(trend) ? "分时回升，相对表现仍落后" : "相对大盘和行业均偏弱";
        return marketRelative == 0 && industryRelative == 0 ? "与两项基准同步" : "相对两个基准的表现分化";
    }

    static JSONObject forOrder(String code, JSONObject stock, JSONObject sector, JSONObject minutes, long now) throws JSONException {
        if (code == null || stock == null || !code.equals(stock.optString("code")) || !stock.optBoolean("usableForReview")) return null;
        String stamp = stock.optString("asOf");
        long stockStamp = TradeTiming.timestamp(stamp);
        if (!PhoneMarket.comparableSnapshot(stockStamp, now, 180000)) return null;
        double change = stock.optDouble("changePct");
        String benchmarkCode;
        try { benchmarkCode = PhoneMarket.benchmark(PhoneMarket.symbol(code)).substring(2); }
        catch (IOException unknown) { return null; }
        JSONObject benchmark = stock.optJSONObject("benchmark");
        double marketRelative = Double.NaN, industryRelative = Double.NaN;
        double marketChange = Double.NaN, industryChange = Double.NaN;
        StringBuilder summary = new StringBuilder();
        if (benchmark != null && benchmarkCode.equals(benchmark.optString("code")) && benchmark.optBoolean("usableForReview")
                && stock.optString("freshness").equals(benchmark.optString("freshness"))
                && synchronous(TradeTiming.timestamp(benchmark.optString("asOf")), stockStamp, now)) {
            marketChange = benchmark.optDouble("changePct");
            marketRelative = relativeChange(change, marketChange);
            if (!Double.isNaN(marketRelative)) summary.append(String.format(Locale.ROOT, "相对%s %+.2f%%",
                    benchmark.optString("name", "大盘指数"), marketRelative));
        }
        if (sector != null && code.equals(sector.optString("forStockCode"))
                && sector.optString("boardCode").matches("BK[0-9]{4,6}")
                && TradeTiming.timestamp(sector.optString("asOf")) == sector.optLong("quoteTimeMs")
                && synchronous(sector.optLong("quoteTimeMs"), stockStamp, now)) {
            industryChange = sector.optDouble("boardChangePct");
            industryRelative = relativeChange(change, industryChange);
            if (!Double.isNaN(industryRelative)) {
                if (summary.length() > 0) summary.append("，");
                summary.append(String.format(Locale.ROOT, "相对%s %+.2f%%", sector.optString("name", "行业指数"), industryRelative));
            }
        }
        JSONObject evidence = new JSONObject();
        String gapReading = "";
        if (!Double.isNaN(marketRelative) && !Double.isNaN(industryRelative)
                && Math.abs(sector.optLong("quoteTimeMs") - TradeTiming.timestamp(benchmark.optString("asOf"))) < 180000) {
            // Percentage-point differences add back to the observed stock-minus-market difference.
            double industryGap = industryChange - marketChange, stockGap = change - industryChange;
            evidence.put("industryMinusMarketPp", Math.round(industryGap * 100) / 100d)
                    .put("stockMinusIndustryPp", Math.round(stockGap * 100) / 100d);
            gapReading = describeGaps(evidence.getDouble("industryMinusMarketPp"), evidence.getDouble("stockMinusIndustryPp"));
            summary.setLength(0);
            summary.append(String.format(Locale.ROOT, "%s相对%s %+.2f 个百分点，%s相对该行业 %+.2f 个百分点。",
                    sector.optString("name", "行业"), benchmark.optString("name", "大盘"),
                    industryGap, stock.optString("name", "个股"), stockGap));
        } else if (summary.length() > 0) summary.insert(0, "较昨收比价变化，").append("。");
        JSONObject breadth = sector == null || Double.isNaN(industryRelative) ? null : sector.optJSONObject("breadth");
        if (breadth != null) {
            int up = breadth.optInt("up", -1), down = breadth.optInt("down", -1), flat = breadth.optInt("flat", -1);
            if (up >= 0 && down >= 0 && flat >= 0 && (long)up + down > 0 && (long)up + down + flat < 10000) {
                double share = 100d * up / (up + down);
                evidence.put("industryAdvancingPctExFlat", Math.round(share * 10) / 10d);
                summary.append(String.format(Locale.ROOT, "行业%d涨%d跌，上涨占%.1f%%（剔除平盘）。", up, down, share));
            }
        }
        JSONObject bar = minutes == null || !code.equals(minutes.optString("forStockCode")) ? null : minutes.optJSONObject("stock");
        boolean confirmedVolume = recentBar(bar, stock);
        if (confirmedVolume) {
            summary.append(String.format(Locale.ROOT, "%s 完整5分钟成交量为此前%d个交易日同时段均量的 %.2f 倍。",
                    bar.getString("barTime"), bar.getInt("referenceSessions"), bar.getDouble("slotVolumeRatio")));
        }
        String assessment = assessment(marketRelative, industryRelative, confirmedVolume ? bar : null);
        if (!gapReading.isEmpty()) {
            if ("相对大盘和行业均偏弱".equals(assessment)) assessment = gapReading;
            else assessment = gapReading + "，" + assessment;
        }
        summary.insert(0, stamp.substring(0, 16).replace('T',' ') + "　" + assessment + "。");
        evidence.put("summary", summary.toString()).put("asOf", stamp).put("assessment", assessment);
        if (!Double.isNaN(marketRelative)) evidence.put("vsMarketPct", Math.round(marketRelative * 100) / 100d);
        if (!Double.isNaN(industryRelative)) evidence.put("vsSectorPct", Math.round(industryRelative * 100) / 100d);
        return evidence;
    }

    private static boolean recentBar(JSONObject bar, JSONObject stock) {
        if (bar == null || !bar.optBoolean("available")) return false;
        String stamp = stock.optString("asOf"), barTime = bar.optString("barTime");
        int quoteMinute = Integer.parseInt(stamp.substring(11,13)) * 60 + Integer.parseInt(stamp.substring(14,16));
        int end = (quoteMinute - 1) / 5 * 5;
        if ("午间快照".equals(stock.optString("freshness")) && quoteMinute == 690) end = 690;
        if ("收盘后快照".equals(stock.optString("freshness")) && quoteMinute >= 900) end = 900;
        if (end < 575 || (end > 690 && end < 785) || end > 900) return false;
        String expected = String.format(Locale.ROOT, "%02d:%02d", end / 60, end % 60);
        double ratio = bar.optDouble("slotVolumeRatio");
        int samples = bar.optInt("referenceSessions");
        return expected.equals(barTime) && (stamp.substring(0, 10) + " " + expected).equals(bar.optString("asOf"))
                && samples >= 3 && samples <= 4 && ratio >= 0 && !Double.isInfinite(ratio);
    }
}
