package cn.jiaoyijiancha.app;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import jxl.Cell;
import jxl.DateCell;
import jxl.NumberCell;
import jxl.Sheet;
import jxl.Workbook;
import jxl.WorkbookSettings;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

final class BrokerHistoryReader {
    private static final int MAX_PART = 12 * 1024 * 1024;
    private BrokerHistoryReader() {}

    static HistoryLedger read(File file, byte[] prefix) throws Exception {
        HistoryLedger ledger = new HistoryLedger();
        if (prefix[0] == 'P' && prefix[1] == 'K')
            xlsx(file, ledger);
        else if ((prefix[0] & 255) == 0xd0 && (prefix[1] & 255) == 0xcf)
            xls(file, ledger);
        else {
            String text;
            try (InputStream in = new FileInputStream(file)) {
                text = decode(bytes(in, MAX_PART));
            }
            if (text.trim().startsWith("<"))
                html(text, ledger);
            else
                delimited(text, ledger);
        }
        ledger.finishBroker();
        return ledger;
    }
    static byte[] bytes(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (out.size() + count > limit)
                throw new ImportIssue("数据文件过大，请缩小导出的日期范围。");
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }
    private static String decode(byte[] bytes) throws IOException {
        if (bytes.length >= 2
                && ((bytes[0] & 255) == 255 && (bytes[1] & 255) == 254
                        || (bytes[0] & 255) == 254 && (bytes[1] & 255) == 255))
            return new String(bytes, Charset.forName("UTF-16"));
        for (String charset : new String[] {"UTF-8", "GB18030"}) {
            try {
                return Charset.forName(charset)
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString()
                        .replaceFirst("^\\uFEFF", "");
            } catch (CharacterCodingException ignored) {
            }
        }
        throw new ImportIssue("无法识别成交文件的文字编码，请另存为 UTF-8 CSV。");
    }
    private static void delimited(String text, HistoryLedger ledger) throws Exception {
        char separator = ',';
        for (String preview : text.substring(0, Math.min(32768, text.length())).split("[\\r\\n]+"))
            if (preview.contains("代码") && preview.contains("价")) {
                separator = preview.contains("\t") ? '\t' : ',';
                break;
            }
        ledger.beginSheet(false);
        List<String> row = new ArrayList<>();
        StringBuilder value = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' && (quoted || value.length() == 0)) {
                if (quoted && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    value.append('"');
                    i++;
                } else
                    quoted = !quoted;
            } else if (!quoted && c == separator) {
                row.add(value.toString());
                value.setLength(0);
            } else if (!quoted && (c == '\n' || c == '\r')) {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n')
                    i++;
                row.add(value.toString());
                ledger.accept(row);
                row.clear();
                value.setLength(0);
            } else
                value.append(c);
        }
        if (quoted)
            throw new ImportIssue("成交文件存在未闭合的引号，请重新导出。");
        if (!row.isEmpty() || value.length() > 0) {
            row.add(value.toString());
            ledger.accept(row);
        }
        ledger.endSheet();
    }
    private static void html(String text, HistoryLedger ledger) throws Exception {
        for (Element table : Jsoup.parse(text).getElementsByTag("table")) {
            ledger.beginSheet(false);
            for (Element tr : table.getElementsByTag("tr")) {
                List<String> row = new ArrayList<>();
                for (Element cell : tr.children())
                    if (cell.tagName().matches("td|th"))
                        row.add(cell.text());
                ledger.accept(row);
            }
            ledger.endSheet();
        }
    }
    private static void xls(File file, HistoryLedger ledger) throws Exception {
        WorkbookSettings config = new WorkbookSettings();
        config.setSuppressWarnings(true);
        config.setDrawingsDisabled(true);
        config.setGCDisabled(true);
        Workbook book = Workbook.getWorkbook(file, config);
        try {
            for (Sheet sheet : book.getSheets()) {
                if (sheet.getColumns() > 512 || sheet.getRows() > 100000)
                    throw new ImportIssue("Excel 工作表过大，请单独导出成交明细。");
                ledger.beginSheet(false);
                for (int i = 0; i < sheet.getRows(); i++) {
                    List<String> row = new ArrayList<>();
                    for (Cell cell : sheet.getRow(i)) {
                        if (cell instanceof DateCell) {
                            DateCell d = (DateCell) cell;
                            String pattern = d.isTime() ? "HH:mm:ss" : "yyyy-MM-dd";
                            row.add(HistoryLedger.formatted(d.getDate().getTime(), pattern, false));
                        } else if (cell instanceof NumberCell) {
                            double n = ((NumberCell) cell).getValue();
                            row.add(java.math.BigDecimal.valueOf(n).stripTrailingZeros().toPlainString());
                        } else
                            row.add(cell.getContents());
                    }
                    ledger.accept(row);
                }
                ledger.endSheet();
            }
        } finally {
            book.close();
        }
    }
    private static Document part(ZipFile zip, String path, long[] budget) throws IOException {
        ZipEntry e = zip.getEntry(path);
        if (e == null || e.getSize() > MAX_PART)
            throw new ImportIssue("Excel 内容缺失或过大，请重新导出。");
        int limit = (int) Math.min(MAX_PART, budget[0]);
        if (limit <= 0)
            throw new ImportIssue("Excel 解压后的数据过大，请改用 CSV。");
        try (InputStream in = zip.getInputStream(e)) {
            byte[] raw = bytes(in, limit);
            budget[0] -= raw.length;
            return Jsoup.parse(decode(raw), "", Parser.xmlParser());
        }
    }
    private static String joinedText(Element el) {
        StringBuilder out = new StringBuilder();
        for (Element t : el.getElementsByTag("t")) out.append(t.wholeText());
        return out.toString();
    }
    private static String value(Element el, String tag) {
        Element child = el.getElementsByTag(tag).first();
        return child == null ? "" : child.text();
    }
    private static void xlsx(File file, HistoryLedger ledger) throws Exception {
        try (ZipFile zip = new ZipFile(file)) {
            long total = 0;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                total += Math.max(0, e.getSize());
                if (total > 64L * 1024 * 1024)
                    throw new ImportIssue("Excel 解压后的数据过大，请改用 CSV。");
            }
            long[] budget = {64L * 1024 * 1024};
            Document book = part(zip, "xl/workbook.xml", budget), rels = part(zip, "xl/_rels/workbook.xml.rels", budget);
            Map<String, String> targets = new HashMap<>();
            for (Element r : rels.getElementsByTag("Relationship")) {
                if (r.attr("Type").endsWith("/worksheet")
                        && !r.attr("TargetMode").equalsIgnoreCase("External")) {
                    URI path = new URI("/xl/workbook.xml").resolve(r.attr("Target")).normalize();
                    if (path.getScheme() == null && path.getPath().startsWith("/xl/"))
                        targets.put(r.attr("Id"), path.getPath().substring(1));
                }
            }
            List<String> shared = new ArrayList<>();
            if (zip.getEntry("xl/sharedStrings.xml") != null)
                for (Element si : part(zip, "xl/sharedStrings.xml", budget).getElementsByTag("si"))
                    shared.add(joinedText(si));
            Element props = book.getElementsByTag("workbookPr").first();
            boolean uses1904 = props != null && props.attr("date1904").matches("1|true");
            for (Element sheet : book.getElementsByTag("sheet")) {
                String target = targets.get(sheet.attr("r:id"));
                if (target == null)
                    continue;
                ledger.beginSheet(uses1904);
                for (Element r : part(zip, target, budget).getElementsByTag("row")) {
                    List<String> row = new ArrayList<>();
                    for (Element c : r.children()) {
                        if (!c.tagName().equals("c"))
                            continue;
                        String ref = c.attr("r");
                        int pos = 0;
                        for (int i = 0; i < ref.length() && ref.charAt(i) >= 'A' && ref.charAt(i) <= 'Z';
                                i++)
                            pos = pos * 26 + ref.charAt(i) - 'A' + 1;
                        if (pos > 512)
                            throw new ImportIssue("Excel 表格列数过多，请单独导出成交明细。");
                        while (row.size() < pos - 1) row.add("");
                        String v = value(c, "v");
                        if (c.attr("t").equals("s")) {
                            int n = Integer.parseInt(v);
                            v = shared.get(n);
                        } else if (c.attr("t").equals("inlineStr"))
                            v = joinedText(c);
                        row.add(v);
                    }
                    ledger.accept(row);
                }
                ledger.endSheet();
            }
        }
    }
}
