package cn.jiaoyijiancha.app;

import java.util.Calendar;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Observations begin at upgrade; frozen, adjacent exchange sessions establish signal age. */
final class PickSignalStudy {
    static final int[] HORIZONS = {1, 3, 5};
    static final String VERSION = "signalStudyVersion";

    static String previousSession(String date) {
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        day.setTimeInMillis(TrendContext.parse(date, "yyyy-MM-dd"));
        do { day.add(Calendar.DATE, -1); } while (!PhoneMarket.session(day));
        return PhoneMarket.iso(day.getTimeInMillis()).substring(0,10);
    }

    static void annotate(JSONObject screen, JSONObject previousEntry) throws JSONException {
        screen.put(VERSION, 1);
        JSONObject previous = previousEntry == null ? null : previousEntry.optJSONObject("screen");
        JSONArray today = screen.getJSONArray("candidates");
        boolean adjacent = previous != null && previous.optInt(VERSION) == 1 && previous.optBoolean("complete")
                && previousSession(screen.getString("date")).equals(previous.optString("date"))
                && !screen.optString("ageRoster").isEmpty() && screen.optString("ageRoster").equals(previous.optString("ageRoster"));
        for (int i = 0; i < today.length(); i++) {
            JSONObject pick = today.getJSONObject(i), prior = null;
            JSONArray before = adjacent ? previous.optJSONArray("candidates") : null;
            for (int j = 0; before != null && j < before.length(); j++) {
                JSONObject p = before.getJSONObject(j);
                if (p.optString("code").equals(pick.optString("code"))) { prior = p; break; }
            }
            int streak = prior == null ? 1 : Math.min(3, 1 + prior.optInt("observedStreak", 1));
            String age = "unknown";
            if (streak == 3) age = "third";
            else if (before != null && prior == null && previousEntry.optString("ageVerifiedCodes").contains("|"+pick.getString("code")+"|")) age = "first";
            else if (prior != null && "first".equals(prior.optString("signalAge"))) age = "second";
            pick.put("observedStreak", streak).put("signalAge", age);
        }
    }

    static JSONArray picks(JSONObject entry) {
        JSONObject screen = entry.optJSONObject("screen");
        return screen != null && screen.optInt(VERSION) == 1 ? screen.optJSONArray("candidates") : null;
    }

    static boolean settled(JSONObject entry,int horizon) {
        JSONArray picks = picks(entry);
        JSONObject results = entry.optJSONObject("cohort" + horizon);
        for (int i = 0; picks != null && i < picks.length(); i++) {
            JSONObject result = results == null ? null : results.optJSONObject(picks.optJSONObject(i).optString("code"));
            if (result == null || !PickLedger.finalState(result)) return false;
        }
        return true;
    }

    private static String runup(double five) {
        if (!finite(five)) return "unknown";
        return five < 0 ? "negative" : five < 5 ? "under5" : "over5";
    }
    private static boolean finite(double value) { return !Double.isNaN(value) && !Double.isInfinite(value); }

    private static final class Bucket {
        int n, days, pending, missing, excluded;
        double excess, adverse;
        final ArrayList<Double> dailyExcess = new ArrayList<>(), dailyAdverse = new ArrayList<>();
        void mergeDay(Bucket local) {
            if (local.n > 0) {
                days++; n += local.n;
                dailyExcess.add(local.excess / local.n);
                dailyAdverse.add(local.adverse / local.n);
            }
            pending += local.pending; missing += local.missing; excluded += local.excluded;
        }
        void add(JSONObject r) {
            String state = r == null ? "pending" : r.optString("state");
            if ("ok".equals(state) && finite(r.optDouble("excessPct")) && finite(r.optDouble("adversePct"))) {
                n++; excess += r.optDouble("excessPct"); adverse += r.optDouble("adversePct");
            } else if ("excluded".equals(state)) excluded++;
            else if ("pending".equals(state)) pending++;
            else missing++;
        }
        JSONObject json() throws JSONException {
            JSONObject out = new JSONObject().put("n",n).put("days",days).put("pending",pending)
                    .put("missing",missing).put("excluded",excluded);
            if (days > 0) out.put("excess",median(dailyExcess)).put("adverse",median(dailyAdverse));
            return out;
        }
        private double median(ArrayList<Double> values) {
            Collections.sort(values);
            int n = values.size();
            return (values.get((n-1)/2) + values.get(n/2))/2;
        }
    }

    static JSONObject stats(JSONArray book) throws JSONException {
        JSONObject out = new JSONObject();
        for (int h : HORIZONS) {
            Map<String,Bucket> totals = new LinkedHashMap<>();
            for (int i = 0; i < book.length(); i++) {
                JSONObject entry = book.getJSONObject(i), outcomes = entry.optJSONObject("cohort" + h);
                JSONArray picks = picks(entry);
                Map<String,Bucket> day = new LinkedHashMap<>();
                for (int j = 0; picks != null && j < picks.length(); j++) {
                    JSONObject pick = picks.getJSONObject(j);
                    String key = pick.optString("signalAge","unknown") + "/" + runup(pick.optDouble("fiveDayPct"));
                    if (!day.containsKey(key)) day.put(key,new Bucket());
                    day.get(key).add(outcomes == null ? null : outcomes.optJSONObject(pick.getString("code")));
                }
                for (Map.Entry<String,Bucket> item : day.entrySet()) {
                    if (!totals.containsKey(item.getKey())) totals.put(item.getKey(),new Bucket());
                    totals.get(item.getKey()).mergeDay(item.getValue());
                }
            }
            JSONObject rows = new JSONObject();
            for (Map.Entry<String,Bucket> item : totals.entrySet()) rows.put(item.getKey(),item.getValue().json());
            out.put(String.valueOf(h),rows);
        }
        return out;
    }
}
