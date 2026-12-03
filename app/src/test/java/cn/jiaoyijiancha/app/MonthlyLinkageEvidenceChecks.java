package cn.jiaoyijiancha.app;

import java.util.Arrays;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

final class MonthlyLinkageEvidenceChecks {
    private static void check(boolean value, String why) { if (!value) throw new AssertionError(why); }

    private static JSONObject pair(String id, double r, int n) throws Exception {
        return new JSONObject().put("id", id).put("r", r).put("n", n).put("stable", true);
    }

    private static JSONObject stock(String name, String sector) throws Exception {
        return new JSONObject().put("name", name).put("sector", sector);
    }

    private static JSONObject buy(String code, String date) throws Exception {
        return new JSONObject().put("code",code).put("date",date).put("time","09:55:00").put("side","买入")
                .put("price",10.1).put("quantity",100);
    }

    private static String quote(String id, String name, String last, String time) {
        String[] fields = new String[31];
        Arrays.fill(fields, "");
        fields[1]=name; fields[2]=id; fields[3]=last; fields[4]="10"; fields[30]=time;
        return "v_sh" + id + "=\"" + String.join("~",fields) + "\";";
    }

    public static void main(String[] args) throws Exception {
        JSONObject subject = stock("测试股","BK0001").put("own", pair("own",.12,59).put("stable",false)
                        .put("marketDownN",11).put("bothDownN",8))
                .put("positive",new JSONArray().put(pair("600002",.68,59)).put(pair("600004",.62,60)).put(pair("600009",.62,45)))
                .put("negative",new JSONArray().put(pair("600003",-.58,54)).put(pair("600001",-.7,59)));
        JSONObject sector = new JSONObject().put("name","甲行业").put("negative",new JSONArray().put(pair("BK0003",-.61,60)
                        .put("marketDownN",25).put("bothDownN",12)))
                .put("positive",new JSONArray().put(pair("BK0002",.53,60).put("marketDownN",25).put("bothDownN",0)));
        JSONObject series = new JSONObject().put("schema",1).put("month","2026-11").put("asOf","2026-10-30")
                .put("start","2026-07-28").put("membershipDate","2026-11-02").put("market","沪深300")
                .put("stocks",new JSONObject().put("600001",subject).put("600002",stock("同行甲","BK0001"))
                        .put("600003",stock("同行乙","BK0001")).put("600004",stock("同行丙","BK0001"))
                        .put("600005",stock("同行丁","BK0001").put("positive",new JSONArray().put(pair("600001",.83,60)
                                .put("marketDownN",20).put("bothDownN",12)))))
                .put("sectors",new JSONObject().put("BK0001",sector).put("BK0002",new JSONObject().put("name","乙行业"))
                        .put("BK0003",new JSONObject().put("name","丙行业")));
        String before = series.toString();
        JSONObject data = MonthlyLinkageEvidence.forStock(series,"600001","2026-11");
        check(data.getJSONArray("sectors").length() == 2 && data.getJSONArray("peers").length() == 3
                && !data.getJSONObject("own").getBoolean("stable"), "signed sector, peer and weak own relationships");
        String symbols = MonthlyLinkageEvidence.peerSymbols(data);
        check(symbols.equals(",sh600002,sh600004"), "negative stock pairs remain local and never enter the public quote batch");
        long now = TradeTiming.timestamp("2026-11-30T10:30:00+08:00");
        check(data.getJSONObject("own").getInt("marketDownN") == 11 && !data.getJSONObject("own").has("bothDownN")
                && data.getJSONArray("sectors").getJSONObject(0).getInt("bothDownN") == 0
                && data.getJSONArray("sectors").getJSONObject(1).getInt("bothDownN") == 12,
                "weak, zero, inverse and too-small downside denominators stay distinct");
        JSONArray fills = new JSONArray().put(buy("600002","2026-11-27")).put(buy("600005","2026-11-27"))
                .put(buy("600005","2026-11-30").put("side","卖出"));
        JSONObject history = new JSONObject().put("recentTrades",fills).put("source",HistoryLedger.BROKER);
        MonthlyLinkageEvidence.matchRecentBuy(series,data,history,now);
        JSONObject linked = data.getJSONObject("recentLinkedBuy");
        check(linked.getString("id").equals("600005") && linked.getString("date").equals("2026-11-27")
                && linked.getInt("bothDownN")==12 && !linked.has("quantity") && !MonthlyLinkageEvidence.peerSymbols(data).contains("600005"),
                "reverse-only pair can corroborate a buy fill without claiming current holdings or sending account-derived quote requests");
        for (JSONObject excluded : new JSONObject[]{new JSONObject().put("recentTrades",fills).put("source",HistoryLedger.NOTES),
                new JSONObject(history.toString()).put("hasReversals",true), new JSONObject(history.toString()).put("recentTrades",
                       new JSONArray().put(buy("600002","2026-11-30").put("time","10:30:01"))
                            .put(buy("600005","2026-11-20")).put(buy("600002","2026-11-27").put("buyAmountUnverified",true)))}) {
            JSONObject clean = MonthlyLinkageEvidence.forStock(series,"600001","2026-11");
            MonthlyLinkageEvidence.matchRecentBuy(series,clean,excluded,now);
            check(!clean.has("recentLinkedBuy"), "unverified, old, manual or future broker fills excluded");
        }
        String quoteText = quote("600002","同行甲","10.2","20261130102950") + quote("600004","同行丙","10.7","20261130102200")
                + quote("600003","同行乙","10.9","20261130102958");
        JSONObject ticket = new JSONObject().put("code","600001").put("name","测试股").put("asOf",PhoneMarket.iso(now)).put("changePct",-.5);
        JSONObject slight = MonthlyLinkageEvidence.forStock(series,"600001","2026-11");
        MonthlyLinkageEvidence.comparePeers(slight,quote("600002","ST甲","10.2","20261130102950"),ticket,now);
        check(!slight.getJSONArray("peers").getJSONObject(0).has("changePct"),"a changed security name must not inherit monthly eligibility");
        MonthlyLinkageEvidence.comparePeers(slight,quote("600002","同行甲","10.09","20261130102950"),ticket,now);
        check(!slight.has("observation") && slight.getJSONArray("peers").getJSONObject(0).has("changePct"),
                "sub-one-percent rise still visible in raw quote, not a lag observation");
        MonthlyLinkageEvidence.comparePeers(slight,quote("600002","同行甲","10.1","20261130102950"),ticket,now);
        check(slight.has("observation"), "inclusive one-percent display threshold");
        MonthlyLinkageEvidence.comparePeers(data,quoteText,ticket,now);
        check(data.getString("observation").contains("同行甲") && !data.getString("observation").contains("同行乙")
                && !data.getJSONArray("peers").getJSONObject(1).has("changePct")
                && !data.getJSONArray("peers").getJSONObject(2).has("changePct"), "fresh positive peer lag, no stale or inverse inference");
        JSONObject local = new JSONObject().put("boardCode","BK0001").put("name","甲行业").put("asOf",PhoneMarket.iso(now))
                .put("quoteTimeMs",now).put("boardChangePct",.5);
        JSONObject second = new JSONObject().put("f12","BK0002").put("f13",90).put("f14","乙行业")
                .put("f2",101).put("f18",100).put("f3",1).put("f124",now/1000);
        JSONObject batch = new JSONObject().put("rc",0).put("data",new JSONObject().put("diff",new JSONArray().put(second)));
        JSONObject legacy = new JSONObject().put("partners",new JSONArray().put(new JSONObject().put("code","BK0003")
                .put("name","丙行业").put("quoteAsOf",PhoneMarket.iso(now-1000)).put("changePct",1.3)));
        MonthlyLinkageEvidence.compareSectors(data,local,batch,legacy,now);
        check(data.getDouble("sectorChangePct")==.5 && data.getJSONArray("sectors").getJSONObject(0).getDouble("changePct")==1
                && data.getJSONArray("sectors").getJSONObject(1).getDouble("changePct")==1.3,
                "signed monthly and raw synchronized index direction remain independent; matching fallback works");
        JSONObject filtered = ModelEvidence.monthlyLinkage(data);
        for (String side : Arrays.asList("买入","卖出")) {
            JSONObject order = new JSONObject().put("code","600001").put("side",side);
            JSONObject payload = ModelEvidence.compact(new JSONObject().put("monthlyLinkage",data).put("order",order)).getJSONObject("monthlyLinkage");
            check(!payload.toString().contains("同行乙") && payload.toString().contains("丙行业") &&
                    payload.has("recentLinkedBuy") == "买入".equals(side), "both order paths exclude negative stock pairs, exits exclude buy concentration");
        }
        check(filtered.getJSONArray("peers").length()==1 && filtered.getString("asOf").equals("2026-10-30")
                && filtered.getJSONObject("recentLinkedBuy").getInt("bothDownN")==12
                && filtered.getJSONArray("sectors").getJSONObject(1).getInt("marketDownN")==25
                && filtered.getJSONArray("peers").getJSONObject(0).getDouble("r") > 0
                && filtered.getJSONArray("sectors").getJSONObject(1).getDouble("r") < 0 && before.equals(series.toString()),
                "negative sector retained as context, negative peers stay off the model, shared cache unchanged");
        JSONObject stale = MonthlyLinkageEvidence.forStock(series,"600001","2026-12");
        check(stale.getString("state").equals("stale") && !ModelEvidence.monthlyLinkage(stale).has("sectors")
                && MonthlyLinkageEvidence.peerSymbols(stale).isEmpty(), "expired pairs cannot affect current review");
        MonthlyLinkageEvidence.checkVintage(data,TradeTiming.timestamp("2026-12-01T00:00:01+08:00"));
        check("stale".equals(data.getString("state")) && !ModelEvidence.monthlyLinkage(data).has("recentLinkedBuy")
                && data.getString("month").equals("2026-11"), "cross-month review archives its original vintage");
        check(MonthlyLinkageEvidence.forStock(series,"999999","2026-11").getString("state").equals("unavailable")
                && MonthlyLinkageEvidence.forStock(null,"600001","2026-11").has("reason"), "no stale inference for missing symbol or cache");
        check(MonthlyLinkageEvidence.forStock(series.put("asOf","2026-11-20"),"600001","2026-11").getString("state").equals("unavailable")
                && MonthlyLinkageEvidence.forStock(series.put("asOf","2026-10-30").put("membershipDate","2099-01-01"),"600001","2026-11")
                        .getString("state").equals("unavailable"), "wrong return vintage and future membership rejected");
        System.out.println("Monthly linkage lookup, quote alignment and model scope checks passed.");
        if (args.length >= 2) {
            JSONObject asset = new JSONObject(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8));
            for (int i = 1; i < args.length; i++) {
                JSONObject selected = MonthlyLinkageEvidence.forStock(asset,args[i],asset.getString("month"));
                check(selected.getString("state").equals("ready"), "requested public snapshot example is covered");
                System.out.println(selected.getString("stockName") + " " + ModelEvidence.monthlyLinkage(selected));
            }
        }
    }
}
