package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;

/** Cross-sectional research using one completed close. Research ranks never authorize an order. */
final class StockDiscovery {
    static final int ENTRY_VERSION = 3;
    private static final int PROFILE_LIMIT = 15, SECTOR_LIMIT = 5;

    private static final class Row {
        final JSONObject quote;
        final CloseScreen.Group group;
        final double amount, day, five, turnover, pb, median;
        int rps5 = -1;
        Row(JSONObject quote, CloseScreen.Group group, double median) {
            this.quote = quote;
            this.group = group;
            this.median = median;
            amount = quote.optDouble("amount") / 1e8;
            day = quote.optDouble("day");
            five = quote.optDouble("five");
            turnover = quote.optDouble("turnover");
            pb = quote.optDouble("pb");
        }
        JSONObject view(String reason) throws JSONException {
            JSONObject row = new JSONObject().put("code",quote.getString("code")).put("name",quote.getString("name"))
                    .put("sectorCode",group.code).put("sectorName",group.name).put("reason",reason)
                    .put("dayPct",round(day)).put("fiveDayPct",round(five)).put("amountYi",round(amount))
                    .put("turnoverPct",round(turnover)).put("close",quote.getDouble("close"));
            if (rps5 >= 0) row.put("rps5", rps5);
            if (pb > 0 && pb < 10000) row.put("pb",round(pb));
            if (quote.has("pe")) row.put("pe",quote.getDouble("pe"));
            return row;
        }
    }

    private static double round(double n) { return Math.round(n * 100.0) / 100.0; }
    private static String fmt(String format,Object... args) { return String.format(Locale.ROOT,format,args); }
    private static final Comparator<Row> AMOUNT = (a,b) -> {
        int order = Double.compare(b.amount,a.amount);
        return order != 0 ? order : a.quote.optString("code").compareTo(b.quote.optString("code"));
    };
    private static boolean regular(JSONObject q) {
        String name = q.optString("name").trim().toUpperCase(Locale.ROOT);
        return !name.isEmpty() && !name.matches("^(S?\\*?ST|N|C|退市).*") && !name.endsWith("退");
    }
    private static double median(List<Double> values) {
        if (values.size() < 4) return Double.NaN;
        Collections.sort(values);
        int half = values.size() / 2;
        return values.size() % 2 == 1 ? values.get(half) : (values.get(half - 1) + values.get(half)) / 2;
    }
    private interface Reason { String forRow(Row row); }
    private static JSONObject profile(String id, String label, String description, List<Row> matches,
                                      Comparator<Row> sort, Reason reason) throws JSONException {
        Collections.sort(matches,sort);
        JSONArray rows = new JSONArray();
        for (int i=0;i<Math.min(PROFILE_LIMIT,matches.size());i++) rows.put(matches.get(i).view(reason.forRow(matches.get(i))));
        return new JSONObject().put("id",id).put("label",label).put("description",description)
                .put("matched",matches.size()).put("rows",rows);
    }
    static JSONObject build(Map<String,CloseScreen.Group> groups,JSONObject benchmark,String date,
                            Map<String,JSONObject> priceSample) throws JSONException {
        List<Row> allRegular = new ArrayList<>();
        List<Row> strength = new ArrayList<>(), pullback = new ArrayList<>(), value = new ArrayList<>(), liquid = new ArrayList<>();
        List<JSONObject> sectors = new ArrayList<>();
        Map<CloseScreen.Group, List<Row>> sectorPeers = new java.util.LinkedHashMap<>();
        int count = 0;
        for (CloseScreen.Group g : groups.values()) {
            if (g.quotes.size()<3 || g.quotes.size()*4<g.size*3) continue;
            List<Double> multiples = new ArrayList<>();
            for (JSONObject q:g.quotes) {
                double pb=q.optDouble("pb");
                if (regular(q) && pb>0 && pb<10000) multiples.add(pb);
            }
            double mid = median(multiples);
            List<Row> peers = new ArrayList<>();
            for (JSONObject q:g.quotes) {
                if (!regular(q)) continue;
                Row row = new Row(q,g,mid);
                peers.add(row);
                allRegular.add(row);
                if (row.amount >= 0.5 && row.turnover > 0 && row.day > g.day && row.five > g.five
                        && g.day > benchmark.getDouble("day") && g.five > benchmark.getDouble("five")) strength.add(row);
                if (g.breadth >= 50 && g.day > 0 && row.day >= 1.0 && row.day <= 6.5
                        && row.five >= -6.0 && row.five <= 8.5 && row.amount >= 0.8
                        && row.turnover >= 1.0 && row.turnover <= 18.0) pullback.add(row);
                if (row.amount >= 0.5 && row.pb > 0 && row.pb <= mid*0.8) value.add(row);
                if (row.amount >= 3 && row.turnover >= 1 && row.turnover <= 15) liquid.add(row);
            }
            if (peers.isEmpty()) continue;
            count += peers.size();
            sectorPeers.put(g, peers);
        }
        // Compute O'Neil cross-sectional RPS5 percentile (0..99) across the verified universe
        if (allRegular.size() >= 4) {
            List<Row> byFive = new ArrayList<>(allRegular);
            Collections.sort(byFive, (a, b) -> Double.compare(a.five, b.five));
            int total = byFive.size();
            for (int i = 0; i < total; i++) {
                byFive.get(i).rps5 = Math.min(99, (int) Math.round(i * 99.0 / (total - 1)));
            }
        }
        for (Map.Entry<CloseScreen.Group, List<Row>> e : sectorPeers.entrySet()) {
            CloseScreen.Group g = e.getKey();
            List<Row> peers = e.getValue();
            Collections.sort(peers,AMOUNT);
            JSONArray top = new JSONArray();
            for (int i=0;i<Math.min(SECTOR_LIMIT,peers.size());i++) {
                Row row = peers.get(i);
                top.put(row.view(fmt("行业成交额第 %d，当日相对行业 %+.2f 个百分点。",i+1,row.day-g.day)));
            }
            sectors.add(new JSONObject().put("sectorCode",g.code).put("sectorName",g.name)
                    .put("dayPct",round(g.day)).put("breadthPct",round(g.breadth)).put("quoteCount",g.quotes.size())
                    .put("count",peers.size()).put("rows",top));
        }
        Collections.sort(sectors,(a,b) -> {
            int order = Double.compare(b.optDouble("dayPct"),a.optDouble("dayPct"));
            return order != 0 ? order : a.optString("sectorCode").compareTo(b.optString("sectorCode"));
        });
        JSONArray profiles = new JSONArray();
        profiles.put(profile("pullback","回踩蓄势起涨","借鉴通达信/同花顺均线回踩与防追高思路：行业上涨占比≥50%且收红，个股当日温和上涨1%至6.5%、近5日涨跌控制在-6%至+8.5%，成交额≥0.8亿元、换手1%至18%。",
                pullback,(a,b) -> {
                    int order = Double.compare(Math.abs(a.five - 2.0), Math.abs(b.five - 2.0));
                    return order != 0 ? order : AMOUNT.compare(a,b);
                },
                r -> fmt("行业 %.0f%% 成份上涨，当日 %+.2f%%、近5日 %+.2f%%（低位蓄势防追高）。",r.group.breadth,r.day,r.five)));
        profiles.put(profile("relative","双强涨幅观察","行业当日及近5日均跑赢国证A指，个股两期均跑赢行业。按5日超额排序，显示已发生的涨幅。",
                strength,(a,b) -> {
                    int order=Double.compare(b.five-b.group.five,a.five-a.group.five);
                    return order!=0 ? order : AMOUNT.compare(a,b);
                },
                r -> fmt("比行业当日强 %.2f、近5日强 %.2f 个百分点。",r.day-r.group.day,r.five-r.group.five)));
        // Sample both low-extension pullback setups and liquid strong-sector leaders for K-line formula & payoff verification.
        Map<String,Integer> pullbackPerInd = new HashMap<>();
        int pickedPullback = 0;
        List<Row> sortedPullback = new ArrayList<>(pullback);
        Collections.sort(sortedPullback, AMOUNT);
        for (Row row : sortedPullback) {
            int used = pullbackPerInd.containsKey(row.group.code) ? pullbackPerInd.get(row.group.code) : 0;
            if (used >= 2) continue;
            selectForPrice(priceSample, row);
            pullbackPerInd.put(row.group.code, used + 1);
            if (++pickedPullback == 25) break;
        }
        for (int i=0;i<Math.min(PROFILE_LIMIT,strength.size());i++) selectForPrice(priceSample,strength.get(i));
        Collections.sort(strength,AMOUNT);
        Map<String,Integer> perIndustry = new HashMap<>();
        int picked = 0;
        for (Row row : strength) {
            int used = perIndustry.containsKey(row.group.code) ? perIndustry.get(row.group.code) : 0;
            if (used >= 2 || !eligible(row)) continue;
            selectForPrice(priceSample,row);
            perIndustry.put(row.group.code,used+1);
            if (++picked == 25) break;
        }
        profiles.put(profile("valuation","同行低市净率","同业至少4个有效正市净率样本，个股市净率比行业中位数低至少20%，成交额≥0.5亿元。按折价排序。",
                value,(a,b) -> {
                    int order=Double.compare(a.pb/a.median,b.pb/b.median);
                    return order!=0 ? order : AMOUNT.compare(a,b);
                },
                r -> fmt("市净率 %.2f 倍，行业中位 %.2f 倍，低 %.0f%%。",r.pb,r.median,100*(1-r.pb/r.median))));
        profiles.put(profile("liquidity","高成交额","当日成交额≥3亿元，换手率1%至15%。按成交额排序。",
                liquid,AMOUNT,r -> fmt("成交 %.2f 亿元，换手 %.2f%%。",r.amount,r.turnover)));
        return new JSONObject().put("date",date).put("profiles",profiles).put("sectors",new JSONArray(sectors))
                .put("scope",fmt("沪深 %d 个行业、%d 只研究标的。行业涨幅及上涨占比按全部有效报价等权计算，每行业至少3只且覆盖名册75%%。研究标的剔除风险警示、退市整理和新股标记。策略展示前%d只，行业展示成交额前%d只。",sectors.size(),count,PROFILE_LIMIT,SECTOR_LIMIT));
    }

    private static boolean eligible(Row r) {
        boolean pullbackSetup = r.group.breadth >= 50 && r.group.day > 0 && r.day >= 1.0 && r.day <= 6.5
                && r.five >= -6.0 && r.five <= 8.5 && r.amount >= 0.8 && r.turnover >= 1.0 && r.turnover <= 18.0;
        boolean leaderSetup = r.group.breadth >= 60 && r.group.day > 0 && r.day >= Math.min(r.group.day + 0.3, 4.5);
        return (pullbackSetup || leaderSetup) && CloseScreen.watchLiquidity(r.day,r.turnover,r.amount);
    }
    private static void selectForPrice(Map<String,JSONObject> sample,Row r) throws JSONException {
        JSONObject row = r.view(fmt("当日跑赢行业 %.2f 个百分点，行业 %.0f%% 成份上涨。",r.day-r.group.day,r.group.breadth))
                .put("previousClose",r.quote.getDouble("previousClose")).put("entryEligible",eligible(r));
        sample.put(row.getString("code"),row);
    }

    /** A capped, code-spaced panel avoids measuring only the stocks that already passed a momentum filter. */
    static Map<String,JSONObject> breakoutPanel(JSONObject discovery,Map<String,CloseScreen.Group> groups) throws JSONException {
        Map<String,JSONObject> panel = new java.util.LinkedHashMap<>();
        JSONArray sectors = discovery.getJSONArray("sectors");
        for (int i=0;i<Math.min(2,sectors.length());i++) {
            JSONObject sector = sectors.getJSONObject(i);
            CloseScreen.Group group = groups.get(sector.getString("sectorCode"));
            List<JSONObject> regulars = new ArrayList<>();
            for (JSONObject quote : group.quotes) if (regular(quote)) regulars.add(quote);
            Collections.sort(regulars, (a,b) -> a.optString("code").compareTo(b.optString("code")));
            int size = Math.min(8,regulars.size());
            for (int j=0;j<size;j++) {
                JSONObject q = regulars.get((2*j+1)*regulars.size()/(2*size));
                String code = q.getString("code");
                panel.put(code,new JSONObject().put("code",code).put("sectorCode",group.code)
                        .put("close",q.getDouble("close")).put("previousClose",q.getDouble("previousClose")));
            }
            sector.put("breakouts",new JSONObject().put("date",discovery.getString("date"))
                    .put("method","panel").put("asked",size).put("eligible",regulars.size()).put("verified",0).put("crossed",0).put("held",0));
        }
        return panel;
    }

    static void checkEntries(JSONObject discovery,Map<String,JSONObject> sample,Map<String,JSONObject> panel,Set<String> alreadyActive,
                             ExecutorService pool,long at,long deadline) throws Exception {
        boolean settled = breakoutWindow(discovery.getString("date"),System.currentTimeMillis());
        // Interleave a small industry panel with entry candidates within the same request/time budget.
        Map<String,JSONObject> union = new java.util.LinkedHashMap<>();
        java.util.Iterator<JSONObject> extra = settled ? panel.values().iterator() : Collections.<JSONObject>emptyList().iterator();
        for (JSONObject row : sample.values()) {
            if ((union.size()%3)==0 && extra.hasNext()) {
                JSONObject p = extra.next();
                String code = p.getString("code");
                union.put(code,sample.containsKey(code) ? sample.get(code) : p);
            }
            union.put(row.getString("code"),row);
        }
        while (extra.hasNext()) {
            JSONObject p = extra.next();
            if (!union.containsKey(p.getString("code"))) union.put(p.getString("code"),p);
        }
        List<JSONObject> rows = new ArrayList<>(union.values());
        List<Callable<JSONObject>> jobs = new ArrayList<>();
        for (JSONObject row : rows) jobs.add(() -> {
            String code = row.getString("code"), symbol = PhoneMarket.symbol(code);
            double close = row.getDouble("close"), previous = row.getDouble("previousClose");
            HistoricalQuoteCache.observe(symbol,close,previous,at,System.currentTimeMillis());
            JSONObject raw = SectorMembers.read(ScreenerPayoff.url(symbol, 65),deadline);
            JSONObject payoff = ScreenerPayoff.measure(raw,symbol,close,previous,at,at);
            boolean entry = sample.containsKey(code);
            if (!entry) return new JSONObject().put("breakout20",payoff.optString("breakout20"));
            String activity = "unknown";
            if (row.optBoolean("entryEligible") && payoff.optBoolean("qualified")) {
                activity = alreadyActive.contains(code) || CloseScreen.dailyActivity(row) ? "pass"
                        : ActivityScreen.measure(ActivityScreen.history(code,at,deadline),code,at).optString("state","unknown");
            }
            return priceVerdict(row,payoff,activity).put("breakout20",payoff.optString("breakout20"));
        });
        JSONObject[] results = MarketRadar.fetchTasks(pool,deadline,jobs);
        JSONObject byCode = new JSONObject();
        List<JSONObject> qualified = new ArrayList<>();
        int pending = 0;
        Map<String,JSONObject> breakoutGroups = new HashMap<>();
        JSONArray sectors = discovery.getJSONArray("sectors");
        for (int i=0;i<sectors.length();i++) {
            JSONObject s = sectors.getJSONObject(i);
            if (!s.has("breakouts")) s.put("breakouts",new JSONObject().put("date",discovery.getString("date"))
                    .put("method","candidates").put("asked",0).put("eligible",s.getInt("count"))
                    .put("verified",0).put("crossed",0).put("held",0));
            breakoutGroups.put(s.getString("sectorCode"),s.getJSONObject("breakouts"));
        }
        for (int i=0;i<rows.size();i++) {
            JSONObject row = rows.get(i), verdict = results[i];
            String code = row.getString("code");
            if (panel.containsKey(code)) {
                JSONObject agg = breakoutGroups.get(panel.get(code).getString("sectorCode"));
                if (settled) countBreakout(agg,verdict.optString("breakout20"));
            } else {
                JSONObject agg = breakoutGroups.get(row.optString("sectorCode"));
                if (agg != null && "candidates".equals(agg.optString("method"))) {
                    agg.put("asked",agg.getInt("asked")+1);
                    if (settled) countBreakout(agg,verdict.optString("breakout20"));
                }
            }
            verdict.remove("breakout20");
            if (!sample.containsKey(code)) continue;
            if (!verdict.has("state")) verdict = new JSONObject().put("state","unknown").put("note","收盘日线待核");
            String state = verdict.getString("state");
            byCode.put(row.getString("code"),verdict);
            if ("unknown".equals(state)) pending++;
            if ("pass".equals(state)) {
                if (verdict.has("aiScore")) row.put("aiScore", verdict.getInt("aiScore"));
                if (verdict.has("pattern")) row.put("pattern", verdict.getString("pattern"));
                if (verdict.has("quantSummary")) row.put("quantSummary", verdict.getString("quantSummary"));
                if (verdict.has("bias5Pct")) row.put("bias5Pct", verdict.getDouble("bias5Pct"));
                if (verdict.has("bias20Pct")) row.put("bias20Pct", verdict.getDouble("bias20Pct"));
                if (verdict.has("riskPct")) row.put("riskPct", round(verdict.getDouble("riskPct")));
                if (verdict.has("ratio")) row.put("payoffRatio", round(verdict.getDouble("ratio")));
                qualified.add(row);
            }
        }
        // Prioritize verified TongDaXin/TongHuaShun pattern matches & AI score, then tighter stop-loss distance.
        Collections.sort(qualified,(a,b) -> {
            JSONObject x = byCode.optJSONObject(a.optString("code")), y = byCode.optJSONObject(b.optString("code"));
            int pm = Boolean.compare(y != null && y.optBoolean("patternMatched"), x != null && x.optBoolean("patternMatched"));
            if (pm != 0) return pm;
            int sc = Integer.compare(y == null ? 0 : y.optInt("aiScore"), x == null ? 0 : x.optInt("aiScore"));
            if (sc != 0) return sc;
            int risk = Double.compare(x.optDouble("riskPct"),y.optDouble("riskPct"));
            return risk != 0 ? risk : a.optString("code").compareTo(b.optString("code"));
        });
        JSONArray display = new JSONArray();
        for (JSONObject row : qualified) display.put(row);
        int missingPanel = 0;
        for (JSONObject agg : breakoutGroups.values()) {
            if ("panel".equals(agg.optString("method"))) missingPanel += agg.getInt("asked")-agg.getInt("verified");
        }
        discovery.put("entryScreen",new JSONObject().put("date",discovery.getString("date")).put("byCode",byCode)
                .put("version", ENTRY_VERSION).put("displayLimit",PROFILE_LIMIT)
                .put("breakoutSettled",settled).put("breakoutMissing",missingPanel)
                .put("sample",sample.size()).put("pending",pending).put("matched",qualified.size())
                .put("checkedAt",System.currentTimeMillis()).put("rows",display));
    }

    static boolean breakoutWindow(String date,long now) {
        return date.compareTo(PhoneMarket.lastCompletedDay(now-1_800_000L))<=0;
    }

    static void countBreakout(JSONObject totals,String state) throws JSONException {
        if (!"none".equals(state) && !"failed".equals(state) && !"held".equals(state)) return;
        totals.put("verified",totals.getInt("verified")+1);
        if (!"none".equals(state)) totals.put("crossed",totals.getInt("crossed")+1);
        if ("held".equals(state)) totals.put("held",totals.getInt("held")+1);
    }

    static JSONObject priceVerdict(JSONObject row,JSONObject p,String activity) throws JSONException {
        JSONObject out = new JSONObject();
        String state = "unknown", note = "收盘日线待核";
        if (p.has("stop") && p.has("target")) {
            double close = row.getDouble("close");
            out.put("stop",p.getDouble("stop")).put("target",p.getDouble("target"))
                    .put("targetSource",p.optString("targetSource","20日高点"));
            if (p.has("ratio")) out.put("ratio",p.getDouble("ratio"));
            double riskPct = Double.NaN;
            if (close > p.getDouble("stop")) {
                riskPct = (close-p.getDouble("stop"))*100/close;
                out.put("riskPct",riskPct);
            }
            JSONObject quant = p.optJSONObject("quant");
            if (quant != null) {
                out.put("aiScore", quant.optInt("score"))
                        .put("pattern", quant.optString("primaryPattern"))
                        .put("patternMatched", quant.optBoolean("patternMatched"))
                        .put("bias5Pct", quant.optDouble("bias5Pct"))
                        .put("profitChipPct", quant.optDouble("profitChipPct"))
                        .put("chipConc90Pct", quant.optDouble("chipConc90Pct"))
                        .put("pocketPivot", quant.optBoolean("pocketPivot"))
                        .put("vcpSqueeze", quant.optBoolean("vcpSqueeze"))
                        .put("quantSummary", quant.optString("summary"));
                if (quant.has("signals")) out.put("signals", quant.getJSONArray("signals"));
                if (quant.has("bias20Pct")) out.put("bias20Pct", quant.getDouble("bias20Pct"));
            }
            state = "watch";
            String tgtLabel = p.optString("targetSource","20日高点");
            if (!p.optBoolean("available")) note = close >= p.getDouble("target") ? "收盘已到" + tgtLabel : "收盘已触及5日低点";
            else if (!p.optBoolean("qualified")) note = "盈亏比低于2∶1";
            else if (!Double.isNaN(riskPct) && riskPct > 12.0) note = "距5日低点逾12%，止损过宽宜等回踩";
            else if (quant != null && quant.optDouble("bias5Pct") > 7.5) note = "5日乖离率逾7.5%，短线偏热防追高";
            else if (!row.optBoolean("entryEligible")) note = "量价或板块条件未通过";
            else if ("block".equals(activity)) note = "历史活跃度未通过";
            else if (!"pass".equals(activity)) { state = "unknown"; note = "历史活跃度待核"; }
            else {
                state = "pass";
                note = quant != null && quant.optBoolean("patternMatched")
                        ? "收盘达标 · " + quant.optString("primaryPattern")
                        : "收盘达标，盘中待确认";
            }
        } else if (p.optBoolean("feedConfirmed")) {
            state = "watch";
            note = "近20日连续日线不足（次新或停牌）";
        }
        return out.put("state",state).put("note",note);
    }
}
