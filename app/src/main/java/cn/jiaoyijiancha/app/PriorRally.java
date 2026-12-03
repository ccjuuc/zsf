package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Compare one complete session of minute closes against each instrument's published reference close. */
final class PriorRally {
    private static final int MINUTES = 241; // 09:30–11:30, 13:01–15:00.
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final String[] CLOCK = new String[MINUTES];
    static {
        for (int i = 0; i < CLOCK.length; i++) {
            int minute = i <= 120 ? 570 + i : 660 + i;
            CLOCK[i] = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
        }
    }
    private PriorRally() {}

    static final class Tape {
        final String date, name;
        final BigDecimal reference;
        final BigDecimal[] prices = new BigDecimal[MINUTES];
        final boolean[] traded = new boolean[MINUTES];
        Tape(String date, String name, BigDecimal reference) {
            this.date = date; this.name = name; this.reference = reference;
        }
    }

    private static String time(int slot) {
        return CLOCK[slot];
    }

    static Tape tape(JSONArray rows, String date, String name, String reference) {
        BigDecimal base = TrendContext.number(reference);
        if (base == null || base.signum() <= 0 || rows == null || rows.length() > 1300) return null;
        Tape out = new Tape(date, name, base);
        int slot = 0;
        String prefix = date + " ";
        for (int i = 0; i < rows.length(); i++) {
            String row = rows.optString(i);
            if (!row.startsWith(prefix)) continue;
            String[] fields = row.split(",", -1);
            if (fields.length != 3 || fields[0].length() != 16) return null;
            String at = fields[0].substring(11);
            if (at.compareTo("09:30") < 0 || at.compareTo("15:00") > 0
                    || (at.compareTo("11:30") > 0 && at.compareTo("13:01") < 0)) continue;
            if (slot == MINUTES || !time(slot).equals(at)) return null;
            BigDecimal price = TrendContext.number(fields[1]), volume = TrendContext.number(fields[2]);
            if (price == null || price.signum() <= 0 || volume == null) return null;
            out.prices[slot] = price;
            out.traded[slot++] = volume.signum() > 0;
        }
        if (slot != MINUTES) return null;
        for (boolean traded : out.traded) if (traded) return out;
        return null;
    }

    static Tape east(JSONObject reply, String secid, String date) {
        JSONObject data = reply.optJSONObject("data");
        if (reply.optInt("rc", -1) != 0 || data == null
                || !secid.equals(data.optString("market") + "." + data.optString("code"))) return null;
        JSONArray rows = data.optJSONArray("trends");
        // Eastmoney publishes a single latest-day preClose for the complete multi-day response.
        if (rows == null || rows.length() == 0 || rows.length() > 1300
                || !rows.optString(rows.length()-1).startsWith(date + " ")) return null;
        String previous = "";
        for (int i = 0; i < rows.length(); i++) {
            String row = rows.optString(i);
            if (row.length() < 17) return null;
            String stamp = row.substring(0, 16);
            if (stamp.compareTo(previous) <= 0) return null;
            previous = stamp;
        }
        return tape(rows, date, data.optString("name"), data.optString("preClose"));
    }

    private static int first(Tape tape, int level, boolean requireTrade) {
        BigDecimal target = tape.reference.multiply(BigDecimal.valueOf(100 + level));
        for (int i = 0; i < MINUTES; i++)
            if ((!requireTrade || tape.traded[i]) && tape.prices[i].multiply(HUNDRED).compareTo(target) >= 0) return i;
        return -1;
    }

    private static double gain(Tape tape, int slot) {
        return tape.prices[slot].subtract(tape.reference).multiply(HUNDRED)
                .divide(tape.reference, 2, RoundingMode.HALF_UP).doubleValue();
    }

    static JSONObject compare(Tape market, Tape stock) throws JSONException {
        if (market == null || stock == null || !market.date.equals(stock.date)) return null;
        int level = 3, indexAt = first(market, level, false);
        while (indexAt < 0 && level > 1) indexAt = first(market, --level, false);
        if (indexAt < 0 || !stock.traded[indexAt]) return null;
        int stockAt = first(stock, level, true), marketOne = first(market, 1, false), stockOne = first(stock, 1, true);
        int close = MINUTES - 1;
        double indexGain = gain(market, indexAt), stockGain = gain(stock, indexAt);
        double indexClose = gain(market, close), stockClose = gain(stock, close);
        String summary = String.format(Locale.ROOT,
                "%s %s在 %s 首次达到 +%d%%，该分钟指数 %+.2f%%、个股 %+.2f%%。15:00 收盘分别为 %+.2f%%、%+.2f%%。",
                market.date, market.name, time(indexAt), level, indexGain, stockGain, indexClose, stockClose);
        if (level > 1 && stockAt < 0 && stockOne >= 0)
            summary += "首次达到 +1% 的时间分别为 " + time(marketOne) + " 和 " + time(stockOne) + "。";
        return new JSONObject().put("date", stock.date).put("benchmark", market.name)
                .put("thresholdPct", level).put("firstTime", time(indexAt)).put("marketAtPct", indexGain)
                .put("stockAtPct", stockGain).put("marketClosePct", indexClose).put("stockClosePct", stockClose)
                .put("marketFirst1Time", time(marketOne)).put("stockFirst1Time", stockOne < 0 ? null : time(stockOne))
                .put("stockThresholdTime", stockAt < 0 ? null : time(stockAt)).put("summary", summary);
    }
}
