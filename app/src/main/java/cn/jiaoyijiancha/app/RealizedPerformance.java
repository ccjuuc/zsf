package cn.jiaoyijiancha.app;

import java.math.BigDecimal;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only per-fill broker evidence is additive. An imported buy never establishes a sell's cost basis. */
final class RealizedPerformance {
    static final int EVIDENCE = 7;
    private static final String BASIS = "按人民币卖出分笔汇总。采用券商逐笔已实现净盈亏，或以该笔卖出净收入减对应的含费买入成本。仅覆盖可核验分笔，不含未平仓损益，不能据此计算账户收益率。";
    static final String LEGACY = "旧版导入未保存逐笔费用和盈亏字段，请重新导入原始券商成交明细。";
    static final String MANUAL = "股票笔记是手工记录，缺少券商逐笔净盈亏依据。";

    private static BigDecimal money(String raw) {
        if (raw.length() > 32 || !raw.matches("[+-]?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]+)?"))
            return null;
        BigDecimal value = new BigDecimal(raw.replace(",", "")).stripTrailingZeros();
        return value.scale() <= 2 ? value : null;
    }

    static JSONObject evidence(String reported, String proceeds, String basis, String gross, String fees)
            throws Exception {
        BigDecimal net = money(reported), cash = money(proceeds), cost = money(basis);
        BigDecimal sales = money(gross), charges = money(fees);
        if (sales != null && sales.signum() > 0 && charges != null && charges.signum() >= 0) {
            BigDecimal fromFees = sales.subtract(charges);
            if (cash != null && fromFees.compareTo(cash) != 0)
                return null;
            cash = fromFees;
        }
        // Requiring a positive allocated cost avoids the zero placeholders used for unavailable holdings.
        BigDecimal derived = cost != null && cost.signum() > 0 && cash != null ? cash.subtract(cost) : null;
        if (net != null && derived != null && net.compareTo(derived) != 0)
            return null;
        if (net == null && derived == null)
            return null;
        return new JSONObject().put("netYuan", (net != null ? net : derived).stripTrailingZeros().toPlainString())
                .put("method", net != null ? "reported" : "derived");
    }

    static final class Totals {
        int sells, reported, derived, wins, losses, flat;
        BigDecimal gains = BigDecimal.ZERO, lossAmounts = BigDecimal.ZERO;

        void accept(JSONArray row, boolean verifiedImport) {
            if (!"卖出".equals(row.optString(3))) return;
            sells++;
            JSONObject evidence = verifiedImport ? row.optJSONObject(EVIDENCE) : null;
            if (evidence == null) return;
            BigDecimal net = money(evidence.optString("netYuan"));
            if (net == null) return;
            String method = evidence.optString("method");
            if ("reported".equals(method)) reported++;
            else if ("derived".equals(method)) derived++;
            else return;
            if (net.signum() > 0) {
                wins++;
                gains = gains.add(net);
            } else if (net.signum() < 0) {
                losses++;
                lossAmounts = lossAmounts.subtract(net);
            } else flat++;
        }

        JSONObject json(String basis) throws Exception {
            int covered = reported + derived;
            return new JSONObject().put("sellFills", sells).put("coveredFills", covered)
                    .put("uncoveredFills", sells - covered).put("reportedFills", reported).put("derivedFills", derived)
                    .put("winningFills", wins).put("losingFills", losses).put("flatFills", flat)
                    .put("netYuan", covered == 0 ? JSONObject.NULL : gains.subtract(lossAmounts))
                    .put("grossProfitYuan", covered == 0 ? JSONObject.NULL : gains)
                    .put("grossLossYuan", covered == 0 ? JSONObject.NULL : lossAmounts).put("basis", basis);
        }
    }

    static JSONObject unknownOverview(String reason) throws Exception {
        return new Totals().json(reason).put("sellFills", JSONObject.NULL).put("uncoveredFills", JSONObject.NULL);
    }

    static boolean verified(JSONObject audit) {
        return audit != null && audit.optInt("version") == 1 && audit.optInt("reversals") == 0;
    }

    static String basis(boolean broker, JSONObject audit) {
        if (!broker) return MANUAL;
        if (audit == null || audit.optInt("version") != 1) return LEGACY;
        if (audit.optInt("reversals") > 0)
            return "这份明细含有冲正或成交撤销，无法核实受影响的卖出分笔，本次不汇总盈亏。";
        String note = BASIS;
        if (audit.optInt("currencyExcluded") > 0) note += " 币种为空或非人民币的卖出分笔未计入。";
        if (audit.optBoolean("ambiguousFills")) note += " 可能重复的成交分笔未计入。";
        if (audit.optBoolean("conflictingEvidence")) note += " 同一成交编号的盈亏字段不一致，相关分笔未计入。";
        return note;
    }
}
