package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Purpose-limited model input. The source object remains available for the local report and sizing validation. */
final class ModelEvidence {
    private static final String[] LAYERS = {"market", "sector", "stock"};
    private static final String QUOTE = "code name last previousClose changePct open high low openGapPct dayRangePosPct turnoverPct asOf freshness usableForCurrentMarket";
    private static final String TRADE = "date time code side quantity price";
    private ModelEvidence() {}

    private static String clip(String value, int max) {
        String s = value.trim();
        if (s.length() <= max) return s;
        int cut = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;
        return s.substring(0, cut) + "…";
    }

    private static JSONObject fields(JSONObject obj, String keys, int cap) throws JSONException {
        JSONObject out = new JSONObject();
        if (obj != null) for (String k : keys.split(" ")) {
            Object value = obj.opt(k);
            if (value instanceof String) {
                if (!((String) value).trim().isEmpty()) out.put(k, clip((String) value, cap));
            } else if (value == JSONObject.NULL || value instanceof Number || value instanceof Boolean) {
                out.put(k, value);
            }
        }
        return out;
    }

    private static void add(JSONObject parent, String key, JSONObject value) throws JSONException {
        if (value.length() > 0) parent.put(key, value);
    }

    private static void omitShared(JSONObject child, String key, JSONObject parent, String parentKey) {
        if (parent != null && child.has(key) && child.opt(key).equals(parent.opt(parentKey)))
            child.remove(key);
    }

    private static void rows(JSONObject dest, JSONObject src, String key, String keys, int count, int cap)
            throws JSONException {
        JSONArray list = src.optJSONArray(key), out = new JSONArray();
        for (int i = 0; list != null && i < list.length() && out.length() < count; i++) {
            JSONObject row = fields(list.optJSONObject(i), keys, cap);
            if (row.length() > 0) out.put(row);
        }
        if (out.length() > 0) dest.put(key, out);
    }

    private static void strings(JSONObject dest, JSONObject src, String key, int count, int cap)
            throws JSONException {
        JSONArray list = src.optJSONArray(key), out = new JSONArray();
        for (int i = 0; list != null && i < list.length() && out.length() < count; i++) {
            Object item = list.opt(i);
            if (item instanceof String && !((String)item).trim().isEmpty()) out.put(clip((String)item, cap));
        }
        if (list != null) dest.put(key, out);
    }

    static JSONObject marketRadar(JSONObject radar, String orderCode, boolean paired) throws JSONException {
        JSONObject scan = fields(radar, "state asOf market live alertable expired validUntilMs", 320);
        if (!"rebound".equals(radar.optString("state"))) return scan;
        JSONArray groups = radar.optJSONArray("sectors"), stocks = ReboundCandidates.picks(radar, orderCode, true);
        JSONArray selected = new JSONArray(), leaders = new JSONArray();
        for (int i = 0; i < stocks.length(); i++) {
            JSONObject stock = stocks.getJSONObject(i);
            JSONObject item = fields(stock, "code name sectorCode leaderQualified volumeRatio validUntilMs", 40);
            JSONObject leadership=stock.optJSONObject("leaderEvidence");
            String turnoverFields=paired ? "turnoverState turnoverSampleSize turnoverPct turnoverBelow turnoverTied turnoverPercentile" : "turnoverState turnoverPct turnoverPercentile";
            item.put("leaderEvidence", fields(leadership, "dayRank fiveDayRank amountRank sampleSize received " + turnoverFields, 32));
            item.put("recovery",recovery(stock.optJSONObject("recovery"),paired));
            add(item, "priorAmount", priorAmount(stock.optJSONObject("activityScreen"), paired));
            add(item, "payoff", fields(stock.optJSONObject("payoff"), "ratio", 32));
            leaders.put(item);
        }
        for (int i = 0; groups != null && i < groups.length() && selected.length() < 2; i++) {
            JSONObject group = groups.optJSONObject(i);
            if (!ReboundCandidates.sector(radar, group)) continue;
            JSONObject item = fields(group, "code name earlyStabilized stabilizationFrame stabilizedAtMs marketConfirmedAtMs formationFrame formationFrom priorThrough formationSectorPct formationBenchmarkPct leadMinutes validUntilMs", 40);
            item.put("recovery",recovery(group.optJSONObject("recovery"),paired));
            JSONObject share = group.optJSONObject("observedAmountShare");
            if (share != null) {
                JSONObject observed = fields(share, "sharePct rank verifiedIndustries rosterIndustries asOfMinuteMs"
                        + (paired ? " amountYuan totalAmountYuan" : ""), 32);
                if (!paired && share.has("sharePct")) observed.put("sharePct", rounded(share.getDouble("sharePct")));
                add(item, "observedAmountShare", observed);
            }
            JSONObject participation = group.getJSONObject("participation");
            if (paired) {
                JSONObject counts = new JSONObject(participation.toString());
                counts.remove("summary");
                item.put("participation", counts);
            } else add(item, "participation", fields(participation,"summary",160));
            selected.put(item);
        }
        scan.put("reboundRuleVersion", radar.opt("reboundRuleVersion")).put("marketConfirmedAtMs", radar.opt("marketConfirmedAtMs"));
        if (selected.length() > 0) scan.put("sectors", selected);
        if (leaders.length() > 0) scan.put("stocks", leaders);
        return scan;
    }

    private static JSONObject recovery(JSONObject pair, boolean paired) throws JSONException {
        if (pair == null || !pair.optBoolean("available")) return fields(pair,paired ?
                "available reason subjectCode referenceCode marketCode peakDate troughDate priorThrough asOfMs referenceAsOfMs subjectPeak subjectAtMarketLow formationChangePct"
                : "available reason",120);
        JSONObject out = fields(pair, paired ? "available marketCode subjectCode referenceCode peakDate troughDate priorThrough asOfMs referenceAsOfMs recoveryGapPp reboundGapPp"
                : "available peakDate troughDate", 40);
        if (!paired) {
            out.put("reboundGapPp",rounded(pair.getDouble("reboundGapPp")));
            for (String k:new String[]{"subject","reference"}) {
                JSONObject values = pair.getJSONObject(k), row = new JSONObject();
                for (String metric:new String[]{"drawdownPct","recoveredPct","reboundPct"}) row.put(metric,rounded(values.getDouble(metric)));
                out.put(k,row);
            }
            return out;
        }
        String metrics = "peak atMarketLow current drawdownPct recoveredPct reboundPct";
        for (String k : new String[]{"subject","reference"}) out.put(k,fields(pair.optJSONObject(k),metrics,28));
        return out;
    }

    private static double rounded(double n) { return Math.round(n*100)/100.0; }

    private static JSONObject priorAmount(JSONObject activity, boolean paired) throws JSONException {
        return fields(activity == null ? null : activity.optJSONObject("priorAmount"), paired
                ? "code signalDate asOf recentFrom baselineFrom baselineThrough recentMeanYuan baselineMeanYuan ratio"
                : "asOf ratio", 32);
    }

    static JSONObject orderComparison(JSONObject source, boolean paired) throws JSONException {
        JSONObject out=fields(source,"code sectorCode sectorName benchmarkCode basis asOf turnoverPct turnoverAsOf volumeRatio volumeAsOf referenceSessions",50);
        for(String key:new String[]{"sectorRecovery","stockRecovery"})out.put(key,recovery(source.optJSONObject(key),paired));
        return out;
    }

    private static JSONObject history(JSONObject src, String code) throws JSONException {
        JSONObject out = fields(src, "source tradeCount buyCount sellCount coverageStart coverageEnd activeTradeDays "
                + "maxFillsInOneDay sameDayTwoSidedGroups timedSellThenBuyGroups fillsMissingTime "
                + "symbolTradeCount symbolBuyCount symbolSellCount countBasis", 100);
        rows(out, src, "recentSymbolTrades", TRADE, 4, 40);
        if (code.isEmpty() || !out.has("recentSymbolTrades")) {
            rows(out, src, "recentTrades", TRADE, 3, 40);
        } else {
            JSONArray all = src.optJSONArray("recentTrades"), others = new JSONArray();
            for (int i = 0; all != null && i < Math.min(20, all.length()) && others.length() < 3; i++) {
                JSONObject trade = all.optJSONObject(i);
                if (trade != null && !trade.optString("code").isEmpty() && !code.equals(trade.optString("code")))
                    others.put(fields(trade, TRADE, 40));
            }
            if (others.length() > 0) out.put("recentOtherTrades", others);
        }
        strings(out, src, "warnings", 6, 90);
        JSONObject totals = src.optJSONObject("realizedPerformance");
        if (totals != null) {
            JSONObject covered = fields(totals, "basis", 220);
            for (String scope : new String[]{"all", "symbol"}) {
                add(covered, scope, fields(totals.optJSONObject(scope),
                        "sellFills coveredFills uncoveredFills winningFills losingFills flatFills netYuan grossProfitYuan grossLossYuan", 60));
            }
            add(out, "realizedPerformance", covered);
        }
        return out;
    }

    private static JSONObject sector(JSONObject src) throws JSONException {
        JSONObject out = fields(src, "name asOf membershipAsOf membershipSource boardMembershipSource boardChangePct coverage status", 130);
        add(out, "breadth", fields(src.optJSONObject("breadth"), "up down flat", 20));
        add(out, "closedOrderFlow", fields(src.optJSONObject("closedOrderFlow"), "date netYuan netPct", 32));
        JSONObject peer = src.optJSONObject("peerHistory");
        if (peer == null) {
            rows(out, src, "peers", "name code", 4, 30);
        } else {
            JSONObject p = fields(peer, "available reason from to sessions requestedPeerCount excludedCount", 120);
            rows(p, peer, "rows", "name code returnPct annualizedVolatilityPct maxDrawdownPct", 5, 40);
            strings(p, peer, "steadierCodes", 4, 12);
            add(out, "peerHistory", p);
        }
        return out;
    }

    private static JSONObject linkage(JSONObject src, JSONObject sector) throws JSONException {
        JSONObject out = fields(src, "available reason boardName stockBoardSpreadPp quoteAsOf", 110);
        omitShared(out, "quoteAsOf", sector, "asOf");
        omitShared(out, "boardName", sector, "name");
        if (!src.optBoolean("available") && !out.has("reason") && src.has("summary"))
            out.put("reason", clip(src.optString("summary"), 120));
        rows(out, src, "partners", "name currentDirection changePct quoteAsOf correlation20 from to", 4, 60);
        return out;
    }

    static JSONObject monthlyLinkage(JSONObject src) throws JSONException {
        JSONObject out = fields(src, "state month asOf reason", 90);
        if (src == null || !"ready".equals(src.optString("state"))) return out;
        if (src.has("sectorChangePct")) out.put("sectorChangePct", src.opt("sectorChangePct")).put("sectorQuoteAsOf", src.opt("sectorQuoteAsOf"));
        for (String k : new String[]{"start", "market", "sectorName", "observation"})
            if (src.has(k)) out.put(k, clip(src.optString(k), 120));
        add(out, "own", fields(src.optJSONObject("own"), "r n stable marketDownN bothDownN", 20));
        add(out, "recentLinkedBuy", fields(src.optJSONObject("recentLinkedBuy"), "id name date r n marketDownN bothDownN", 42));
        for (String k : new String[]{"sectors", "peers"}) {
            JSONArray rows = src.optJSONArray(k), selected = new JSONArray();
            for (int sign : new int[]{1,-1}) {
                if (sign < 0 && k.equals("peers")) continue;
                JSONObject best = null;
                for (int i = 0; rows != null && i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null || !(row.optDouble("r") * sign > 0)) continue;
                    if (k.equals("peers") && row.optString("id").equals(src.optString("observationPeer"))) {
                        best = row;
                        break;
                    }
                    if (best == null || (!best.has("quoteAsOf") && row.has("quoteAsOf"))) best = row;
                }
                if (best != null) selected.put(fields(best, "id name r n marketDownN bothDownN changePct quoteAsOf", 50));
            }
            if (selected.length() > 0) out.put(k, selected);
        }
        return out;
    }

    private static JSONObject backdrop(JSONObject src) throws JSONException {
        JSONObject out = fields(src, "reason coverage", 230);
        rows(out, src, "indices", "name asOf previousAsOf close changePct timeZone", 3, 60);
        JSONArray list = src.optJSONArray("events"), chosen = new JSONArray();
        java.util.Set<String> kinds = new java.util.HashSet<>();
        java.util.Set<Integer> used = new java.util.HashSet<>();
        // Start with one per disclosure category; the provider returns newest first within each category.
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; list != null && i < list.length() && chosen.length() < 5; i++) {
                JSONObject e = list.optJSONObject(i);
                if (e == null || e.optString("title").isEmpty() || used.contains(i)) continue;
                if (pass == 0 && !kinds.add(e.optString("kind"))) continue;
                used.add(i);
                chosen.put(fields(e, "kind source date publishedAt title", 155));
            }
        }
        if (list != null) out.put("events", chosen);
        return out;
    }

    private static JSONObject trends(JSONObject src, boolean minutes) throws JSONException {
        JSONObject out = fields(src, "aligned asOf reason", 130);
        if (minutes && !out.has("asOf"))
            for (String key : LAYERS) {
                JSONObject row = src.optJSONObject(key);
                if (row != null && !row.optString("asOf").isEmpty()) {
                    out.put("asOf", row.getString("asOf"));
                    break;
                }
            }
        if (!minutes) for (String key : new String[]{"relativeToMarket", "relativeStrength"}) {
            add(out, key, fields(src.optJSONObject(key),
                    "benchmark from to upDays lagDays downDays followDownDays lagOnRalliesAndFallsOnDeclines", 80));
        }
        JSONObject candles = minutes ? null : src.optJSONObject("candleFactors20");
        JSONObject repair = minutes ? null : src.optJSONObject("reboundWindow");
        if (repair != null) {
            JSONObject sample = fields(repair, "benchmark band live triggerDate priorThrough asOf sectorName sectorDayPct sectorDayAsOf", 45);
            for (String layer : LAYERS) add(sample,layer,fields(repair.optJSONObject(layer),"prior20Pct repairPct triggerDayPct",20));
            add(out,"reboundWindow",sample);
        }
        if (candles != null && candles.optBoolean("available")) {
            JSONObject counts = fields(candles, "benchmark from asOf sessions", 50);
            omitShared(counts, "asOf", out, "asOf");
            for (String key : new String[]{"jdqs", "jdrs"})
                add(counts, key, fields(candles.optJSONObject(key), "hits denominator", 20));
            add(out, "candleFactors20", counts);
        }
        if (minutes)
            add(out, "priorRally", fields(src.optJSONObject("priorRally"),
                    "date benchmark thresholdPct firstTime stockThresholdTime marketFirst1Time stockFirst1Time marketAtPct stockAtPct marketClosePct stockClosePct", 45));
        for (String key : LAYERS) {
            JSONObject layer = src.optJSONObject(key);
            if (layer == null) continue;
            JSONObject row = minutes ? fields(layer, "name available reason asOf referenceSessions slotVolumeRatio "
                    + "cumulativeVolumeRatio priceTrend volumeTrend windowPriceChangePct vwap vwapDiffPct vwapPosition", 120)
                    : fields(layer, "name available reason asOf basis close ma5 previousMa5 ma10 ma20 recent5High recent5Low recent20High recent20Low atr5 atr5Pct direction position", 120);
            if (!minutes) {
                add(row, "volume", fields(layer.optJSONObject("volume"), "available ratio reason", 120));
                JSONObject live = fields(layer.optJSONObject("intraday"), "asOf price referenceAsOf referenceMa5 position", 40);
                omitShared(live, "referenceAsOf", row, "asOf");
                omitShared(live, "referenceMa5", row, "ma5");
                add(row, "intraday", live);
            }
            omitShared(row, "asOf", out, "asOf");
            add(out, key, row);
        }
        return out;
    }

    static JSONObject compact(JSONObject input) throws JSONException {
        JSONObject out = fields(input, "orderSource", 40);
        Object sectorBuying = input.opt("sectorBuyingSummary");
        JSONObject screen = input.optJSONObject("screener");
        String gaps = screen != null && screen.has("industryMinusMarketPp") && screen.has("stockMinusIndustryPp")
                ? "industryMinusMarketPp stockMinusIndustryPp" : "vsMarketPct vsSectorPct";
        add(out, "screener", fields(screen, gaps + " industryAdvancingPctExFlat assessment", 70));
        JSONObject activity = input.optJSONObject("activityScreen");
        JSONObject rule = fields(activity, "state asOf max6Pct max2Pct max6Date max2Date", 30);
        if (activity != null)
            add(rule, "breakout150", fields(activity.optJSONObject("breakout150"), "asOf high volumeRatio", 30));
        add(rule, "priorAmount", priorAmount(activity, false));
        add(out, "activityScreen", rule);
        add(out, "orderPayoff", fields(input.optJSONObject("orderPayoff"),
                "available qualified observationOnly entry target stop targetSource ratio asOf priceBasis priceAsOf reason", 100));
        if (sectorBuying instanceof String) out.put("sectorBuyingSummary", clip((String)sectorBuying, 450));
        add(out, "order", fields(input.optJSONObject("order"),
                "code side type price quantity assets holding heldShares sellableShares holdingPct", 50));
        add(out, "plan", fields(input.optJSONObject("plan"), "entry exit sellReason", 100));
        add(out, "limits", fields(input.optJSONObject("limits"), "amount position", 25));
        add(out, "orderVsQuote", fields(input.optJSONObject("orderVsQuote"), "description asOf", 180));
        JSONObject q = input.optJSONObject("market");
        if (q != null) {
            JSONObject m = fields(q, QUOTE, 75);
            JSONObject benchmark = fields(q.optJSONObject("benchmark"), QUOTE, 75);
            omitShared(benchmark, "asOf", m, "asOf");
            omitShared(benchmark, "freshness", m, "freshness");
            omitShared(benchmark, "usableForCurrentMarket", m, "usableForCurrentMarket");
            add(m, "benchmark", benchmark);
            add(out, "market", m);
        }
        JSONObject radar = input.optJSONObject("marketRadar");
        JSONObject comparison = input.optJSONObject("orderComparison");
        if (comparison != null) add(out,"orderComparison",orderComparison(comparison,false));
        if (radar != null) {
            JSONObject order = input.optJSONObject("order");
            add(out, "marketRadar", marketRadar(radar, order == null ? "" : order.optString("code"), false));
        }
        JSONObject h = input.optJSONObject("history");
        if (h != null) {
            JSONObject order = input.optJSONObject("order");
            add(out, "history", history(h, order == null ? "" : order.optString("code")));
        }
        JSONObject notes = input.optJSONObject("stockNotes");
        if (notes != null) {
            JSONObject n = fields(notes, "code note", 420);
            JSONObject p = fields(notes.optJSONObject("plan"), "手记操作状态 计划买入价 计划卖出价 价格条件理由 "
                    + "买入市值目标（原值） 卖出市值目标（原值） 市值条件理由 买入市盈率目标 卖出市盈率目标 市盈率条件理由 个股备注 事件记录", 160);
            add(n, "plan", p);
            strings(n, notes, "recentTradeRemarks", 3, 140);
            add(out, "stockNotes", n);
        } else if (input.has("notesStatus")) out.put("notesStatus", clip(input.optString("notesStatus"), 110));
        JSONObject s = input.optJSONObject("sector"), links = input.optJSONObject("linkage"), background = input.optJSONObject("backdrop");
        if (s != null) add(out, "sector", sector(s));
        if (links != null) add(out, "linkage", linkage(links, s));
        JSONObject monthly = monthlyLinkage(input.optJSONObject("monthlyLinkage"));
        JSONObject ticket = input.optJSONObject("order");
        if (ticket == null || !"买入".equals(ticket.optString("side"))) monthly.remove("recentLinkedBuy");
        add(out, "monthlyLinkage", monthly);
        if (background != null) add(out, "backdrop", backdrop(background));
        for (String key : new String[]{"trends", "intradayVolume"}) {
            JSONObject t = input.optJSONObject(key);
            if (t != null) add(out, key, trends(t, key.equals("intradayVolume")));
        }
        // The model chooses from native options, whose exact wording is expanded on the phone.
        JSONObject sizing = input.optJSONObject("positionSizing");
        JSONObject timing = input.optJSONObject("tradeTiming");
        if (timing != null) {
            JSONObject t = fields(timing, "phase buyReady sellReady invalidationPrice", 35);
            if (!timing.optBoolean("buyReady") && !timing.optBoolean("sellReady"))
                t.put("timing", clip(timing.optString("timing"), 140));
            add(out, "tradeTiming", t);
        }
        if (sizing != null) {
            JSONObject choices = new JSONObject();
            java.util.Iterator<String> keys = sizing.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (sizing.opt(key) instanceof String) {
                    if (sizing.length() == 1 && timing != null && (timing.optBoolean("buyReady") || timing.optBoolean("sellReady"))
                            && input.optString("strategyHold").isEmpty()) choices.put(key, clip(sizing.optString(key), 140));
                    else choices.put(key, true);
                }
            }
            add(out, "positionSizing", choices);
        }
        if (!input.optString("strategyHold").isEmpty()) out.put("strategyHold", clip(input.optString("strategyHold"), 130));
        return out;
    }
}
