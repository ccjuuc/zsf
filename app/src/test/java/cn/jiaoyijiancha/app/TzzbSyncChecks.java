package cn.jiaoyijiancha.app;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.util.Arrays;

public final class TzzbSyncChecks {
    private static TzzbClient.Account account(String type, String id) throws Exception {
        Constructor<TzzbClient.Account> ctor = TzzbClient.Account.class.getDeclaredConstructor(
                String.class, String.class, String.class, String.class);
        ctor.setAccessible(true);
        return ctor.newInstance(type, id, "账本", "");
    }
    public static void main(String[] args) throws Exception {
        TzzbClient.Account broker = account("fundKey", "one"), other = account("fundKey", "two");
        TzzbClient.Account manual = account("manualId", "m"), margin = account("rzrqFundKey", "r");
        assert TzzbSync.ordinaryKey(Arrays.asList(manual, margin), manual.key).isEmpty();
        assert TzzbSync.ordinaryKey(Arrays.asList(manual, broker, margin), manual.key).equals(broker.key);
        assert TzzbSync.ordinaryKey(Arrays.asList(other, broker), "").isEmpty();
        assert TzzbSync.ordinaryKey(Arrays.asList(manual, other, broker), manual.key).isEmpty();
        assert TzzbSync.ordinaryKey(Arrays.asList(other, broker, margin), broker.key).equals(broker.key);
        assert TzzbSync.migratedAutoEnabled(null);
        assert TzzbSync.migratedAutoEnabled("latest-manual");
        assert TzzbSync.migratedAutoEnabled(broker.key);
        assert !TzzbSync.migratedAutoEnabled("");
        assert TzzbSync.startDay("", "", "20261130").equals("19901219");
        assert TzzbSync.startDay("", "20240302", "20240305").equals("20240224");
        assert TzzbSync.startDay("2024-05-15", "20261128", "20261130").equals("20240515");
        assert TzzbSync.startDay("", "20270105", "20261130").equals("20261123");
        for (String invalid : new String[] {"2025-02-29", "2026-12-01", "1990-12-18", "20261124"}) {
            try { TzzbSync.startDay(invalid, "", "20261130"); throw new AssertionError(invalid); }
            catch (IOException expected) { }
        }
    }
}
