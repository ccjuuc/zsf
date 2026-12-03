package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.Set;

/** Only the frozen observations needed to compare the rule and model picks leave the device. */
final class PickModelReview {
    private static final String[] FACTS = {"code","name","sectorName","rank","track","close","dayPct",
            "fiveDayPct","sectorDayPct","sectorFiveDayPct","sectorBreadthPct","turnoverPct","amountYi",
            "aiScore","pattern","bias5Pct","riskPct","payoffRatio","quantSummary"};

    static JSONObject body(JSONObject screen,String model) throws JSONException {
        JSONArray pool = screen.getJSONArray("candidates"), rows = new JSONArray(), choices = new JSONArray().put("WAIT");
        if (pool.length()==0 || pool.length()>6) throw new JSONException("无可复核的观察名单");
        Set<String> seen = new HashSet<>();
        for (int i=0;i<pool.length();i++) {
            JSONObject stock = pool.getJSONObject(i), row = new JSONObject();
            String code = stock.getString("code");
            if (!code.matches("[0-9]{6}") || !seen.add(code)) throw new JSONException("观察名单代码异常");
            for (String fact : FACTS) if (!stock.isNull(fact)) row.put(fact,stock.get(fact));
            rows.put(row);
            choices.put(code);
        }
        JSONObject props = new JSONObject().put("code",new JSONObject().put("type","string").put("enum",choices))
                .put("reason",new JSONObject().put("type","string"));
        JSONObject schema = new JSONObject().put("type","object").put("additionalProperties",false)
                .put("required",new JSONArray().put("code").put("reason")).put("properties",props);
        JSONObject format = new JSONObject().put("type","json_schema").put("name","watchlist_review").put("strict",true).put("schema",schema);
        boolean advanced = PhoneAdvice.ADVANCED_MODEL.equals(model);
        JSONObject input=new JSONObject().put("asOf",screen.getString("asOf")).put("candidates",rows);
        JSONObject benchmark=screen.optJSONObject("benchmark");
        if (benchmark!=null) input.put("benchmark",new JSONObject().put("name","国证A指")
                .put("dayPct",benchmark.getDouble("dayPct")).put("fiveDayPct",benchmark.getDouble("fiveDayPct")));
        return new JSONObject().put("model",model).put("store",false)
                .put("instructions","你在收盘后为下一交易日选择一只优先观察的A股或WAIT。根据当时数据综合比较所属行业上涨广度、个股相对强度、量价结构（均线多头/缩量回踩/倍量突破/MACD·KDJ·RSI共振）、5日乖离率（警惕乖离过大追高）与盈亏比止损空间，证据不足或普遍追高可观望。选择不代表委托。仅返回代码和不超过60字的简体中文理由。不得预测收益或添加未给出的行情和事件。")
                .put("input",input.toString())
                .put("reasoning",new JSONObject().put("effort",advanced ? "low" : "none"))
                .put("text",new JSONObject().put("format",format)).put("max_output_tokens",advanced ? 1200 : 280);
    }

    static JSONObject choice(JSONObject response, JSONObject screen) throws JSONException {
        JSONObject result = PhoneAdvice.outputObject(response);
        Object code = result.opt("code"), reason = result.opt("reason");
        if (!(code instanceof String) || !(reason instanceof String) || result.length()!=2) throw new JSONException("无效回复");
        String explanation = ((String)reason).trim();
        if (explanation.isEmpty() || explanation.length()>120) throw new JSONException("无效理由");
        boolean valid = "WAIT".equals(code);
        JSONArray rows = screen.getJSONArray("candidates");
        for (int i=0;i<rows.length();i++) if (code.equals(rows.getJSONObject(i).optString("code"))) valid = true;
        if (!valid) throw new JSONException("回复超出观察名单");
        return new JSONObject().put("code",code).put("reason",explanation);
    }
}
