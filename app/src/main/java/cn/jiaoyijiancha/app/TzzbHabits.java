package cn.jiaoyijiancha.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/** Reconstructs completed overnight-position episodes from a single account's daily ledger and ending positions. */
final class TzzbHabits {
    private static final class Day {
        long bought, sold, buyAmount, sellAmount;
        double minPrice=Double.POSITIVE_INFINITY, maxPrice;
        long sellFees;
        boolean feeComplete=true;
        int fills;
        JSONArray tradeDay(String day) throws Exception {
            return new JSONArray().put(iso(day)).put(bought).put(sold).put(buyAmount).put(sellAmount).put(minPrice).put(maxPrice);
        }
    }
    private static final class Stock {
        final TreeMap<String,Day> days = new TreeMap<>();
        boolean unreliable;
        boolean transferBlocked;
        JSONObject deposited, paid;
    }
    private static final class Episode {
        long bought, buyAmount, sellAmount;
        int fills;
        boolean sold, downAdd;
        void include(Day day) {
            // An addition below the previous average is identifiable before the first sale, on a later buy-only day.
            if (!sold && bought > 0 && day.sold == 0 && day.bought > 0) {
                double addPrice = (double)day.buyAmount / day.bought;
                double priorPrice = (double)buyAmount / bought;
                if (addPrice < priorPrice * 0.99999) downAdd = true;
            }
            bought += day.bought;
            buyAmount += day.buyAmount;
            sellAmount += day.sellAmount;
            sold |= day.sold > 0;
            fills += day.fills;
        }
    }
    private static final class Stats {
        int rounds, wins, losses, fills, downAdds;
        long gains, lossAmount, downGross;
        void include(Episode episode) {
            long gross = episode.sellAmount - episode.buyAmount;
            rounds++;
            fills += episode.fills;
            if (gross > 0) { wins++; gains += gross; }
            if (gross < 0) { losses++; lossAmount += gross; }
            if (episode.downAdd) { downAdds++; downGross += gross; }
        }
        JSONObject json() throws Exception {
            long gross = gains + lossAmount;
            return new JSONObject().put("rounds",rounds).put("fills",fills).put("wins",wins).put("losses",losses)
                    .put("flat",rounds-wins-losses).put("gross",gross / 100.0)
                    .put("meanWin",wins == 0 ? JSONObject.NULL : Math.round((double)gains/wins)/100.0)
                    .put("meanLoss",losses == 0 ? JSONObject.NULL : Math.round((double)lossAmount/losses)/100.0)
                    .put("downAddRounds",downAdds).put("downAddGross",downGross/100.0)
                    .put("otherRounds",rounds-downAdds).put("otherGross",(gross-downGross)/100.0);
        }
    }
    static JSONObject unavailable(String reason) throws Exception {
        return new JSONObject().put("state","unavailable").put("reason",reason);
    }
    private static BigDecimal decimal(JSONObject row, String field) {
        if (row.isNull(field)) return null;
        try { return new BigDecimal(row.getString(field)); }
        catch (Exception ignored) { return null; }
    }
    private static Map<String,Long> positions(JSONObject snapshot) throws Exception {
        Map<String,Long> map = new HashMap<>();
        JSONArray holdings = snapshot.getJSONArray("holdings");
        for (int i=0;i<holdings.length();i++) {
            JSONObject item = holdings.getJSONObject(i);
            String code = item.getString("stockCode");
            if (code.trim().isEmpty()) throw new IOException();
            if (HistoryLedger.exchange(code).isEmpty()) continue;
            BigDecimal quantity = decimal(item,"holdQuantity");
            if (quantity == null || quantity.signum()<0 || map.put(code,quantity.longValueExact()) != null)
                throw new IOException();
        }
        return map;
    }
    private static boolean cashOnly(String op) {
        return op.equals("派息") || op.equals("缴税") || op.equals("红利入账") || op.equals("股息入账") ||
                op.equals("红利税补缴") || op.equals("股息红利税");
    }
    private static JSONObject checkTransfer(String code, Stock stock, Long ending) throws Exception {
        if (stock.transferBlocked || stock.deposited==null || stock.days.isEmpty() || ending!=null && ending!=0)
            return null;
        JSONObject deposit=stock.deposited;
        BigDecimal qty=decimal(deposit,"entryCount"), price=decimal(deposit,"entryPrice");
        if (qty==null || price==null || qty.signum()<=0 || price.signum()<=0) return null;
        BigDecimal cost=qty.multiply(price);
        String first=deposit.optString("entryDate").replace("-",""), start=first;
        if (!first.matches("[0-9]{8}") || first.compareTo(stock.days.firstKey())>=0) return null;
        BigDecimal paid=null;
        if (stock.paid!=null) {
            JSONObject funding=stock.paid;
            start=funding.optString("entryDate").replace("-","");
            BigDecimal count=decimal(funding,"entryCount");
            paid=decimal(funding,"entryCost");
            if (!start.matches("[0-9]{8}") || start.compareTo(first)>0 || count==null || count.abs().compareTo(qty)!=0 ||
                    paid==null || paid.signum()<=0 || paid.subtract(cost).abs().compareTo(new BigDecimal("0.01"))>0)
                return null;
        }
        long sold=0, proceeds=0, fees=0;
        boolean complete=true;
        for (Day d:stock.days.values()) {
            if (d.bought!=0) return null;
            sold+=d.sold;proceeds+=d.sellAmount;fees+=d.sellFees;
            complete &= d.feeComplete;
        }
        if (qty.compareTo(BigDecimal.valueOf(sold))!=0) return null;
        return new JSONObject().put("code",code).put("name",deposit.optString("stockName"))
                .put("startDate",iso(start)).put("firstDate",iso(first)).put("saleDate",iso(stock.days.lastKey()))
                .put("qty",sold).put("cost",cost.doubleValue()).put("proceeds",proceeds/100.0)
                .put("fees",complete?fees/100.0:JSONObject.NULL).put("paidCost",paid==null?JSONObject.NULL:paid.doubleValue());
    }
    private static String iso(String day) {return day.substring(0,4)+"-"+day.substring(4,6)+"-"+day.substring(6);}
    private static String signature(String date,long gross,int fills,boolean downAdd) {
        return date+"/"+gross+"/"+fills+"/"+downAdd;
    }
    private static long cents(JSONObject value,String key) throws Exception {
        return new BigDecimal(value.get(key).toString()).movePointRight(2).longValueExact();
    }
    /** A round already verified by old end positions has to end at a global minimum of cumulative
     * net share flow: the account held zero then and never held negative shares. A minimum alone
     * cannot prove a trade round; only a unique exact match to an old verified episode qualifies. */
    static JSONObject recover(BufferedReader rows,JSONObject habits) throws Exception {
        String through=habits.optString("through");
        JSONArray episodes=habits.optJSONArray("episodes");
        JSONObject all=habits.optJSONObject("all");
        if (!"ready".equals(habits.optString("state")) || !through.matches("[0-9]{8}") ||
                episodes==null || all==null || all.optInt("rounds",-1)!=episodes.length()) return null;
        Flows source=readFlows(rows,through);
        if (source==null || source.seenRows!=habits.optInt("flowCount",-1) || source.totalFills!=habits.optInt("totalFills",-1)) return null;
        Map<String,Integer> verified=new HashMap<>();
        String[] signatures=new String[episodes.length()];
        long grossSum=0;
        int fillSum=0, adds=0;
        for (int i=0;i<episodes.length();i++) {
            JSONObject old=episodes.getJSONObject(i);
            String date=old.getString("closeDate");
            long gross=cents(old,"gross");
            int fills=old.getInt("fills");
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || date.replace("-","").compareTo(through)>0 ||
                    fills<2 || !(old.opt("downAdd") instanceof Boolean)) return null;
            boolean downAdd=old.getBoolean("downAdd");
            signatures[i]=signature(date,gross,fills,downAdd);
            Integer count=verified.get(signatures[i]);
            verified.put(signatures[i],count==null?1:count+1);
            grossSum+=gross; fillSum+=fills; if (downAdd) adds++;
        }
        if (grossSum!=cents(all,"gross") || fillSum!=all.getInt("fills") || adds!=all.getInt("downAddRounds")
                || fillSum+habits.getInt("excludedFills")!=source.totalFills) return null;
        Map<String,JSONObject> found=new HashMap<>();
        java.util.Set<String> ambiguous=new java.util.HashSet<>();
        for (Map.Entry<String,Stock> stock : source.stocks.entrySet()) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            if (stock.getValue().unreliable) continue;
            long net=0,floor=0;
            for (Day day:stock.getValue().days.values()) {
                net+=day.bought-day.sold;
                floor=Math.min(floor,net);
            }
            net=0;
            Episode candidate=null;
            JSONArray days=null;
            for (Map.Entry<String,Day> day:stock.getValue().days.entrySet()) {
                Day d=day.getValue();
                if (net==floor) { candidate=new Episode(); days=new JSONArray(); }
                if (candidate!=null) { candidate.include(d); days.put(d.tradeDay(day.getKey())); }
                net+=d.bought-d.sold;
                if (net!=floor || candidate==null) continue;
                long gross=candidate.sellAmount-candidate.buyAmount;
                String key=signature(iso(day.getKey()),gross,candidate.fills,candidate.downAdd);
                if (verified.containsKey(key)) {
                    if (found.containsKey(key)) ambiguous.add(key);
                    else found.put(key,new JSONObject().put("code",stock.getKey()).put("days",days).put("grossCents",gross));
                }
                candidate=null;
            }
        }
        JSONArray matched=new JSONArray(), gaps=new JSONArray();
        for (int i=0;i<signatures.length;i++) {
            String key=signatures[i];
            JSONObject candidate=found.get(key);
            if (candidate!=null && verified.get(key)==1 && !ambiguous.contains(key)) matched.put(candidate);
            else gaps.put(new JSONObject().put("closeDate",episodes.getJSONObject(i).getString("closeDate"))
                    .put("state",candidate==null ? "missing" : "ambiguous"));
        }
        return new JSONObject().put("rounds",matched).put("legacyTotal",episodes.length()).put("legacyUnresolved",gaps);
    }
    private static final class Flows {
        final Map<String,Stock> stocks = new HashMap<>();
        int totalFills=0, seenRows=0;
    }
    private static Flows readFlows(BufferedReader rows,String through) throws Exception {
        Flows flows=new Flows();
        for (String line; (line=rows.readLine())!=null;) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            flows.seenRows++;
            JSONObject row=new JSONObject(line);
            String code=row.optString("stockCode"), op=row.optString("opName"), side=HistoryLedger.side(op);
            if (HistoryLedger.exchange(code).isEmpty()) continue;
            Stock stock=flows.stocks.get(code);
            if (stock==null) { stock=new Stock(); flows.stocks.put(code,stock); }
            if (side.isEmpty()) {
                if (cashOnly(op)) stock.transferBlocked=true;
                else {
                    stock.unreliable=true;
                    String valid=row.isNull("valid") ? "" : row.optString("valid").trim();
                    String future=row.isNull("future") ? "" : row.optString("future").trim();
                    if (!valid.matches("(?i:true|1|有效)?") || !future.matches("(?i:false|0|否)?")) stock.transferBlocked=true;
                    if ("入账".equals(op) && stock.deposited==null) stock.deposited=row;
                    else if ("转出".equals(op) && stock.paid==null) stock.paid=row;
                    else stock.transferBlocked=true;
                }
                continue;
            }
            JSONArray fill=TzzbHistory.fill(row);
            if (fill==null) { stock.unreliable=true;stock.transferBlocked=true;continue; }
            flows.totalFills++;
            String day=fill.getString(0).replace("-","");
            if (day.compareTo(through)>0) return null;
            long qty=fill.getLong(4);
            BigDecimal byPrice=decimal(row,"entryPrice").multiply(BigDecimal.valueOf(qty));
            BigDecimal amount=decimal(row,"entryMoney");
            if (amount!=null) amount=amount.abs();
            BigDecimal tolerance=BigDecimal.valueOf(qty).multiply(new BigDecimal("0.005")).add(new BigDecimal("0.011"));
            if (amount==null) amount=byPrice;
            if (byPrice.subtract(amount).abs().compareTo(tolerance)>0 || amount.signum()<=0) {
                stock.unreliable=true;stock.transferBlocked=true;continue;
            }
            long cents=amount.movePointRight(2).setScale(0,RoundingMode.HALF_UP).longValueExact();
            Day d=stock.days.get(day);
            if (d==null) { d=new Day();stock.days.put(day,d); }
            double price=decimal(row,"entryPrice").doubleValue();
            d.minPrice=Math.min(d.minPrice,price);
            d.maxPrice=Math.max(d.maxPrice,price);
            if ("买入".equals(side)) {d.bought+=qty;d.buyAmount+=cents;}
            else {
                d.sold+=qty;d.sellAmount+=cents;
                BigDecimal fee=decimal(row,"feeTotal");
                if (fee==null || fee.signum()<0) d.feeComplete=false;
                else d.sellFees+=fee.movePointRight(2).setScale(0,RoundingMode.HALF_UP).longValueExact();
            }
            d.fills++;
        }
        return flows;
    }
    static JSONObject summarize(BufferedReader rows, JSONObject snapshot, String through) throws Exception {
        if (through == null || !through.matches("[0-9]{8}") || snapshot == null || !snapshot.optBoolean("complete")
                || !through.equals(snapshot.optString("asOf")) || snapshot.optJSONArray("holdings") == null)
            return unavailable("需要同一账本在流水截止日的完整持仓，请在收盘后重新同步再复盘。");
        Map<String,Long> endPositions;
        try { endPositions=positions(snapshot); }
        catch (Exception e) { return unavailable("持仓快照缺少可核实的股份数量。"); }
        Flows flows=readFlows(rows,through);
        if (flows==null) return unavailable("账本中存在晚于持仓快照的成交。");
        final String year=through.substring(0,4);
        Stats all=new Stats(), recent=new Stats();
        JSONArray transfers=new JSONArray(), episodes=new JSONArray();
        JSONArray attributionRounds=new JSONArray();
        for (Map.Entry<String,Stock> pair : flows.stocks.entrySet()) {
            Stock stock=pair.getValue();
            Long ending=endPositions.get(pair.getKey());
            if (stock.unreliable) {
                JSONObject special=checkTransfer(pair.getKey(),stock,ending);
                if (special!=null) transfers.put(special);
                continue;
            }
            long initial=ending==null ? 0 : ending;
            for (Day d : stock.days.descendingMap().values()) {
                initial+=d.sold-d.bought;
                if (initial<0) {stock.unreliable=true;break;}
            }
            if (stock.unreliable) continue;
            long held=initial;
            Episode episode=null;
            JSONArray tradeDays=null;
            for (Map.Entry<String,Day> e : stock.days.entrySet()) {
                Day d=e.getValue();
                if (held==0) { episode=new Episode(); tradeDays=new JSONArray(); }
                if (episode!=null) {
                    episode.include(d);
                    tradeDays.put(d.tradeDay(e.getKey()));
                }
                held+=d.bought-d.sold;
                if (held==0 && episode!=null) {
                    all.include(episode);
                    if (e.getKey().startsWith(year)) recent.include(episode);
                    long grossCents = episode.sellAmount - episode.buyAmount;
                    attributionRounds.put(new JSONObject().put("code",pair.getKey()).put("days",tradeDays)
                            .put("grossCents",grossCents));
                    episodes.put(new JSONObject().put("closeDate", iso(e.getKey()))
                            .put("gross", grossCents / 100.0).put("fills", episode.fills)
                            .put("downAdd", episode.downAdd));
                    episode=null;
                }
            }
        }
        if (all.rounds==0 && transfers.length()==0) return unavailable("这段流水尚无可核验的完整 A 股持仓轮次。");
        return new JSONObject().put("state","ready").put("year",year).put("through",through)
                .put("source","同花顺已完成的 A 股持仓轮次").put("all",all.json()).put("recent",recent.json())
                .put("episodes",episodes).put("attributionRounds",attributionRounds)
                .put("excludedFills",flows.totalFills-all.fills).put("totalFills",flows.totalFills).put("flowCount",flows.seenRows)
                .put("transferCandidates",transfers);
    }
}
