package cn.jiaoyijiancha.app;

import android.content.Context;
import org.json.JSONException;
import org.json.JSONObject;

/** Public context for an order. Keep these larger histories local to the phone. */
final class OrderMarketMetrics {
    private OrderMarketMetrics() {}

    static JSONObject evaluate(Context context, String code, JSONObject monthly, ReviewEnvironment env, JSONObject quote, long now)
            throws JSONException {
        String board = code.equals(env.sector.optString("forStockCode")) ? env.sector.optString("boardCode") : "";
        JSONObject capture = capture(monthly,code,board,now);
        String anchorBoard = board.matches("BK[0-9]{4,6}") ? board : "";
        JSONObject anchor = anchorBoard.isEmpty() ? new JSONObject().put("available",false).put("reason","当前行业归属待核实")
                : AnchoredVwap.read(context,anchorBoard,code,quote,env.priceFeed,now);
        return new JSONObject().put("code",code).put("capture",capture).put("anchor",anchor);
    }

    static JSONObject capture(JSONObject monthly, String code, String board, long now) throws JSONException {
        JSONObject out = new JSONObject();
        if (monthly==null || monthly.optInt("metricVersion")<3) return out.put("reason","月度捕获率尚未更新");
        String today=PhoneMarket.iso(now).substring(0,10), end=monthly.optString("asOf"), roster=monthly.optString("membershipDate");
        long observed=monthly.optLong("observedAtMs");
        if (observed<=0 || observed>now || end.isEmpty() || roster.isEmpty() || end.compareTo(roster)>=0 || roster.compareTo(today)>0
                || PhoneMarket.iso(observed).substring(0,10).compareTo(roster)<0)
            return out.put("reason","月度名册或行情日期待核实");
        out.put("asOf",end).put("start",monthly.optString("start")).put("membershipDate",roster)
                .put("observedAt",PhoneMarket.iso(observed));
        JSONObject stocks=monthly.optJSONObject("stocks"), sectors=monthly.optJSONObject("sectors");
        JSONObject stock=stocks==null ? null : stocks.optJSONObject(code);
        String monthlyBoard=stock==null ? "" : stock.optString("sector");
        if (!board.isEmpty() && !monthlyBoard.isEmpty() && !board.equals(monthlyBoard))
            return out.put("reason","当前与月度行业归属不一致");
        JSONObject sector=sectors==null ? null : sectors.optJSONObject(monthlyBoard.isEmpty() ? board : monthlyBoard);
        if (sector==null) return out.put("reason","月度名册未覆盖当前标的或行业");
        return out.put("sectorName",sector.optString("name")).put("sector",sector.optJSONObject("capture"))
                .put("stock",stock==null ? null : stock.optJSONObject("capture"));
    }
}
