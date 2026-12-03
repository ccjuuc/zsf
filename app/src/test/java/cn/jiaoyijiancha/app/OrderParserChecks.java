package cn.jiaoyijiancha.app;

import java.util.Arrays;

/** Standalone regression checks; run with java cn.jiaoyijiancha.app.OrderParserChecks. */
public final class OrderParserChecks {
    public static void main(String[] args) {
        check("600000", "买入", "12.30", "1200",
                "委托确认", "证 券 代 码：６０００００", "买 卖 方 向：买 入",
                "委托价格（元）：１２．３０", "委托数量（股）：１，２００");
        check("000001", "卖出", "10.021", "500",
                "卖出确认", "股票代码 SZ000001", "卖出价格 10.021 元", "卖出数量 500 股",
                "可卖数量 1500", "买一 10.022 100", "卖一 10.025 300", "可用 125740.33");
        check("", "", "", "", "持仓", "可卖数量 500", "当前价 8.50", "买一 8.49",
                "卖一 8.51", "买入价 8.49", "价格 8.50", "数量 100", "13:45", "123456");
        check("000002", "", "8.10", "100",
                "股票代码：000002", "买入", "卖出", "价格 8.10", "数量 100");
        check("000002", "", "", "",
                "股票代码：000002", "买入", "卖出", "委托数量 1 手",
                "可买数量 100000", "价格 10.23 600", "买一 10.00", "总资产 1000000");
        check("600000", "", "", "200", "委托确认", "方向 卖出", "买入确认", "股票代码：600000",
                "价格 11.03", "价格 11.04", "数量 200", "数量 200");
        check("", "", "", "", "证券代码 000001", "证券代码 600000", "买入价格 10", "买入数量 500");
        check("", "买入", "13.45", "100",
                "买入", "卖出", "买入价格 13.45", "买入数量 100", "可买 200");
        check("600000", "卖出", "", "", "证券名称：浦发银行（600000）",
                "证券代码：600000 浦发银行", "操作类型 卖出", "最新价 12.01");
        check("", "", "", "", "买入", "证券代码 000OO1", "最新价 13.45",
                "买入金额 500", "委托数量 1,20", "委托价格 -2.00");
        check("600000", "买入", "10.23", "500", "普通买入", "浦发银行（600000）",
                "委托价格 10.23   委托股数 500", "当前 价格: 10.26", "可买 12000");
        check("", "", "", "", "历史委托", "代码 000001", "交易方向 卖出",
                "委托价格 10.11", "委托数量 900");
        check("", "", "", "", "个股盈亏", "股票代码 600000", "买入", "卖出",
                "买入价 13.50", "持仓数量 200");
        check("", "买入", "", "", "普通买入", "股票市值 600000", "证券账户 650123",
                "可卖 数量: 500", "当前 价格: 12.50");
        // ML Kit groups by block. The field values can precede their labels in the result.
        checkLayout("000001", "卖出", "10.26", "2000",
                box("2,000 股", 205, 220), box("交易确认", 16, 40),
                box("证 券", 16, 100), box("代码", 70, 100), box("SZ000001", 199, 99),
                box("方向", 16, 140), box("：", 145, 141), box("卖出", 205, 140),
                box("委托价格（元）", 16, 180), box("10.26", 205, 181),
                box("委托股数", 16, 220), box("卖一", 390, 180), box("10.28", 450, 180));
        checkLayout("600000", "买入", "12.34", "300",
                new OrderParser.OcrLine("确认买入"), box("浦发银行(600000)", 20, 20),
                box("价格", 20, 80), box("股数", 250, 80),
                box("12.34", 20, 111), box("300", 250, 111));
        checkLayout("", "买入", "", "",
                new OrderParser.OcrLine("普通买入"), box("委托价格", 10, 120),
                box("卖一", 170, 120), box("12.50", 235, 120), box("委托数量", 10, 180),
                box("1", 170, 181), box("手", 195, 180), box("可卖", 10, 240),
                box("数量", 62, 240), box("3200", 170, 240));
        checkLayout("", "卖出", "", "", new OrderParser.OcrLine("普通卖出"),
                box("卖出数量 1", 10, 140), box("手", 125, 140),
                box("委托价格 10", 10, 180), box(".55", 126, 181));
        // A vertical and a horizontal candidate disagree, and one line has no bounding box.
        checkLayout("", "", "", "", new OrderParser.OcrLine("委托确认"),
                new OrderParser.OcrLine("证券代码"), new OrderParser.OcrLine("600000"),
                box("价格", 10, 120), box("10.01", 160, 120), box("10.02", 10, 152));
        if (!OrderParser.isFieldLabel("委 托 价 格 （元）：")
                || OrderParser.isFieldLabel("可买数量")) throw new AssertionError("label matching");
        System.out.println("All order parser checks passed");
    }

    private static void check(String code, String side, String price, String quantity, String... lines) {
        OrderParser.Fields actual = OrderParser.parse(Arrays.asList(lines));
        compare(code, side, price, quantity, actual, Arrays.toString(lines));
    }

    private static OrderParser.OcrLine box(String text, int x, int y) {
        return new OrderParser.OcrLine(text, x, y, x + text.length() * 16, y + 24);
    }

    private static void checkLayout(String code, String side, String price, String quantity,
                                    OrderParser.OcrLine... lines) {
        OrderParser.Fields actual = OrderParser.parseLines(Arrays.asList(lines));
        compare(code, side, price, quantity, actual, "OCR layout");
    }

    private static void compare(String code, String side, String price, String quantity,
                                OrderParser.Fields actual, String input) {
        String[] expected = {code, side, price, quantity};
        String[] observed = {actual.code, actual.side, actual.price, actual.quantity};
        if (!Arrays.equals(expected, observed)) {
            throw new AssertionError(input + " expected " + Arrays.toString(expected)
                    + " got " + Arrays.toString(observed));
        }
    }
}
