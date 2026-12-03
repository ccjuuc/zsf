package cn.jiaoyijiancha.app;

import java.util.*;
import org.json.*;

public final class ExposureAttributionChecks {
    private static final String OPEN="2026-11-30", CLOSE="2026-12-01";
    private static final List<String> GROUP=Arrays.asList("cn_600000","cn_600001","cn_600002","cn_600003");

    private static Map<String,TreeMap<String,double[]>> panel(String month,Set<String> symbols) {
        boolean entry=month.equals("2026-11");
        Map<String,TreeMap<String,double[]>> result=new HashMap<>();
        for (String sym:symbols) {
            TreeMap<String,double[]> series=new TreeMap<>();
            double ret=sym.equals(ExposureQuotes.INDEX)?2:4;
            series.put(entry?OPEN:CLOSE,"cn_600000".equals(sym)
                    ? new double[]{entry?0:10,entry?10:11,9,12,10}
                    : new double[]{ret,100,95,110,100});
            result.put(sym,series);
        }
        return result;
    }
    private static void near(double a,double b) { assert Math.abs(a-b)<.00001:a+" != "+b; }

    public static void main(String[] args) throws Exception {
        JSONArray days=new JSONArray().put(new JSONArray().put(OPEN).put(100).put(0).put(99000).put(0).put(9.90).put(9.90))
                .put(new JSONArray().put(CLOSE).put(0).put(100).put(0).put(112000).put(11.20).put(11.20));
        ExposureAttribution.Round r=new ExposureAttribution.Round(new JSONObject()
                .put("days",days).put("code","600000").put("grossCents",13000));
        double[] v=ExposureAttribution.round(r,GROUP,4,ExposureAttributionChecks::panel);
        // Gross 130: index 20, industry 20, stock 60, execution 30, price basis zero.
        near(v[0],20); near(v[1],20); near(v[2],60); near(v[3],30); near(v[4],0);
        double[] differentReference=ExposureAttribution.round(r,GROUP,4,(month,symbols)->{
            Map<String,TreeMap<String,double[]>> p=panel(month,symbols);
            if (month.equals("2026-12")) p.get("cn_600000").get(CLOSE)[4]=11;
            return p;
        });
        near(differentReference[4],100); near(differentReference[2],-40);
        try {
            ExposureAttribution.round(r,GROUP,4,(month,symbols)->{
                Map<String,TreeMap<String,double[]>> p=panel(month,symbols);
                if (month.equals("2026-12")) p.get(ExposureQuotes.INDEX).get(CLOSE)[4]=130;
                return p;
            });
            throw new AssertionError("missed index return");
        } catch (Exception gap) { assert gap.getMessage().contains("指数前收"); }
        for (String missing:Arrays.asList("cn_600003",ExposureQuotes.INDEX,"cn_600000")) {
            boolean rejected=false;
            try { ExposureAttribution.round(r,GROUP,4,(month,symbols)->{
                Map<String,TreeMap<String,double[]>> p=panel(month,symbols);
                p.remove(missing);
                return p;
            }); } catch (Exception gap) { rejected=true; }
            assert rejected:"Missing "+missing+" must not become zero";
        }
        String bar="[\"2026-11-30\",\"9.9\",\"10\",\"0.1\",\"1.01%\",\"9.8\",\"10.2\",\"100\"]";
        JSONArray valid=new JSONArray().put(new JSONArray(bar));
        assert ExposureQuotes.parse(valid,OPEN,CLOSE).size()==1;
        assert ExposureQuotes.parse(valid.put(new JSONArray(bar)),OPEN,CLOSE).isEmpty();
        r.trades.get(CLOSE).put(6,15);
        try { ExposureAttribution.round(r,GROUP,4,ExposureAttributionChecks::panel); throw new AssertionError("price outside daily range"); }
        catch (Exception gap) { assert gap.getMessage().contains("成交价"); }
    }
}
