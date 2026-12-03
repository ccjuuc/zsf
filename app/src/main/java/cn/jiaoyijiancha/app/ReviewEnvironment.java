package cn.jiaoyijiancha.app;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Collect independent public sources without delaying an order on an unavailable supplement. */
final class ReviewEnvironment {
    final JSONObject sector, linkage, backdrop, trends, intradayVolume, marketRadar, activityScreen;
    final AnchoredVwap.Feed priceFeed;

    private ReviewEnvironment(JSONObject sector, JSONObject linkage, JSONObject backdrop, JSONObject trends,
                              JSONObject intradayVolume, JSONObject marketRadar, JSONObject activityScreen, AnchoredVwap.Feed priceFeed) {
        this.priceFeed = priceFeed;
        this.sector = sector;
        this.linkage = linkage;
        this.backdrop = backdrop;
        this.trends = trends;
        this.intradayVolume = intradayVolume;
        this.marketRadar = marketRadar;
        this.activityScreen = activityScreen;
    }

    static ReviewEnvironment read(String code, boolean comparePeers, JSONObject quote, long now)
            throws JSONException, InterruptedIOException {
        return read(code, comparePeers, quote, now, null);
    }

    static ReviewEnvironment read(String code, boolean comparePeers, JSONObject quote, long now, JSONObject monthly)
            throws JSONException, InterruptedIOException {
        return read(code, comparePeers, quote, now, monthly, null, false);
    }

    static ReviewEnvironment read(String code, boolean comparePeers, JSONObject quote, long now, JSONObject monthly,
                                  JSONObject monthlySnapshot, boolean screenshot) throws JSONException, InterruptedIOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        ExecutorService publicData = Executors.newFixedThreadPool(8);
        try {
            AnchoredVwap.Feed priceFeed = new AnchoredVwap.Feed();
            Future<JSONObject> activity = comparePeers ? publicData.submit(() -> ActivityScreen.load(code, now, deadline, priceFeed)) : null;
            Future<JSONObject> background = publicData.submit(() -> MarketBackdrop.lookup(code, now));
            Future<JSONObject> radar = publicData.submit(() -> MarketRadar.load(monthlySnapshot));
            Future<JSONObject> monthlyQuotes = monthly == null ? null
                    : publicData.submit(() -> MonthlyLinkageEvidence.sectorQuotes(monthly, deadline));
            JSONObject sector = SectorMembers.lookup(code, now).put("forStockCode", code);
            Future<JSONObject> flow = publicData.submit(() -> SectorOrderFlow.load(sector, now, deadline));
            Future<JSONObject> trends = publicData.submit(() -> TrendContext.lookup(code, quote, sector, now));
            Future<JSONObject> minutes = publicData.submit(() -> IntradayVolume.lookup(code, quote, sector, now, priceFeed).put("forStockCode", code));
            Future<JSONObject> linkage = publicData.submit(() -> SectorLinkage.compare(sector, quote, now));
            JSONArray peers = sector.optJSONArray("peers");
            List<String> codes = new ArrayList<>();
            JSONObject names = new JSONObject().put(code, quote.optString("name"));
            for (int i = 0; peers != null && i < peers.length() && codes.size() < 4; i++) {
                JSONObject member = peers.getJSONObject(i);
                String memberCode = member.getString("code");
                codes.add(memberCode);
                names.put(memberCode, member.optString("name"));
            }
            Future<JSONObject> performance = (comparePeers || screenshot) && !codes.isEmpty()
                    ? publicData.submit(() -> PeerHistory.compare(code, codes, now)) : null;
            Map<String,JSONObject> peerQuotes = new ConcurrentHashMap<>();
            if (screenshot && quote.optBoolean("usableForCurrentMarket")) for (String peer : codes) {
                publicData.submit(() -> {
                    String symbol = PhoneMarket.symbol(peer);
                    JSONObject minutesFeed = SectorMembers.read(ScreenerVolume.url(symbol),deadline);
                    long readAt=System.currentTimeMillis();
                    JSONObject observed=PhoneMarket.fromMinuteFeed(minutesFeed,symbol,readAt);
                    if (observed==null || !observed.optBoolean("usableForCurrentMarket")
                            || !OrderAlternatives.comparable(observed.optString("asOf"),quote.optString("asOf"),readAt)) return null;
                    long stamp=TradeTiming.timestamp(observed.getString("asOf"));
                    JSONObject volume=ScreenerVolume.measure(minutesFeed,symbol,stamp,readAt);
                    if (volume!=null) observed.put("volumeRatio",volume.getDouble("ratio")).put("volumeUntilMs",volume.getLong("validUntilMs"));
                    peerQuotes.put(peer,observed);
                    double change=observed.getDouble("changePct");
                    if (change<=Math.max(0,quote.optDouble("changePct")) || change>MarketRadar.leaderDayCap(peer)) return null;
                    JSONObject proof=new JSONObject(observed.toString());
                    JSONObject history=ActivityScreen.history(peer,now,deadline);
                    String active=ActivityScreen.measure(history,peer,now).optString("state","unknown");
                    JSONObject payoff=ActivityScreen.payoff(history,symbol,observed.getDouble("last"),observed.getDouble("previousClose"),stamp,readAt);
                    proof.put("activity",active);
                    if (payoff!=null && payoff.has("stop") && payoff.has("target")) {
                        proof.put("spacePass",payoff.optBoolean("qualified"));
                        if (payoff.has("ratio")) proof.put("payoffRatio",payoff.getDouble("ratio"));
                        if (payoff.has("fiveDayChangePct")) proof.put("fiveDayChangePct",payoff.getDouble("fiveDayChangePct"));
                        proof.put("riskPct",100*(1-payoff.getDouble("stop")/observed.getDouble("last")));
                        if (payoff.optBoolean("available")) {
                            proof.put("priceBasis",new JSONObject().put("code",peer).put("asOf",payoff.getString("asOf"))
                                    .put("entry",payoff.get("entry")).put("ma5",payoff.get("ma5"))
                                    .put("target",payoff.get("target")).put("stop",payoff.get("stop")));
                        }
                    }
                    peerQuotes.put(peer,proof);
                    return null;
                });
            }
            JSONObject links = optional(linkage, deadline, "板块联动数据暂不可用");
            JSONObject rule = activity == null ? null : optional(activity, deadline, "双窗口涨幅数据暂不可用");
            if (rule != null && !rule.has("state")) rule = ActivityScreen.unknown(code, now);
            ReviewEnvironment result = new ReviewEnvironment(sector, links, optional(background, deadline, "外围与近期事件数据暂不可用"),
                    optional(trends, deadline, "五日均线数据暂不可用"),
                    optional(minutes, deadline, "分时量数据暂不可用"),
                    radarAt(optional(radar, deadline, "独立市场扫描暂未取得结果。"), System.currentTimeMillis()), rule, priceFeed);
            if (monthlyQuotes != null) MonthlyLinkageEvidence.compareSectors(monthly, sector,
                    monthlyQuotes.isDone() ? optional(monthlyQuotes, deadline, "联动行业报价暂不可用") : null,
                    links, System.currentTimeMillis());
            JSONObject closedFlow = optional(flow, Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600)), "");
            OrderComparison.fillIndustry(result.trends,sector,closedFlow,now);
            ReboundContext.addSectorHistory(result.trends.optJSONObject("reboundWindow"), closedFlow, sector, now);
            JSONObject publicCash = SectorOrderFlow.publicCash(closedFlow);
            if (publicCash != null) sector.put("closedOrderFlow", publicCash);
            if (performance != null && (comparePeers || performance.isDone())) {
                JSONObject metrics = optional(performance, deadline, "同业历史行情暂不可用");
                JSONArray rows = metrics.optJSONArray("rows");
                for (int i = 0; rows != null && i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    row.put("name", names.optString(row.getString("code"), ""));
                }
                // Sell-side observations stay on the phone and never hold up the original decision.
                sector.put(comparePeers ? "peerHistory" : "observationPeerHistory", metrics);
            }
            if (!peerQuotes.isEmpty()) {
                JSONArray received = new JSONArray();
                for (String peer : codes) {
                    JSONObject snapshot=peerQuotes.get(peer);
                    if (snapshot!=null) received.put(snapshot);
                }
                sector.put("observedPeerQuotes",received);
            }
            return result;
        } finally {
            publicData.shutdownNow();
        }
    }

    static JSONObject radarAt(JSONObject snapshot, long now) throws JSONException {
        if (snapshot != null && snapshot.has("state") && !TradeTiming.expiredRadar(snapshot, now)) return snapshot;
        String reason = snapshot != null && snapshot.has("state") ? "市场扫描已过时，需重新刷新。"
                : "独立市场扫描暂未取得结果。";
        return new JSONObject().put("state", "unavailable").put("asOf", snapshot == null ? "" : snapshot.optString("asOf"))
                .put("market", reason).put("coverage", reason).put("live", false).put("alertable", false)
                .put("expired", snapshot != null && snapshot.has("state"))
                .put("sectors", new JSONArray()).put("stocks", new JSONArray());
    }

    static JSONObject optional(Future<JSONObject> future, long deadline, String fallback)
            throws InterruptedIOException, JSONException {
        try {
            return future.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("本次分析已取消。");
        } catch (ExecutionException | TimeoutException e) {
            future.cancel(true);
            return new JSONObject().put("available", false).put("reason", fallback);
        }
    }

    void addProvenance(JSONObject meta) throws JSONException {
        trends.remove("orderRecovery");
        String name = sector.optString("name", "");
        String sectorText = name.isEmpty() ? "行业归属暂未核实" : name + "（" + sector.optString("source", "东方财富") + "）";
        if (!sector.isNull("boardChangePct")) {
            sectorText += "，涨跌幅 " + sector.getDouble("boardChangePct") + "%，" + sector.optString("asOf");
        }
        JSONObject flow = sector.optJSONObject("closedOrderFlow");
        meta.put("sectorSummary", sectorText + "。" + (flow == null ? "" : SectorOrderFlow.summary(flow)) + sector.optString("coverage", ""))
                .put("trends", trends)
                .put("intradayVolume", intradayVolume)
                .put("linkageSummary", linkage.optString("summary", linkage.optString("reason", "")))
                .put("backdrop", backdrop)
                .put("backdropSummary", backdrop.optString("coverage", backdrop.optString("reason", "")));
        if (sector.has("peerHistory")) meta.put("peerHistory", sector.getJSONObject("peerHistory"));
        StringBuilder relativeSummary = new StringBuilder();
        for (String key : new String[]{"relativeToMarket", "relativeStrength"}) {
            JSONObject evidence = trends.optJSONObject(key);
            if (evidence == null) continue;
            if (relativeSummary.length() > 0) relativeSummary.append("\n");
            relativeSummary.append(evidence.getString("summary"));
        }
        JSONObject candles = trends.optJSONObject("candleFactors20");
        if (candles != null && candles.optBoolean("available") && !candles.optString("summary").isEmpty()) {
            if (relativeSummary.length() > 0) relativeSummary.append("\n");
            relativeSummary.append(candles.getString("summary"));
        }
        JSONObject rally = intradayVolume.optJSONObject("priorRally");
        if (rally != null && !rally.optString("summary").isEmpty()) {
            if (relativeSummary.length() > 0) relativeSummary.append("\n");
            relativeSummary.append(rally.getString("summary"));
        }
        if (relativeSummary.length() > 0) meta.put("relativeStrengthSummary", relativeSummary.toString());
    }
}
