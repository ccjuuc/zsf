package cn.jiaoyijiancha.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Chronological evidence for the period review. Rows at one unknown or tied time have no internal order. */
final class JournalSequence {
    final Set<String> downAdds = new TreeSet<>(), rebuys = new TreeSet<>();
    int uncertainDays, currentLossStreak, maxLossStreak, revengeBuys;
    private final Map<String, Position> holdings = new HashMap<>();

    // Keep a lower bound on inventory established by the observed fills. Initial holdings are unknown.
    private static final class Position {
        long minimumShares;
        double buyFloor, saleCeiling;
        String asOf = "";
    }

    static String clock(String time) {
        if (time.isEmpty() || time.startsWith("00:00:00")) return "";
        int dot = time.indexOf('.');
        if (dot < 0) return time;
        int end = time.length();
        while (end > dot && time.charAt(end-1) == '0') end--;
        return time.substring(0, end == dot+1 ? dot : end);
    }

    // Normalized rows arrive sorted by calendar day and clock, with undated clocks first.
    static JournalSequence read(List<String[]> rows, String from, TreeSet<String> ranges,
                                Map<String,TreeSet<String>> positionChanges) throws InterruptedException {
        JournalSequence result = new JournalSequence();
        String previousRange = "";
        for (int start = 0; start < rows.size();) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            String day = rows.get(start)[0];
            int end = start+1;
            while (end < rows.size() && day.equals(rows.get(end)[0])) end++;
            String range = ranges.floor(day);
            if (range != null && !range.equals(previousRange)) {
                result.holdings.clear();
                result.currentLossStreak = 0;
                previousRange = range;
            }
            List<String[]> daily = rows.subList(start,end);
            boolean inPeriod = from.isEmpty() || day.compareTo(from) >= 0;
            Map<String,List<String[]>> symbols = new HashMap<>();
            for (String[] row : daily) {
                if (!symbols.containsKey(row[2])) symbols.put(row[2],new ArrayList<>());
                symbols.get(row[2]).add(row);
            }
            for (Map.Entry<String,List<String[]>> entry : symbols.entrySet()) {
                String code = entry.getKey();
                TreeSet<String> changes = positionChanges.get(code);
                String change = changes == null ? null : changes.floor(day);
                Position previous = result.holdings.get(code);
                if (previous != null && change != null && change.compareTo(previous.asOf) > 0) result.holdings.remove(code);
                if (!day.equals(change)) result.stock(code,entry.getValue(),inPeriod);
            }
            if (inPeriod) result.account(daily);
            start = end;
        }
        return result;
    }

    private static int blockEnd(List<String[]> rows,int first) {
        String time = rows.get(first)[8];
        if (time.isEmpty()) return rows.size();
        int end = first+1;
        while (end < rows.size() && time.equals(rows.get(end)[8])) end++;
        return end;
    }

    private void stock(String code,List<String[]> rows,boolean inPeriod) {
        Position position = holdings.get(code);
        if (position == null) {
            position = new Position();
            holdings.put(code,position);
        }
        position.asOf = rows.get(0)[0];
        for (int start=0; start<rows.size();) {
            int end = blockEnd(rows,start);
            double minBuy = Double.POSITIVE_INFINITY, maxBuy = 0, maxSale = 0;
            long bought = 0, sold = 0;
            for (int i=start; i<end; i++) {
                String[] row = rows.get(i);
                double p = Double.parseDouble(row[4]);
                long qty = Long.parseLong(row[5]);
                if ("买入".equals(row[3])) {
                    bought += qty;
                    minBuy = Math.min(minBuy,p);
                    maxBuy = Math.max(maxBuy,p);
                } else if ("卖出".equals(row[3])) {
                    sold += qty;
                    maxSale = Math.max(maxSale,p);
                }
            }
            if (bought > 0 && sold == 0) {
                // Every possible first fill in this block must pass against every possible preceding fill.
                if (inPeriod && position.minimumShares > 0 && maxBuy < position.buyFloor * .98) downAdds.add(code);
                if (inPeriod && position.saleCeiling > 0 && minBuy > position.saleCeiling * 1.005) rebuys.add(code);
                position.buyFloor = minBuy;
                position.saleCeiling = 0;
            } else {
                position.saleCeiling = bought == 0 ? maxSale : 0;
                if (bought > 0 || sold >= position.minimumShares) position.buyFloor = 0;
            }
            position.minimumShares = Math.max(0,position.minimumShares + bought - sold);
            start = end;
        }
    }

    private void account(List<String[]> rows) {
        boolean uncertain = false;
        double precedingLoss = 0;
        for (int start=0; start<rows.size();) {
            int end = blockEnd(rows,start);
            int losses = 0, sales = 0, buys = 0, largerBuys = 0;
            double largestLossSale = 0;
            for (int i=start; i<end; i++) {
                String[] row = rows.get(i);
                double amount = Double.parseDouble(row[4]) * Long.parseLong(row[5]);
                if ("买入".equals(row[3])) {
                    buys++;
                    if (precedingLoss > 0 && amount > precedingLoss * 1.15) largerBuys++;
                } else if ("卖出".equals(row[3])) {
                    sales++;
                    if (!row[6].isEmpty() && Double.parseDouble(row[6]) < -1e-6) {
                        losses++;
                        largestLossSale = Math.max(largestLossSale,amount);
                    }
                }
            }
            if (end-start > 1) uncertain = true;
            if (sales > 0) {
                if (losses == sales) currentLossStreak += losses;
                else currentLossStreak = 0;
                maxLossStreak = Math.max(maxLossStreak,Math.max(currentLossStreak,losses > 0 ? 1 : 0));
                precedingLoss = buys == 0 && losses == sales ? largestLossSale : 0;
            } else if (buys > 0) {
                revengeBuys += largerBuys;
                precedingLoss = 0;
            }
            start = end;
        }
        if (uncertain) uncertainDays++;
    }
}
