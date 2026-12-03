package cn.jiaoyijiancha.app;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extracts order suggestions from ticket labels and their visible values. */
public final class OrderParser {
    public static final class Fields {
        public final String code, side, price, quantity;

        Fields(String code, String side, String price, String quantity) {
            this.code = code;
            this.side = side;
            this.price = price;
            this.quantity = quantity;
        }
    }

    /** A line from the OCR engine. Lines from different blocks need not be in reading order. */
    static final class OcrLine {
        final String text;
        final int left, top, right, bottom;

        OcrLine(String text, int left, int top, int right, int bottom) {
            this.text = normalize(text);
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        OcrLine(String text) {
            this(text, 0, 0, 0, 0);
        }

        boolean positioned() {
            return right > left && bottom > top;
        }

        int height() {
            return bottom - top;
        }
    }

    private static final String SEP = "\\s*:?\\s*";
    private static final String SECURITY = "(?:证券|股票|基金|标的)?代码";
    private static final String NAME_LABEL = "(?:证券|股票|基金)名称";
    private static final String CODE_PREFIX = "(?:(?:" + SECURITY + "|" + NAME_LABEL + ")"
            + SEP + "|(?:证券|股票|基金)\\s*[: ]\\s*)";
    private static final String SECURITY_NAME = "[\\u3400-\\u9fffA-Z*][\\u3400-\\u9fffA-Z0-9*·]{1,15}";
    private static final String TICKER = "(?:(?:SH|SZ|BJ)\\.?\\s*)?([0-9]{6})(?:\\.(?:SH|SZ|BJ))?";
    private static final String DIRECTION_LABEL = "(?:买卖方向|交易方向|委托方向|操作方向|"
            + "操作类别|委托类别|交易类别|操作类型|交易类型|买卖标志|买卖类别|操作|买卖|方向)";
    private static final String PRICE_LABEL = "(?:(?:委托|申报|买入|卖出)价(?:格)?|价格)";
    private static final String QUANTITY_LABEL = "(?:委托|申报|买入|卖出)?(?:数量|股数)";
    private static final String UNIT = "(?:\\s*\\((?:元(?:/股)?|股)\\))?";
    private static final String NUMBER = "(?:[1-9][0-9]{0,2}(?:,[0-9]{3})+|[0-9]+)";
    private static final String SIDE = "(买入|卖出)";
    private static final Pattern CODE = Pattern.compile(CODE_PREFIX
            + TICKER + "(?:\\s*(?:\\(" + SECURITY_NAME + "\\)|" + SECURITY_NAME + "))?");
    private static final Pattern NAME_WITH_CODE = Pattern.compile(CODE_PREFIX
            + SECURITY_NAME + "(?:\\s+|\\s*\\(\\s*)" + TICKER + "\\s*\\)?");
    private static final Pattern STOCK_HEADER = Pattern.compile(SECURITY_NAME + "\\s*\\(\\s*"
            + TICKER + "\\s*\\)");
    private static final Pattern PRICE = Pattern.compile(PRICE_LABEL
            + "(?:\\s*\\(元(?:/股)?\\))?" + SEP + "[¥￥]?\\s*(" + NUMBER
            + "(?:\\.[0-9]{1,4})?)\\s*(?:元(?:/股)?)?");
    private static final Pattern QUANTITY = Pattern.compile(QUANTITY_LABEL
            + "(?:\\s*\\(股\\))?" + SEP + "(" + NUMBER + ")\\s*股?");
    private static final Pattern DIRECTION = Pattern.compile(DIRECTION_LABEL + SEP
            + "(?:股票|证券|普通|限价|市价)?" + SIDE);
    private static final Pattern SIDE_TITLE = Pattern.compile(
            "(?:确认|确定|立即|提交|普通|限价|市价|证券|股票|委托)?(买入|卖出)(?:确认|委托确认|委托|下单|股票)?");
    private static final Pattern ORDER_LABEL = Pattern.compile(
            "(?:(?:买入|卖出)(?:价格|数量|股数)|(?:委托|申报)(?:价(?:格)?|数量|股数))(?:$|[\\s:(0-9¥￥].*)");
    private static final Pattern SIDE_FIELD = Pattern.compile(
            "(买入|卖出)(?:价格|数量|股数)(?:$|[\\s:(0-9¥￥].*)");
    private static final Pattern ORDER_TITLE = Pattern.compile(
            "(?:委托确认|确认委托|确认下单|限价委托|普通委托|委托下单|下单确认|交易确认)");
    private static final Pattern HISTORY = Pattern.compile(
            "(?:历史委托(?:详情)?|委托详情|成交明细|历史成交|成交详情|交割单|持仓明细|盈亏分析|"
                    + "持仓盈亏详情|个股盈亏|盘口明细)");
    private static final Pattern LABEL = Pattern.compile("(?:" + SECURITY + "|" + PRICE_LABEL
            + "|" + QUANTITY_LABEL + "|" + NAME_LABEL + "|证券|股票|基金|" + DIRECTION_LABEL + ")"
            + UNIT + "\\s*:?");
    private static final Pattern LABEL_PREFIX = Pattern.compile(
            "(?:证券|股票|基金|委托|申报|买入|卖出|交易|买卖|操作)");
    private static final Pattern NON_ORDER_PREFIX = Pattern.compile(
            "(?:可买|可卖|可用|最大可买|最大可卖|成交|持仓|参考|成本|当前|最新|市值|浮动|盈亏)");
    private static final Pattern CONTINUATION = Pattern.compile(
            "(?:[0-9.,]+|手|万股|万元|股|元(?:/股)?)");
    private static final Pattern PACKED_FIELDS = Pattern.compile(
            "(?:(?<=[0-9)])\\s+|\\s*[;|]\\s*)(?=(?:" + SECURITY + "|" + PRICE_LABEL + "|" + QUANTITY_LABEL
                    + "|" + DIRECTION_LABEL + "|" + NAME_LABEL + ")" + UNIT + "\\s*[:0-9])");

    private OrderParser() {}

    static boolean isFieldLabel(String text) {
        return LABEL.matcher(normalize(text)).matches();
    }

    /** Keeps geometric pairing separate from recognition so real layouts can be checked on the JVM. */
    static Fields parseLines(List<OcrLine> lines) {
        List<String> candidates = new ArrayList<>();
        for (OcrLine line : lines) {
            if (!line.positioned()) {
                candidates.add(line.text);
                continue;
            }
            OcrLine before = nextHorizontal(lines, line, false);
            if (before != null && line.left - before.right <= line.height()
                    && NON_ORDER_PREFIX.matcher(before.text).matches()) continue;
            String label = line.text;
            OcrLine end = line;
            OcrLine next = nextHorizontal(lines, line, true);
            candidates.add(withNumericSuffix(line.text, line, next));
            if (next != null && next.left - line.right <= line.height()
                    && LABEL_PREFIX.matcher(label).matches()) {
                String combined = label + next.text;
                if (isFieldLabel(combined)) {
                    label = combined;
                    end = next;
                    next = nextHorizontal(lines, end, true);
                } else {
                    candidates.add(combined);
                }
            }
            if (!isFieldLabel(label)) continue;
            candidates.add(label);
            if (next != null && next.text.equals(":")) next = nextHorizontal(lines, next, true);
            // Never jump across a bid/ask label to its price. Consider both supported
            // layouts; different numeric answers for the same field make it ambiguous.
            if (next != null && next.left - end.right <= line.height() * 18) {
                addPair(candidates, lines, label, next);
            }
            OcrLine below = closestBelow(lines, line);
            if (below != null) addPair(candidates, lines, label, below);
        }
        return parse(candidates);
    }

    private static void addPair(List<String> candidates, List<OcrLine> lines,
                                String label, OcrLine value) {
        String field = label + (label.endsWith(":") ? " " : ": ") + value.text;
        candidates.add(withNumericSuffix(field, value, nextHorizontal(lines, value, true)));
    }

    private static String withNumericSuffix(String field, OcrLine value, OcrLine suffix) {
        // Preserve detached units and numeric fragments. For example, "1 手" cannot
        // be read as one share, and the first half of a split number is not its value.
        if (!field.isEmpty() && Character.isDigit(field.charAt(field.length() - 1))
                && suffix != null && suffix.left - value.right <= value.height()
                && CONTINUATION.matcher(suffix.text).matches()) field += " " + suffix.text;
        return field;
    }

    private static OcrLine nextHorizontal(List<OcrLine> lines, OcrLine source, boolean rightward) {
        OcrLine nearest = null;
        int shortest = Integer.MAX_VALUE;
        for (OcrLine line : lines) {
            if (line == source || !line.positioned()) continue;
            int height = Math.min(line.height(), source.height());
            if (Math.abs((line.top + line.bottom) - (source.top + source.bottom)) > height) continue;
            int gap = rightward ? line.left - source.right : source.left - line.right;
            if (gap < -height / 4 || gap >= shortest) continue;
            shortest = gap;
            nearest = line;
        }
        return nearest;
    }

    private static OcrLine closestBelow(List<OcrLine> lines, OcrLine label) {
        OcrLine nearest = null;
        for (OcrLine line : lines) {
            if (!line.positioned() || line.top < label.bottom
                    || line.top - label.bottom > label.height()) continue;
            int height = Math.min(label.height(), line.height());
            boolean aligned = Math.abs(line.left - label.left) <= height / 2
                    || Math.abs((line.left + line.right) - (label.left + label.right)) <= height;
            if (!aligned) continue;
            if (nearest != null) return null;
            nearest = line;
        }
        return nearest;
    }

    public static Fields parse(List<String> fragments) {
        Set<String> codes = new HashSet<>();
        Set<String> headers = new HashSet<>();
        Set<String> directions = new HashSet<>();
        Set<String> tabDirections = new HashSet<>();
        Set<String> prices = new HashSet<>();
        Set<String> quantities = new HashSet<>();
        boolean orderContext = false;
        boolean entryTitle = false;
        boolean history = false;
        for (String fragment : fragments) {
            for (String line : PACKED_FIELDS.split(normalize(fragment))) {
                Matcher side = DIRECTION.matcher(line);
                Matcher sideField = SIDE_FIELD.matcher(line);
                Matcher title = SIDE_TITLE.matcher(line);
                if (side.matches()) {
                    directions.add(side.group(1));
                    orderContext = true;
                } else if (sideField.matches()) {
                    directions.add(sideField.group(1));
                } else if (title.matches()) {
                    // Plain standalone tab text doesn't show whether that tab is selected.
                    if (line.equals(title.group(1))) {
                        tabDirections.add(title.group(1));
                    } else {
                        directions.add(title.group(1));
                        entryTitle = true;
                    }
                }
                entryTitle |= ORDER_TITLE.matcher(line).matches();
                orderContext |= ORDER_LABEL.matcher(line).matches();
                history |= HISTORY.matcher(line).matches();
                collect(CODE, line, codes);
                collect(NAME_WITH_CODE, line, codes);
                collect(STOCK_HEADER, line, headers);
                collect(PRICE, line, prices);
                collect(QUANTITY, line, quantities);
            }
        }
        if (history && !entryTitle) return new Fields("", "", "", "");
        boolean hasTicket = entryTitle || orderContext || (!codes.isEmpty() && !tabDirections.isEmpty());
        if (hasTicket) codes.addAll(headers);
        if (codes.size() > 1) return new Fields("", "", "", "");
        return new Fields(unique(codes), unique(directions),
                hasTicket ? unique(prices) : "", hasTicket ? unique(quantities) : "");
    }

    static String normalize(String value) {
        String line = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .replace('\u00a0', ' ').replaceAll("[\\t ]+", " ").trim();
        // OCR may split Chinese labels, but separate numeric fragments must stay separate.
        return line.replaceAll("(?<=[\\u3400-\\u9fff]) (?=[\\u3400-\\u9fff])", "")
                .toUpperCase(Locale.ROOT);
    }

    private static void collect(Pattern pattern, String line, Set<String> values) {
        Matcher match = pattern.matcher(line);
        if (match.matches()) values.add(match.group(1).replace(",", ""));
    }

    private static String unique(Set<String> values) {
        return values.size() == 1 ? values.iterator().next() : "";
    }
}
