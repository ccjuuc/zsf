package cn.jiaoyijiancha.app;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.ArrayList;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MonthlyLinkageMathChecks {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }

    private static void checkDownMarkets(JSONObject template, ArrayList<String> dates) throws Exception {
        Collections.sort(dates);
        JSONObject market = new JSONObject(), a = new JSONObject(), b = new JSONObject();
        for (int i = 0; i < dates.size(); i++) {
            String d = dates.get(i);
            double m = .25 + .01 * (i % 7);
            market.put(d, i < 13 ? -m : i == 13 ? 0.0 : m);
            a.put(d, i % 5 - 2);
            if (i > 0) b.put(d, i % 5 - 2);
        }
        JSONArray members = new JSONArray();
        for (int i = 0; i < 2; i++) {
            String code = String.valueOf(600000 + i);
            members.put(new JSONObject().put("code", code).put("name", code).put("sector", "BK1001")
                    .put("sectorName", "行业甲").put("returns", i == 0 ? a : b));
        }
        JSONObject input = new JSONObject(template.toString()).put("members", members).put("market", market);
        JSONObject measured = MonthlyLinkageMath.compute(input).getJSONObject("stocks").getJSONObject("600000")
                .getJSONArray("positive").getJSONObject(0);
        require(measured.getInt("n") == 59 && measured.getInt("marketDownN") == 12 && measured.getInt("bothDownN") == 5);
        b.remove(dates.get(1));
        JSONObject sparse = MonthlyLinkageMath.compute(input).getJSONObject("stocks").getJSONObject("600000")
                .getJSONArray("positive").getJSONObject(0);
        require(sparse.getInt("n") == 58 && sparse.getInt("marketDownN") == 11 && !sparse.has("bothDownN"));
    }

    public static void main(String[] args) throws Exception {
        JSONArray members = new JSONArray();
        JSONObject[] returns = new JSONObject[10];
        for (int i = 0; i < returns.length; i++) {
            String code = Integer.toString(600000 + i), sector = i < 5 ? "BK1001" : i < 9 ? "BK1002" : "BK1003";
            returns[i] = new JSONObject();
            members.put(new JSONObject().put("code", code).put("name", code).put("sector", sector)
                    .put("sectorName", sector).put("returns", returns[i]));
        }
        Random random = new Random(7);
        TimeZone zone = TimeZone.getTimeZone("UTC");
        Calendar cal = new GregorianCalendar(zone);
        cal.clear(); cal.set(2026, Calendar.OCTOBER, 30);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        fmt.setTimeZone(zone);
        JSONObject market = new JSONObject();
        ArrayList<String> dates = new ArrayList<>();
        for (int day = 59; day >= 0; day--) {
            while (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY || cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY)
                cal.add(Calendar.DATE, -1);
            String date = fmt.format(cal.getTime());
            dates.add(date);
            double m = 8 * random.nextGaussian(), a = random.nextGaussian();
            market.put(date, m);
            for (int i = 0; i < returns.length; i++) {
                // 600009 has 48 total days but just 21 in the early chronological half.
                if (i == 9 && (day < 9 || day >= 57)) continue;
                double sign = i < 4 || i == 9 ? 1 : -1;
                returns[i].put(date, i == 8 ? 2*m : (1 + i*0.2)*m + sign*a + 0.04*random.nextGaussian());
            }
            cal.add(Calendar.DATE, -1);
        }
        JSONObject input = new JSONObject().put("month", "2026-11").put("cutoff", "2026-10-31")
                .put("membershipDate", "2026-11-30").put("members", members).put("market", market);
        JSONObject out = MonthlyLinkageMath.compute(input);
        require(out.getInt("metricVersion") == MonthlyLinkageMath.METRIC_VERSION);
        checkDownMarkets(input, dates);
        JSONObject sectors = out.getJSONObject("sectors"), stocks = out.getJSONObject("stocks");
        require(out.getString("asOf").equals("2026-10-30"));
        require(sectors.getJSONObject("BK1001").getJSONArray("negative").getJSONObject(0).getString("id").equals("BK1002"));
        JSONObject anchor = stocks.getJSONObject("600000");
        require(anchor.getJSONObject("own").getBoolean("stable"));
        require(anchor.getJSONArray("positive").length() == 2);
        require(anchor.getJSONArray("negative").getJSONObject(0).getString("id").equals("600004"));
        require(anchor.getJSONArray("negative").getJSONObject(0).getDouble("r") < -.98);
        int down = 0, sameLoss = 0, ownLoss = 0;
        for (String date : dates) {
            if (market.getDouble(date) >= 0) continue;
            down++;
            if (returns[0].getDouble(date) >= 0) continue;
            if (returns[4].getDouble(date) < 0) sameLoss++;
            double peers = 0;
            for (int j = 1; j < 5; j++) peers += returns[j].getDouble(date);
            if (peers < 0) ownLoss++;
        }
        JSONObject inverse = anchor.getJSONArray("negative").getJSONObject(0);
        require(down >= 12 && sameLoss > 0 && inverse.getInt("marketDownN") == down && inverse.getInt("bothDownN") == sameLoss);
        require(anchor.getJSONObject("own").getInt("bothDownN") == ownLoss);
        require(!stocks.getJSONObject("600008").has("own")); // Completely explained by market.
        require(!stocks.getJSONObject("600009").has("own") && stocks.getJSONObject("600009").getJSONArray("positive").length() == 0);
        require(sectors.getJSONObject("BK1003").getJSONArray("positive").length() == 0); // One-stock basket.
        // Keeping only three stocks permits the board series, but its leave-one-out basket is too small for own.
        JSONArray three = new JSONArray().put(members.getJSONObject(0)).put(members.getJSONObject(1)).put(members.getJSONObject(2));
        require(!MonthlyLinkageMath.compute(input.put("members", three)).getJSONObject("stocks").getJSONObject("600000").has("own"));
        JSONObject reply = new JSONObject("{code:'cn_600000',status:0,hq:[['2026-10-27',2,2.2,.2,'10.00%',2,2.2,1],"
                + "['2026-10-28',2,2.2,.2,'10.00%',2,2.2,0],['2026-10-29',2,2.2,.2,'10.00%',2,2.2,1],"
                + "['2026-10-29',2,2.2,.2,'10.00%',2,2.2,1],['2026-10-30',2,2.2,.2,'2.00%',2,2.2,1],"
                + "['2026-11-02',2,2.2,.2,'10.00%',2,2.2,1]]}");
        JSONObject decoded = MonthlyLinkageMath.parseSohuRow(reply, "cn_600000", "2026-10-31");
        require(decoded.length() == 1 && decoded.getDouble("2026-10-27") == 10);
        require(MonthlyLinkageMath.parseSohuRow(reply, "cn_600001", "2026-10-31").length() == 0);
        System.out.println("MonthlyLinkageMathChecks passed");
    }
}
