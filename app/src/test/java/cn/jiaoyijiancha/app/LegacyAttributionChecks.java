package cn.jiaoyijiancha.app;

import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONArray;
import org.json.JSONObject;

public final class LegacyAttributionChecks {
    private static void check(boolean value,String message) { if (!value) throw new AssertionError(message); }
    private static final String A="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static JSONObject row(String code,String day,String side,int qty,int px) throws Exception {
        return new JSONObject().put("stockCode",code).put("entryDate",day).put("opName",side)
                .put("entryCount",qty).put("entryPrice",px).put("entryMoney",qty*px);
    }
    private static BufferedReader reader(JSONArray data) throws Exception {
        StringBuilder lines=new StringBuilder();
        for (int i=0;i<data.length();i++) lines.append(data.getJSONObject(i)).append('\n');
        return new BufferedReader(new StringReader(lines.toString()));
    }
    private static JSONObject verified(JSONArray flows,JSONArray positions) throws Exception {
        JSONObject snapshot=new JSONObject().put("holdings",positions).put("asOf","20261202").put("complete",true);
        JSONObject old=TzzbHabits.summarize(reader(flows),snapshot,"20261202");
        old.remove("attributionRounds");
        return old;
    }
    public static void main(String[] args) throws Exception {
        String code="600001",other="600002";
        JSONArray flows=new JSONArray().put(row(code,"2026-11-26","卖出",20,10))
                .put(row(code,"2026-11-27","买入",100,10)).put(row(code,"2026-11-30","买入",100,9))
                .put(row(code,"2026-12-01","卖出",200,8)).put(row(code,"2026-12-02","买入",100,6));
        JSONArray holdings=new JSONArray().put(new JSONObject().put("stockCode",code).put("holdQuantity",100));
        JSONObject old=verified(flows,holdings);
        JSONObject recovered=TzzbHabits.recover(reader(flows),old);
        check(recovered!=null,old.toString());
        check(recovered.getInt("legacyTotal")==1 && recovered.getJSONArray("legacyUnresolved").length()==0,"one old certified round");
        JSONObject round=recovered.getJSONArray("rounds").getJSONObject(0);
        check(code.equals(round.getString("code")) && round.getLong("grossCents")==-30000 && round.getJSONArray("days").length()==3,
                "no fabrication of a zero start or ending position");
        JSONObject inconsistent=new JSONObject(old.toString());
        inconsistent.getJSONObject("all").put("gross",-299.99);
        check(TzzbHabits.recover(reader(flows),inconsistent)==null,"aggregate amounts must tie");
        JSONObject moved=new JSONObject(old.toString());
        moved.getJSONArray("episodes").getJSONObject(0).put("closeDate","2026-11-30");
        check("missing".equals(TzzbHabits.recover(reader(flows),moved).getJSONArray("legacyUnresolved").getJSONObject(0).getString("state")),"no match");
        JSONArray duplicate=new JSONArray(flows.toString());
        for (int i=1;i<=3;i++) duplicate.put(new JSONObject(flows.getJSONObject(i).toString()).put("stockCode",other));
        JSONObject halfVerified=verified(duplicate,new JSONArray(holdings.toString()).put(new JSONObject().put("stockCode",other).put("holdQuantity",100)));
        JSONObject ambiguous=TzzbHabits.recover(reader(duplicate),halfVerified);
        check(ambiguous.getJSONArray("rounds").length()==0 && "ambiguous".equals(ambiguous.getJSONArray("legacyUnresolved").getJSONObject(0).getString("state")),
                "matching signed cashflows do not distinguish a similar still-open stock from the old certified round");
        File dir=Files.createTempDirectory("legacy-attribution").toFile();
        try {
            MobileHistory store=new MobileHistory(null,dir,(from,to)->Files.move(from.toPath(),to.toPath(),StandardCopyOption.REPLACE_EXISTING));
            try (TzzbHistory.Batch b=store.beginTzzb(A,"测试",false,"20261101","20261202")) { b.addPage(flows); b.commit(); }
            String revision=store.tzzbState(A).getString("revision");
            old.put("queriedFrom","20261101").put("firstFlowDay","20261126");
            check(store.recoverAttribution(A,revision,old).getJSONArray("rounds").length()==1,"actual persisted revision and rows");
            check(store.recoverAttribution(A,revision+"changed",old)==null,"different revision rejected");
        } finally {
            for (File f:dir.listFiles()) Files.deleteIfExists(f.toPath());
            Files.delete(dir.toPath());
        }
        System.out.println("LegacyAttributionChecks passed");
    }
}
