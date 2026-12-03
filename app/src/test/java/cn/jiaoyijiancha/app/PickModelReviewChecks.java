package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class PickModelReviewChecks {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static JSONObject reply(String code) throws Exception {
        JSONObject text=new JSONObject().put("code",code).put("reason","板块和个股均强于各自基准");
        return new JSONObject().put("status","completed").put("output",new JSONArray().put(new JSONObject()
                .put("type","message").put("content",new JSONArray().put(new JSONObject().put("type","output_text").put("text",text.toString())))));
    }
    public static void main(String[] args) throws Exception {
        JSONObject candidate=new JSONObject().put("code","600001").put("name","例股").put("privateField","账户摘要示例");
        JSONObject screen=new JSONObject().put("asOf","2026-11-30T15:00:00+08:00").put("candidates",new JSONArray().put(candidate))
                .put("discovery","大表占位").put("account","账户摘要示例");
        JSONObject body=PickModelReview.body(screen,PhoneAdvice.STANDARD_MODEL);
        check(!body.toString().contains("账户摘要示例") && !body.toString().contains("大表占位") && !body.getBoolean("store"));
        JSONArray codes=body.getJSONObject("text").getJSONObject("format").getJSONObject("schema").getJSONObject("properties")
                .getJSONObject("code").getJSONArray("enum");
        check(codes.length()==2 && "WAIT".equals(codes.getString(0)) && "600001".equals(codes.getString(1)));
        check(PickModelReview.choice(reply("WAIT"),screen).getString("code").equals("WAIT"));
        check(PickModelReview.choice(reply("600001"),screen).getString("code").equals("600001"));
        try { PickModelReview.choice(reply("600002"),screen); throw new AssertionError(); } catch (JSONException expected) {}
        try { PickModelReview.choice(reply("WAIT").put("status","incomplete"),screen); throw new AssertionError(); } catch (JSONException expected) {}
        screen.getJSONArray("candidates").put(candidate);
        try { PickModelReview.body(screen,PhoneAdvice.ADVANCED_MODEL); throw new AssertionError(); } catch (JSONException expected) {}
    }
}
