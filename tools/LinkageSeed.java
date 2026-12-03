package cn.jiaoyijiancha.app;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import org.json.JSONArray;
import org.json.JSONObject;

/** Desktop seed builder. Uses the same quote validation and estimator as the Android refresh. */
public final class LinkageSeed {
    public static void main(String[] args) throws Exception {
        JSONObject input = new JSONObject(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8));
        String cutoff = input.getString("cutoff");
        JSONObject market = MonthlyLinkageMath.parseSohuRow(input.getJSONObject("index"), "zs_000300", cutoff);
        input.remove("index");
        input.put("market", market);
        MonthlyLinkageDownload.checkMonthEnd(input, MonthlyLinkageDownload::get);
        JSONArray members = input.getJSONArray("members");
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.getJSONObject(i);
            String symbol = "cn_" + member.getString("code");
            member.put("returns", MonthlyLinkageMath.parseSohuRow(member.optJSONObject("quote"), symbol, cutoff));
            member.remove("quote");
        }
        JSONObject out = MonthlyLinkageMath.compute(input), coverage = out.getJSONObject("coverage");
        out.put("observedAtMs",input.optLong("observedAtMs",System.currentTimeMillis()));
        if (coverage.getInt("stocks") < members.length()*0.85 || coverage.getInt("lastDayStocks") < members.length()*0.85
                || members.length() < 3000 || coverage.getInt("sectors") < 100)
            throw new IllegalStateException("有效样本覆盖不足 " + coverage);
        Files.write(Paths.get(args[1]), out.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println(out.getString("start") + " 至 " + out.getString("asOf") + " " + coverage);
    }
}
